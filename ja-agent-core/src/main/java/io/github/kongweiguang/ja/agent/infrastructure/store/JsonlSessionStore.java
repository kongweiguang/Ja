/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
 * One-file-per-session JSONL store with full tenant-keyed filenames, validated replay, and cross-process locks.
 *
 * @author kongweiguang
 */
public final class JsonlSessionStore implements SessionStore {
    private static final String FILE_SUFFIX = ".jsonl";
    private static final String LOCK_SUFFIX = ".lock";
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
        Path path = fileFor(key);
        return withLock(path, () -> {
            if (Files.exists(path)) {
                Log existingLog = readLog(path);
                SessionState existing = existingLog.state();
                if (existing != null && !existing.snapshot().key().equals(key)) {
                    throw identityMismatch(path, key, existing.snapshot().key());
                }
                long actualVersion = existing == null ? 0L : existing.snapshot().version();
                throw new SessionConflictException(key.sessionId(), 0L, actualVersion);
            }
            SessionState state = SessionState.create(key, title, metadata);
            writeLog(path, List.of(SessionStoreJson.line("session", state.snapshot(), null, null, null)));
            return state.snapshot();
        });
    }

    /** Finds and replays one session header after verifying its stored tenant-scoped identity. */
    @Override
    public Optional<SessionSnapshot> findSession(SessionKey key) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return Optional.empty();
            }
            verifyHeaderKey(log.state(), key, path);
            return Optional.of(log.state().snapshot());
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
                if (state == null) {
                    return Optional.empty();
                }
                if (!fileFor(state.snapshot().key()).equals(path)) {
                    throw new SessionStorageException(
                            "Session file name does not match stored header identity: " + path, null);
                }
                return Optional.of(state.snapshot());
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
    public void deleteSession(SessionKey key) {
        Path path = fileFor(key);
        withLock(path, () -> {
            try {
                if (!Files.exists(path)) {
                    return null;
                }
                Log log = readLog(path);
                if (log.state() != null) {
                    verifyHeaderKey(log.state(), key, path);
                }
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
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state()
                    .appendEntries(expectedVersion, expectedTipEntryId, entries);
            if (!entries.isEmpty()) {
                String line = SessionStoreJson.line("entries", snapshot, entries, null, null);
                writeLog(path, append(log.lines(), line));
            }
            return snapshot;
        });
    }

    /**
     * Replays and atomically persists entries plus an operation binding in one single JSONL transaction line.
     */
    @Override
    public OperationAppendResult appendEntriesWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String operationKey,
            String proposedRunId) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            OperationAppendResult result = log.state().appendEntriesWithOperation(
                    expectedVersion, expectedTipEntryId, entries, operationKey, proposedRunId);
            if (!result.existingOperation()) {
                String line = SessionStoreJson.line(
                        "entries", result.snapshot(), entries, operationKey, proposedRunId);
                writeLog(path, append(log.lines(), line));
            }
            return result;
        });
    }

    /** Replays, moves the tip, and persists only the new header transition. */
    @Override
    public SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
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
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot after = log.state().updateMetadata(expectedVersion, title, metadata);
            writeLog(path, append(log.lines(), SessionStoreJson.line("snapshot", after, null, null, null)));
            return after;
        });
    }

    /** Replays and returns all entries in append order. */
    @Override
    public List<SessionEntry> loadEntries(SessionKey key) {
        Path path = fileFor(key);
        return withLock(path, () -> readRequiredLog(path, key).state().entries());
    }

    /** Finds an idempotency binding after replay. */
    @Override
    public Optional<String> findRunIdByOperationKey(SessionKey key, String operationKey) {
        Path path = fileFor(key);
        return withLock(path, () -> readRequiredLog(path, key).state().findRunId(operationKey));
    }

    /** Records an idempotency binding as an independent log record. */
    @Override
    public void recordRunOperation(SessionKey key, String operationKey, String runId) {
        String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(runId);
        Path path = fileFor(key);
        withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            Optional<String> existing = log.state().findRunId(validOperationKey);
            if (existing.isPresent() && existing.get().equals(validRunId)) {
                return null;
            }
            log.state().recordRunOperation(validOperationKey, validRunId);
            writeLog(
                    path,
                    append(
                            log.lines(),
                            SessionStoreJson.line(
                                    "operation", null, null, validOperationKey, validRunId)));
            return null;
        });
    }

    /** Records the internal completion marker as an independent log record without opening its namespace. */
    @Override
    public void recordCompletedOperation(SessionKey key, String operationKey, String runId) {
        String completedKey = OperationKeys.completedKey(operationKey);
        String validRunId = OperationKeys.requireValidRunId(runId);
        Path path = fileFor(key);
        withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            Optional<String> existing = log.state().findRunId(completedKey);
            if (existing.isPresent() && existing.get().equals(validRunId)) {
                return null;
            }
            log.state().recordCompletedOperation(operationKey, validRunId);
            writeLog(
                    path,
                    append(
                            log.lines(),
                            SessionStoreJson.line("operation", null, null, completedKey, validRunId)));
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
                    case "operation" -> requireReplayState(state, path).replayOperation(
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

    /**
     * Replays one entry batch and, when present, its atomically persisted operation binding.
     */
    private static SessionState replayEntries(SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = new ArrayList<>();
        JsonValue value = object.get("entries");
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("Missing entries array in " + path);
        }
        array.values().forEach(item -> entries.add(SessionStoreJson.entryFromJson(item)));
        String operationKey = SessionStoreJson.optionalString(object, "operationKey");
        String runId = SessionStoreJson.optionalString(object, "runId");
        if ((operationKey == null) != (runId == null)) {
            throw JaException.protocolError("Incomplete operation binding record in " + path);
        }
        if (entries.isEmpty()) {
            if (operationKey == null) {
                throw JaException.protocolError("Empty entries record in " + path);
            }
            if (!current.snapshot().equals(loggedSnapshot)) {
                throw JaException.protocolError("Operation record header mismatch in " + path);
            }
        } else {
            long expectedVersion = loggedSnapshot.version() - entries.size();
            SessionSnapshot reproduced = current.appendEntries(
                    expectedVersion,
                    entries.getFirst().parentId(),
                    entries,
                    loggedSnapshot.updatedAt());
            if (!reproduced.equals(loggedSnapshot)) {
                throw JaException.protocolError("Entry header mismatch in " + path);
            }
        }
        if (operationKey != null) {
            current.replayOperation(operationKey, runId);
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

    /** Returns a required log after verifying that its stored header belongs to the requested key. */
    private Log readRequiredLog(Path path, SessionKey key) {
        Log log = readLog(path);
        if (log.state() == null) {
            throw new SessionNotFoundException(key.sessionId());
        }
        verifyHeaderKey(log.state(), key, path);
        return log;
    }

    /** Rejects any replay whose header identity differs from the requested SessionKey. */
    private static void verifyHeaderKey(SessionState state, SessionKey key, Path path) {
        SessionKey stored = state.snapshot().key();
        if (!stored.equals(key)) {
            throw identityMismatch(path, key, stored);
        }
    }

    /** Builds a safe storage integrity error without exposing unrelated tenant content. */
    private static SessionStorageException identityMismatch(Path path, SessionKey expected, SessionKey actual) {
        return new SessionStorageException(
                "Session header identity mismatch in " + path + " (expected "
                        + expected.tenantId() + "/" + expected.userId() + "/" + expected.sessionId()
                        + " but stored " + actual.tenantId() + "/" + actual.userId() + "/"
                        + actual.sessionId() + ")",
                null);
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
     * Maps the full tenant/user/session identity through SHA-256 to a case-insensitive-safe filename.
     * Including the null-separated tenant and user partitions prevents identical session ids in
     * different partitions from ever sharing a file.
     */
    private Path fileFor(SessionKey key) {
        Objects.requireNonNull(key, "key");
        String identity = key.tenantId() + "\u0000" + key.userId() + "\u0000" + key.sessionId();
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                int unsigned = value & 0xff;
                encoded.append(Character.forDigit((unsigned >>> 4) & 0x0f, 16));
                encoded.append(Character.forDigit(unsigned & 0x0f, 16));
            }
            return directory.resolve(encoded + FILE_SUFFIX).normalize();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }

    /** Creates a fixed lock stripes array so deleted sessions never leave static lock entries behind. */
    private static ReentrantLock[] createLocks() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int index = 0; index < locks.length; index++) {
            locks[index] = new ReentrantLock();
        }
        return locks;
    }

    /**
     * Runs one action under a JVM-wide striped lock plus a dedicated-file channel lock for cross-process safety.
     */
    private static <T> T withLock(Path path, Supplier<T> action) {
        ReentrantLock lock = LOCKS[Math.floorMod(path.hashCode(), LOCKS.length)];
        lock.lock();
        try {
            Path lockPath = path.resolveSibling(path.getFileName().toString() + LOCK_SUFFIX);
            try (FileChannel channel = FileChannel.open(
                            lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                return action.get();
            } catch (IOException error) {
                throw new SessionStorageException("Cannot lock session file: " + path, error);
            }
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
