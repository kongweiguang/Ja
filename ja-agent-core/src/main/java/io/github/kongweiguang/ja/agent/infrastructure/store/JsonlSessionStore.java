/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-file-per-session JSONL store with validated replay, per-path locks, and atomic replacement.
 *
 * @author kongweiguang
 */
public final class JsonlSessionStore implements SessionStore {
    private static final String FILE_SUFFIX = ".jsonl";
    private static final Logger LOGGER = LoggerFactory.getLogger(JsonlSessionStore.class);
    private static final int LOCK_STRIPES = 256;
    private static final ReentrantLock[] LOCKS = createLocks();

    private final Path directory;

    /** Creates a store rooted at the supplied directory, creating it when absent. */
    public JsonlSessionStore(Path directory) {
        Path normalized = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        try {
            Files.createDirectories(normalized);
            Path realDirectory = normalized.toRealPath();
            this.directory = realDirectory;
        } catch (IOException error) {
            throw new SessionStorageException("Cannot create session directory: " + normalized, error);
        }
    }

    /** Creates a store rooted at a filesystem path. */
    public JsonlSessionStore(String directory) {
        this(Path.of(directory));
    }

    /** Creates and atomically persists a version-zero session header. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Path path = fileFor(key.sessionId());
        return withLock(path, () -> {
            if (Files.exists(path)) {
                SessionState existing = readLog(path).state();
                long actualVersion = existing == null ? 0L : existing.snapshot().version();
                throw new SessionConflictException(key.sessionId(), 0L, actualVersion);
            }
            SessionState state = SessionState.create(key, title, metadata);
            writeLog(path, List.of(SessionStoreJson.line("session", state.snapshot(), null, null, null)));
            return state.snapshot();
        });
    }

    /** Finds and replays one session header. */
    @Override
    public Optional<SessionSnapshot> findSession(String sessionId) {
        Path path = fileFor(sessionId);
        return withLock(path, () -> {
            SessionState state = readLog(path).state();
            return state == null ? Optional.empty() : Optional.of(state.snapshot());
        });
    }

    /** Lists a bounded partition page by replaying each session file independently. */
    @Override
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        List<Path> paths = sessionFiles();
        List<SessionSnapshot> snapshots = new ArrayList<>();
        for (Path path : paths) {
            Optional<SessionSnapshot> snapshot = withLock(path, () -> {
                SessionState state = readLog(path).state();
                return state == null ? Optional.empty() : Optional.of(state.snapshot());
            });
            snapshot.filter(item -> item.key().tenantId().equals(normalizedTenant))
                    .filter(item -> item.key().userId().equals(normalizedUser))
                    .ifPresent(snapshots::add);
        }
        return snapshots.stream()
                .sorted(Comparator.comparing(SessionSnapshot::updatedAt)
                        .reversed()
                        .thenComparing(SessionSnapshot::sessionId))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    /** Deletes one session file while holding the same path lock used by writers. */
    @Override
    public void deleteSession(String sessionId) {
        Path path = fileFor(sessionId);
        withLock(path, () -> {
            try {
                Files.deleteIfExists(path);
                return null;
            } catch (IOException error) {
                throw new SessionStorageException("Cannot delete session file: " + path, error);
            }
        });
    }

    /** Replays, appends, and atomically persists one entry batch. */
    @Override
    public SessionSnapshot appendEntries(
            String sessionId,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        Path path = fileFor(sessionId);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, sessionId);
            SessionSnapshot snapshot = log.state()
                    .appendEntries(expectedVersion, expectedTipEntryId, entries);
            if (!entries.isEmpty()) {
                String line = SessionStoreJson.line("entries", snapshot, entries, null, null);
                writeLog(path, append(log.lines(), line));
            }
            return snapshot;
        });
    }

    /** Replays, moves the tip, and persists only the new header transition. */
    @Override
    public SessionSnapshot switchTip(String sessionId, long expectedVersion, String targetEntryId) {
        Path path = fileFor(sessionId);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, sessionId);
            SessionSnapshot before = log.state().snapshot();
            SessionSnapshot after = log.state().switchTip(expectedVersion, targetEntryId);
            if (!before.equals(after)) {
                writeLog(path, append(log.lines(), SessionStoreJson.line("snapshot", after, null, null, null)));
            }
            return after;
        });
    }

    /** Replays, updates metadata, and persists only the new header transition. */
    @Override
    public SessionSnapshot updateMetadata(
            String sessionId, long expectedVersion, String title, Map<String, String> metadata) {
        Path path = fileFor(sessionId);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, sessionId);
            SessionSnapshot after = log.state().updateMetadata(expectedVersion, title, metadata);
            writeLog(path, append(log.lines(), SessionStoreJson.line("snapshot", after, null, null, null)));
            return after;
        });
    }

    /** Replays and returns all entries in append order. */
    @Override
    public List<SessionEntry> loadEntries(String sessionId) {
        Path path = fileFor(sessionId);
        return withLock(path, () -> readRequiredLog(path, sessionId).state().entries());
    }

    /** Finds an idempotency binding after replay. */
    @Override
    public Optional<String> findRunIdByOperationKey(String sessionId, String operationKey) {
        Path path = fileFor(sessionId);
        return withLock(path, () -> readRequiredLog(path, sessionId).state().findRunId(operationKey));
    }

    /** Records an idempotency binding as a independent log record. */
    @Override
    public void recordRunOperation(String sessionId, String operationKey, String runId) {
        Path path = fileFor(sessionId);
        withLock(path, () -> {
            Log log = readRequiredLog(path, sessionId);
            Optional<String> existing = log.state().findRunId(operationKey);
            if (existing.isPresent() && existing.get().equals(runId)) {
                return null;
            }
            log.state().recordRunOperation(operationKey, runId);
            writeLog(
                    path,
                    append(log.lines(), SessionStoreJson.line("operation", null, null, operationKey, runId)));
            return null;
        });
    }

    /** Replays all lines and verifies each logged transition against the shared state machine. */
    private Log readLog(Path path) {
        try {
            if (!Files.exists(path)) {
                return new Log(null, List.of());
            }
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            SessionState state = null;
            for (String line : lines) {
                if (line.isBlank()) {
                    continue;
                }
                JsonObject object = SessionStoreJson.parseLine(line);
                String kind = SessionStoreJson.requiredString(object, "kind");
                switch (kind) {
                    case "session" -> {
                        if (state != null) {
                            throw JaException.protocolError("Duplicate session header in " + path);
                        }
                        state = new SessionState(SessionStoreJson.snapshotFromJson(object.get("snapshot")));
                    }
                    case "entries" -> state = replayEntries(state, object, path);
                    case "snapshot" -> {
                        requireReplayState(state, path).restoreSnapshot(
                                SessionStoreJson.snapshotFromJson(object.get("snapshot")));
                    }
                    case "operation" -> requireReplayState(state, path).recordRunOperation(
                            SessionStoreJson.requiredString(object, "operationKey"),
                            SessionStoreJson.requiredString(object, "runId"));
                    default -> throw JaException.protocolError("Unknown JSONL record kind: " + kind);
                }
            }
            return new Log(state, List.copyOf(lines));
        } catch (IOException error) {
            throw new SessionStorageException("Cannot read session file: " + path, error);
        } catch (RuntimeException error) {
            if (error instanceof SessionStorageException storageException) {
                throw storageException;
            }
            throw new SessionStorageException("Cannot replay session file: " + path, error);
        }
    }

    /** Replays one entry batch with its original version, tip, and timestamp. */
    private static SessionState replayEntries(SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = new ArrayList<>();
        JsonValue value = object.get("entries");
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("Missing entries array in " + path);
        }
        array.values().forEach(item -> entries.add(SessionStoreJson.entryFromJson(item)));
        if (entries.isEmpty()) {
            throw JaException.protocolError("Empty entries record in " + path);
        }
        long expectedVersion = loggedSnapshot.version() - entries.size();
        SessionSnapshot reproduced = current.appendEntries(
                expectedVersion,
                entries.getFirst().parentId(),
                entries,
                loggedSnapshot.updatedAt());
        if (!reproduced.equals(loggedSnapshot)) {
            throw JaException.protocolError("Entry header mismatch in " + path);
        }
        return current;
    }

    /** Returns a required replay state or reports a log which has no header. */
    private static SessionState requireReplayState(SessionState state, Path path) {
        if (state == null) {
            throw JaException.protocolError("Missing session header in " + path);
        }
        return state;
    }

    /** Returns a required log or translates absence into the domain exception. */
    private Log readRequiredLog(Path path, String sessionId) {
        Log log = readLog(path);
        if (log.state() == null) {
            throw new SessionNotFoundException(sessionId);
        }
        return log;
    }

    /** Atomically replaces a log with its old lines plus one complete new JSON line. */
    private void writeLog(Path path, List<String> lines) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, path.getFileName().toString(), ".tmp");
            Files.write(temporary, lines, StandardCharsets.UTF_8);
            moveAtomically(temporary, path);
        } catch (IOException error) {
            throw new SessionStorageException("Cannot write session file: " + path, error);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanupError) {
                    LOGGER.warn("Failed to delete temporary session file {}", temporary, cleanupError);
                }
            }
        }
    }

    /** Uses an atomic same-directory move and reports unsupported filesystems explicitly. */
    private static void moveAtomically(Path temporary, Path path) throws IOException {
        try {
            Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException error) {
            throw new SessionStorageException("Atomic move is not supported for " + path, error);
        }
    }

    /** Returns all session files in deterministic path order. */
    private List<Path> sessionFiles() {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(FILE_SUFFIX))
                    .sorted()
                    .toList();
        } catch (IOException error) {
            throw new SessionStorageException("Cannot list session directory: " + directory, error);
        }
    }

    /**
     * Maps an arbitrary session id to a unique lowercase hexadecimal filename which remains distinct on
     * case-insensitive Windows filesystems, unlike Base64 names which may differ only by letter case.
     */
    private Path fileFor(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        byte[] bytes = sessionId.getBytes(StandardCharsets.UTF_8);
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            int unsigned = value & 0xff;
            encoded.append(Character.forDigit((unsigned >>> 4) & 0x0f, 16));
            encoded.append(Character.forDigit(unsigned & 0x0f, 16));
        }
        return directory.resolve(encoded + FILE_SUFFIX).normalize();
    }

    /** Creates a fixed lock stripes array so deleted sessions never leave static lock entries behind. */
    private static ReentrantLock[] createLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int index = 0; index < locks.length; index++) {
            locks[index] = new ReentrantLock();
        }
        return locks;
    }

    /** Runs one action under a JVM-wide striped lock shared by all stores for the same canonical path. */
    private static <T> T withLock(Path path, Supplier<T> action) {
        ReentrantLock lock = LOCKS[Math.floorMod(path.hashCode(), LOCKS.length)];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /** Appends one line to an immutable log-line snapshot. */
    private static List<String> append(List<String> lines, String line) {
        List<String> updated = new ArrayList<>(lines);
        updated.add(line);
        return List.copyOf(updated);
    }

    /** Normalizes a nullable partition value. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    /** Replay result containing both mutable state and original lines for the next atomic append. */
    private record Log(SessionState state, List<String> lines) {
    }
}
