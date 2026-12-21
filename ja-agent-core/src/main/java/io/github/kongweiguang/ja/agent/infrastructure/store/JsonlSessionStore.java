/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AccessDeniedException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One-file-per-session JSONL store with full tenant-keyed filenames, validated replay, and cross-process locks.
 *
 * <p>Attachment payloads live in per-session binary directories written through temp files and
 * atomic moves, while the JSONL log records only attachment metadata and is replaced atomically.
 *
 * @author kongweiguang
 */
public final class JsonlSessionStore implements SessionStore {
    private static final String FILE_SUFFIX = ".jsonl";
    private static final String LOCK_SUFFIX = ".lock";
    private static final String ATTACHMENT_SUFFIX = ".attachments";
    private static final String ATTACHMENT_FILE_SUFFIX = ".bin";
    private static final String CHILD_ADMISSION_LOCK_NAME = ".child-admission";
    private static final long MAX_ATTACHMENT_READ_BYTES = 25L * 1024L * 1024L;
    private static final Logger LOGGER = LoggerFactory.getLogger(JsonlSessionStore.class);
    private static final int LOCK_STRIPES = 256;
    private static final ReentrantLock[] LOCKS = createLocks();

    private final Path directory;
    private final DirectorySyncer directorySyncer;

    /** Creates a store rooted at the supplied directory, creating it when absent. */
    public JsonlSessionStore(Path directory) {
        this(directory, JsonlSessionStore::forceDirectory);
    }

    /** Creates a store with an injectable directory sync boundary for durability fault tests. */
    JsonlSessionStore(Path directory, DirectorySyncer directorySyncer) {
        Path normalized = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        this.directorySyncer = Objects.requireNonNull(directorySyncer, "directorySyncer");
        try {
            Files.createDirectories(normalized);
            Path realDirectory = normalized.toRealPath();
            this.directory = realDirectory;
            cleanupExistingSessionTemps();
        } catch (IOException error) {
            throw new SessionStorageException("Cannot create session directory: " + normalized, error);
        }
    }

    /** Removes orphaned temporary files left by interrupted writes for sessions already on disk. */
    private void cleanupExistingSessionTemps() {
        try {
            for (Path path : sessionFiles()) {
                withLock(path, () -> {
                    cleanupOrphanedLogTemps(path);
                    cleanupAttachmentTemps(attachmentDirectory(path));
                    return null;
                });
            }
        } catch (RuntimeException error) {
            LOGGER.warn("Failed to clean orphaned temp files under {}", directory, error);
        }
    }

    /** Creates a store rooted at a filesystem path. */
    public JsonlSessionStore(String directory) {
        this(Path.of(directory));
    }

    /** Filesystem directory-fence boundary isolated so post-rename failures can be tested. */
    @FunctionalInterface
    interface DirectorySyncer {
        /** Forces one directory or propagates a genuine durability failure. */
        void force(Path directory) throws IOException;
    }

    /** Marks a failure which happened after an atomic rename had already published the file. */
    private static final class PostRenameDurabilityException extends IOException {
        private PostRenameDurabilityException(Path path, IOException cause) {
            super("Directory sync failed after publishing " + path, cause);
        }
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

    /** Lists all sessions across every partition with bounded pagination for partition discovery. */
    @Override
    public List<SessionSnapshot> listAllSessions(int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        List<SessionSnapshot> all = new ArrayList<>();
        for (Path path : sessionFiles()) {
            withLock(path, () -> {
                SessionState state = readLog(path).state();
                if (state == null) {
                    return null;
                }
                if (!fileFor(state.snapshot().key()).equals(path)) {
                    throw new SessionStorageException(
                            "Session file name does not match stored header identity: " + path, null);
                }
                all.add(state.snapshot());
                return null;
            });
        }
        return all.stream()
                .sorted(Comparator.comparing(SessionSnapshot::updatedAt)
                        .reversed()
                        .thenComparing(snapshot -> snapshot.key().tenantId())
                        .thenComparing(snapshot -> snapshot.key().userId())
                        .thenComparing(SessionSnapshot::sessionId))
                .skip(offset)
                .limit(limit)
                .toList();
    }

    /**
     * Atomically admits a child while holding the shared root file lock across independent stores.
     *
     * <p>Fresh child runs are read from disk after lock acquisition; the seeded session, initial run,
     * operation binding, ownership fence, and attachment references are then published before the
     * lock is released. No reservation is retained in this store instance.
     */
    @Override
    public Optional<OperationAppendResult> admitChildRun(ChildRunAdmission admission) {
        Objects.requireNonNull(admission, "admission");
        Path lockPath = directory.resolve(CHILD_ADMISSION_LOCK_NAME);
        return withLock(lockPath, () -> {
            int active = countActiveChildren(admission.parentKey(), admission.parentRunId());
            if (active >= admission.maxConcurrentChildren()) {
                return Optional.empty();
            }
            SessionKey childKey = admission.childKey();
            Path path = fileFor(childKey);
            if (Files.exists(path)) {
                Log existingLog = readLog(path);
                long version = existingLog.state() == null
                        ? 0L
                        : existingLog.state().snapshot().version();
                throw new SessionConflictException(childKey.sessionId(), 0L, version);
            }
            SessionState state = SessionState.fromChildAdmission(admission);
            SessionSnapshot finalSnapshot = state.snapshot();
            SessionSnapshot header = new SessionSnapshot(
                    childKey,
                    0L,
                    null,
                    finalSnapshot.title(),
                    finalSnapshot.metadata(),
                    finalSnapshot.createdAt(),
                    finalSnapshot.createdAt());
            List<AttachmentRef> refs = refsOf(admission.attachments());
            AttachmentWrite written = writeAttachments(path, admission.attachments());
            try {
                List<String> lines = List.of(
                        SessionStoreJson.line("session", header, null, null, null),
                        SessionStoreJson.line(
                                "entries", finalSnapshot, admission.entries(), null, null, refs),
                        runStartLine(
                                finalSnapshot,
                                List.of(),
                                List.of(),
                                admission.operationKey(),
                                admission.initialRun().runId(),
                                admission.initialRun()));
                writeLog(path, lines);
            } catch (RuntimeException error) {
                rollbackAttachments(written, error);
                throw error;
            }
            return Optional.of(new OperationAppendResult(
                    finalSnapshot,
                    admission.initialRun().runId(),
                    false,
                    admission.initialRun().executionOwnership()));
        });
    }

    /** Counts durable non-terminal children matching one parent run across all session files. */
    private int countActiveChildren(SessionKey parentKey, String parentRunId) {
        int count = 0;
        for (Path path : sessionFiles()) {
            count += withLock(path, () -> {
                SessionState state = readLog(path).state();
                if (state == null) {
                    return 0;
                }
                SessionSnapshot snapshot = state.snapshot();
                if (!snapshot.key().tenantId().equals(parentKey.tenantId())
                        || !snapshot.key().userId().equals(parentKey.userId())) {
                    return 0;
                }
                int matches = 0;
                for (StoredRun run : state.runs()) {
                    if (parentKey.sessionId().equals(run.parentSessionId())
                            && parentRunId.equals(run.parentRunId())
                            && ChildRunAdmission.isAdmissionActive(run.state())) {
                        matches++;
                    }
                }
                return matches;
            });
        }
        return count;
    }

    /** Deletes one session file and its attachment directory while rejecting busy sessions. */
    @Override
    public void deleteSession(SessionKey key) {
        Path path = fileFor(key);
        withLock(path, () -> {
            try {
                if (Files.exists(path)) {
                    Log log = readLog(path);
                    if (log.state() != null) {
                        verifyHeaderKey(log.state(), key, path);
                        if (log.state().hasOpenBatch()) {
                            throw JaException.approvalConflict(
                                    "Cannot delete session '" + key.sessionId()
                                            + "' with an open approval batch");
                        }
                    }
                    Files.deleteIfExists(path);
                }
                deleteDirectoryRecursively(attachmentDirectory(path));
                cleanupOrphanedLogTemps(path);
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
            SessionSnapshot snapshot = log.state().appendEntries(expectedVersion, expectedTipEntryId, entries);
            if (!entries.isEmpty()) {
                String line = SessionStoreJson.line("entries", snapshot, entries, null, null);
                writeLog(path, append(log.lines(), line));
            }
            return snapshot;
        });
    }

    /** Appends entries with durable active-run ownership fencing. */
    @Override
    public SessionSnapshot appendEntriesOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            String ownerId) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().appendEntriesOwned(
                    expectedVersion, expectedTipEntryId, entries, expectedRunId, ownerId);
            if (!entries.isEmpty()) {
                String line = SessionStoreJson.line("entries", snapshot, entries, null, null);
                writeLog(path, append(log.lines(), line));
            }
            return snapshot;
        });
    }

    /** Appends entries under the exact owner-and-generation fence and persists the same transaction. */
    @Override
    public SessionSnapshot appendEntriesOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            RunOwnership ownership) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().appendEntriesOwned(
                    expectedVersion, expectedTipEntryId, entries, expectedRunId, ownership);
            if (!entries.isEmpty()) {
                writeLog(path, append(
                        log.lines(),
                        SessionStoreJson.line("entries", snapshot, entries, null, null)));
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

    /** Appends an attachment batch with durable active-run ownership fencing. */
    @Override
    public SessionSnapshot appendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            String ownerId) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().appendBatchOwned(
                    expectedVersion, expectedTipEntryId, batch, expectedRunId, ownerId);
            List<AttachmentRef> refs = refsOf(batch.attachments());
            if (!batch.entries().isEmpty() || !refs.isEmpty()) {
                AttachmentWrite written = writeAttachments(path, batch.attachments());
                try {
                    String line = SessionStoreJson.line(
                            "entries", snapshot, batch.entries(), null, null, refs);
                    writeLog(path, append(log.lines(), line));
                } catch (RuntimeException error) {
                    rollbackAttachments(written, error);
                    throw error;
                }
            }
            return snapshot;
        });
    }

    /** Appends an attachment batch under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot appendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            RunOwnership ownership) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().appendBatchOwned(
                    expectedVersion, expectedTipEntryId, batch, expectedRunId, ownership);
            List<AttachmentRef> refs = refsOf(batch.attachments());
            if (!batch.entries().isEmpty() || !refs.isEmpty()) {
                AttachmentWrite written = writeAttachments(path, batch.attachments());
                try {
                    writeLog(
                            path,
                            append(
                                    log.lines(),
                                    SessionStoreJson.line(
                                            "entries", snapshot, batch.entries(), null, null, refs)));
                } catch (RuntimeException error) {
                    rollbackAttachments(written, error);
                    throw error;
                }
            }
            return snapshot;
        });
    }

    /** Atomically persists entries, attachment metadata, and attachment payloads. */
    @Override
    public SessionSnapshot appendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().appendBatch(expectedVersion, expectedTipEntryId, batch);
            List<AttachmentRef> refs = refsOf(batch.attachments());
            if (!batch.entries().isEmpty() || !refs.isEmpty()) {
                AttachmentWrite written = writeAttachments(path, batch.attachments());
                try {
                    String line = SessionStoreJson.line(
                            "entries", snapshot, batch.entries(), null, null, refs);
                    writeLog(path, append(log.lines(), line));
                } catch (RuntimeException error) {
                    rollbackAttachments(written, error);
                    throw error;
                }
            }
            return snapshot;
        });
    }

    /** Atomically persists entries, attachment payloads, and an idempotent operation binding. */
    @Override
    public OperationAppendResult appendBatchWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String operationKey,
            String proposedRunId) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            OperationAppendResult result = log.state().appendBatchWithOperation(
                    expectedVersion, expectedTipEntryId, batch, operationKey, proposedRunId);
            if (result.existingOperation()) {
                return result;
            }
            List<AttachmentRef> refs = refsOf(batch.attachments());
            AttachmentWrite written = writeAttachments(path, batch.attachments());
            try {
                String line = SessionStoreJson.line(
                        "entries", result.snapshot(), batch.entries(), operationKey, proposedRunId, refs);
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written, error);
                throw error;
            }
            return result;
        });
    }

    /** Reads one stored attachment payload from the session-private binary directory. */
    @Override
    public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
        Path path = fileFor(key);
        requireSafeAttachmentId(attachmentId);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return Optional.empty();
            }
            verifyHeaderKey(log.state(), key, path);
            Optional<AttachmentRef> reference = log.state().findAttachmentRef(attachmentId);
            if (reference.isEmpty()) {
                return Optional.empty();
            }
            Path file = attachmentFile(path, attachmentId);
            try {
                if (!Files.isRegularFile(file)) {
                    throw new SessionStorageException(
                            "Missing attachment payload '" + attachmentId + "' for session file: " + path,
                            null);
                }
                AttachmentRef expected = reference.get();
                long boundedLimit = Math.min(expected.sizeBytes(), MAX_ATTACHMENT_READ_BYTES);
                int readLimit = Math.toIntExact(boundedLimit + 1L);
                byte[] bytes;
                try (InputStream input = Files.newInputStream(file)) {
                    bytes = input.readNBytes(readLimit);
                }
                if (bytes.length > boundedLimit) {
                    throw JaException.invalidAttachment(
                            "Attachment payload '" + attachmentId
                                    + "' exceeds its verified or bounded read limit");
                }
                return Optional.of(new StoredAttachment(expected, bytes));
            } catch (IOException error) {
                throw new SessionStorageException(
                        "Cannot read attachment payload '" + attachmentId + "' for session file: " + path,
                        error);
            }
        });
    }

    /** Finds one durable run record by full session and run identity. */
    @Override
    public Optional<StoredRun> findRun(SessionKey key, String runId) {
        Objects.requireNonNull(runId, "runId");
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return Optional.empty();
            }
            verifyHeaderKey(log.state(), key, path);
            return log.state().findRun(runId);
        });
    }

    /** Lists all durable runs owned by one session, ordered by creation time then run identity. */
    @Override
    public List<StoredRun> listRuns(SessionKey key) {
        Objects.requireNonNull(key, "key");
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return List.<StoredRun>of();
            }
            verifyHeaderKey(log.state(), key, path);
            return log.state().runs().stream()
                    .sorted(Comparator.comparing(StoredRun::createdAt).thenComparing(StoredRun::runId))
                    .toList();
        });
    }

    /** Scans every session in the parent tenant/user partition for matching child runs. */
    @Override
    public List<StoredRun> findChildRuns(SessionKey parentKey, String parentRunId) {
        Objects.requireNonNull(parentKey, "parentKey");
        Objects.requireNonNull(parentRunId, "parentRunId");
        List<StoredRun> matches = new ArrayList<>();
        for (Path path : sessionFiles()) {
            withLock(path, () -> {
                SessionState state = readLog(path).state();
                if (state == null) {
                    return null;
                }
                SessionSnapshot snapshot = state.snapshot();
                if (!fileFor(snapshot.key()).equals(path)) {
                    throw new SessionStorageException(
                            "Session file name does not match stored header identity: " + path, null);
                }
                if (!snapshot.key().tenantId().equals(parentKey.tenantId())
                        || !snapshot.key().userId().equals(parentKey.userId())) {
                    return null;
                }
                for (StoredRun run : state.runs()) {
                    if (parentKey.sessionId().equals(run.parentSessionId())
                            && parentRunId.equals(run.parentRunId())) {
                        matches.add(run);
                    }
                }
                return null;
            });
        }
        return matches.stream()
                .sorted(Comparator.comparing(StoredRun::createdAt).thenComparing(StoredRun::runId))
                .toList();
    }

    /** Atomically starts a run and persists initial entries, attachments, binding, and record. */
    @Override
    public OperationAppendResult startRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey) {
        return startRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                initialBatch,
                run,
                operationKey,
                null,
                null);
    }

    /** Starts a run bound to one runtime execution owner identity. */
    @Override
    public OperationAppendResult startRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId) {
        return startRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                initialBatch,
                run,
                operationKey,
                ownerId,
                Instant.now().plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Starts a run with an explicit absolute ownership lease deadline. */
    @Override
    public OperationAppendResult startRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt) {
        return startRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                initialBatch,
                run,
                operationKey,
                ownerId,
                leaseExpiresAt);
    }

    /** Shared owned/unowned atomic run start implementation. */
    private OperationAppendResult startRunInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            OperationAppendResult result = log.state().startRun(
                    expectedVersion,
                    expectedTipEntryId,
                    initialBatch,
                    run,
                    operationKey,
                    ownerId,
                    leaseExpiresAt);
            if (result.existingOperation()) {
                return result;
            }
            List<AttachmentRef> refs = refsOf(initialBatch.attachments());
            AttachmentWrite written = writeAttachments(path, initialBatch.attachments());
            try {
                StoredRun persistedRun = log.state().findRun(result.runId()).orElseThrow();
                String line = runStartLine(
                        result.snapshot(),
                        initialBatch.entries(),
                        refs,
                        operationKey,
                        result.runId(),
                        persistedRun);
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written, error);
                throw error;
            }
            return result;
        });
    }

    /** Atomically finishes a run and persists final entries, attachments, record, and marker. */
    @Override
    public SessionSnapshot finishRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                (String) null);
    }

    /** Claims durable execution ownership and persists the new fencing generation. */
    @Override
    public boolean claimRunExecutionOwner(SessionKey key, String runId, String ownerId) {
        Instant now = Instant.now();
        return claimRunExecutionOwner(
                key, runId, ownerId, now, now.plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Claims the next execution generation and persists it before releasing the file lock. */
    @Override
    public boolean claimRunExecutionOwner(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            Optional<StoredRun> claimed = log.state().claimRunExecutionOwnership(
                    runId, ownerId, now, leaseExpiresAt);
            if (claimed.isPresent()) {
                writeLog(path, append(log.lines(), runOwnershipLine(claimed.get())));
            }
            return claimed.isPresent();
        });
    }

    /** Atomically claims a committed post-tool checkpoint using the default store lease. */
    @Override
    public boolean claimPostToolRecovery(
            SessionKey key, String runId, String ownerId, Instant now) {
        return claimPostToolRecovery(
                key, runId, ownerId, now, now.plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Atomically claims a committed post-tool checkpoint and persists the winning generation. */
    @Override
    public boolean claimPostToolRecovery(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            Optional<StoredRun> claimed = log.state().claimPostToolRecovery(
                    runId, ownerId, now, leaseExpiresAt);
            if (claimed.isPresent()) {
                writeLog(path, append(log.lines(), runOwnershipLine(claimed.get())));
            }
            return claimed.isPresent();
        });
    }

    /** Renews a non-terminal RUNNING run's execution lease and persists the new deadline. */
    @Override
    public boolean renewRunExecutionLease(
            SessionKey key,
            String runId,
            String ownerId,
            long generation,
            Instant newLeaseExpiresAt) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            boolean renewed = log.state()
                    .renewRunExecutionLease(runId, ownerId, generation, newLeaseExpiresAt);
            if (!renewed) {
                return false;
            }
            StoredRun updated = log.state().findRun(runId).orElseThrow();
            writeLog(path, append(log.lines(), runOwnershipLine(updated)));
            return true;
        });
    }

    /** Finishes a run while fencing terminal publication to its durable execution owner. */
    @Override
    public SessionSnapshot finishRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            String ownerId) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                ownerId);
    }

    /** Finishes a run under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot finishRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            RunOwnership ownership) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                log -> log.state().finishRun(
                        expectedVersion,
                        expectedTipEntryId,
                        finalBatch,
                        terminalRun,
                        operationKey,
                        ownership));
    }

    /** Shared owner-id atomic run completion implementation. */
    private SessionSnapshot finishRunInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            String ownerId) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                log -> log.state().finishRun(
                        expectedVersion,
                        expectedTipEntryId,
                        finalBatch,
                        terminalRun,
                        operationKey,
                        ownerId));
    }

    /** Persists one already-fenced finish invocation and its exact durable run record. */
    private SessionSnapshot finishRunInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            Function<Log, SessionSnapshot> invocation) {
        Objects.requireNonNull(finalBatch, "finalBatch");
        Objects.requireNonNull(terminalRun, "terminalRun");
        String completedKey = OperationKeys.completedKey(operationKey);
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            boolean alreadyCompleted = log.state()
                    .findRunId(completedKey)
                    .map(existing -> existing.equals(terminalRun.runId()))
                    .orElse(false);
            SessionSnapshot snapshot = invocation.apply(log);
            if (alreadyCompleted) {
                return snapshot;
            }
            List<AttachmentRef> refs = refsOf(finalBatch.attachments());
            AttachmentWrite written = writeAttachments(path, finalBatch.attachments());
            try {
                StoredRun persistedRun = log.state().findRun(terminalRun.runId()).orElseThrow();
                String line = runFinishLine(
                        snapshot,
                        finalBatch.entries(),
                        refs,
                        completedKey,
                        terminalRun.runId(),
                        persistedRun);
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written, error);
                throw error;
            }
            return snapshot;
        });
    }

    /** Atomically creates a seeded child session with frozen messages, source record, and attachments. */
    @Override
    public SessionSnapshot createSeededSession(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        Objects.requireNonNull(attachments, "attachments");
        seed.validateTargetSession(childKey);
        Path path = fileFor(childKey);
        return withLock(path, () -> {
            if (Files.exists(path)) {
                Log existingLog = readLog(path);
                SessionState existing = existingLog.state();
                if (existing != null && !existing.snapshot().key().equals(childKey)) {
                    throw identityMismatch(path, childKey, existing.snapshot().key());
                }
                long actualVersion = existing == null ? 0L : existing.snapshot().version();
                throw new SessionConflictException(childKey.sessionId(), 0L, actualVersion);
            }
            SessionState.SeededState seeded =
                    SessionState.seeded(childKey, title, metadata, seed, attachments);
            SessionState state = seeded.state();
            List<StoredAttachment> effectiveAttachments = seeded.attachments();
            SessionSnapshot finalSnapshot = state.snapshot();
            SessionSnapshot header = new SessionSnapshot(
                    childKey,
                    0L,
                    null,
                    finalSnapshot.title(),
                    finalSnapshot.metadata(),
                    finalSnapshot.createdAt(),
                    finalSnapshot.createdAt());
            List<AttachmentRef> refs = refsOf(effectiveAttachments);
            AttachmentWrite written = writeAttachments(path, effectiveAttachments);
            try {
                List<String> lines = List.of(
                        SessionStoreJson.line("session", header, null, null, null),
                        SessionStoreJson.line(
                                "entries", finalSnapshot, state.entries(), null, null, refs));
                writeLog(path, lines);
            } catch (RuntimeException error) {
                rollbackAttachments(written, error);
                throw error;
            }
            return finalSnapshot;
        });
    }

    /** Finds the session's current non-terminal approval batch. */
    @Override
    public Optional<StoredApprovalBatch> findOpenBatch(SessionKey key) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return Optional.empty();
            }
            verifyHeaderKey(log.state(), key, path);
            return log.state().findOpenBatch();
        });
    }

    /** Finds one approval batch in any state by full session and batch identities. */
    @Override
    public Optional<StoredApprovalBatch> findBatch(SessionKey key, String batchId) {
        Objects.requireNonNull(batchId, "batchId");
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return Optional.empty();
            }
            verifyHeaderKey(log.state(), key, path);
            return log.state().findBatch(batchId);
        });
    }

    /** Atomically appends the assistant entry and freezes the suspended tool batch. */
    @Override
    public SessionSnapshot suspendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch) {
        return suspendBatchInternal(
                key, expectedVersion, expectedTipEntryId, assistantEntry, batch, (String) null);
    }

    /** Suspends a batch while fencing its owning run. */
    @Override
    public SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            String ownerId) {
        return suspendBatchInternal(
                key, expectedVersion, expectedTipEntryId, assistantEntry, batch, ownerId);
    }

    /** Suspends a batch under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            RunOwnership ownership) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().suspendBatch(
                    expectedVersion, expectedTipEntryId, assistantEntry, batch, ownership);
            StoredApprovalBatch stored = log.state().findBatch(batch.batchId()).orElseThrow();
            StoredRun run = log.state()
                    .findRun(stored.batch().continuation().runId())
                    .orElse(null);
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, stored);
            writeLogWithEncodedAttachments(
                    path,
                    log,
                    approvalSuspendLine(
                            snapshot, assistantEntry, encoded.json(), run, encoded.refs()),
                    encoded);
            return snapshot;
        });
    }

    /** Shared owned/unowned suspension transaction implementation. */
    private SessionSnapshot suspendBatchInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            String ownerId) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().suspendBatch(
                    expectedVersion, expectedTipEntryId, assistantEntry, batch, ownerId);
            StoredApprovalBatch stored = log.state().findBatch(batch.batchId()).orElseThrow();
            StoredRun run = log.state()
                    .findRun(stored.batch().continuation().runId())
                    .orElse(null);
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, stored);
            writeLogWithEncodedAttachments(
                    path,
                    log,
                    approvalSuspendLine(
                            snapshot, assistantEntry, encoded.json(), run, encoded.refs()),
                    encoded);
            return snapshot;
        });
    }

    /** Records one approval decision atomically and advances the batch version on first write. */
    @Override
    public DecisionWriteResult recordDecision(
            SessionKey key, ApprovalSubmission submission, String decidedBy, Instant now) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            DecisionWriteResult result = log.state().recordDecision(submission, decidedBy, now);
            if (!result.duplicate()) {
                StoredApprovalBatch stored = log.state()
                        .findBatch(result.batch().batchId())
                        .orElseThrow();
                EncodedApprovalBatch encoded = encodeApprovalBatch(log, stored);
                writeLogWithEncodedAttachments(
                        path,
                        log,
                        approvalUpdateLine(encoded.json(), null, null, encoded.refs()),
                        encoded);
            }
            return result;
        });
    }

    /** Claims a ready batch for execution at most once. */
    @Override
    public Optional<ApprovalClaim> claimReadyBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            String claimId,
            Instant now) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            Optional<ApprovalClaim> claimed = log.state().claimReadyBatch(
                    batchId, expectedBatchVersion, claimId, now);
            if (claimed.isEmpty()) {
                return Optional.empty();
            }
            StoredApprovalBatch stored = log.state().findBatch(batchId).orElseThrow();
            StoredRun run = log.state()
                    .findRun(stored.batch().continuation().runId())
                    .orElse(null);
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, stored);
            writeLogWithEncodedAttachments(
                    path,
                    log,
                    approvalUpdateLine(
                            encoded.json(),
                            run,
                            log.state().findClaimResolutions(batchId).orElse(null),
                            encoded.refs()),
                    encoded);
            return claimed;
        });
    }

    /** Atomically appends tool results and closes the executing batch owned by the claim. */
    @Override
    public SessionSnapshot completeBatch(
            SessionKey key, ApprovalClaim claim, EntryBatch toolResultBatch) {
        return completeBatch(key, claim, toolResultBatch, null);
    }

    /** Commits tool results, batch completion, and the advanced checkpoint in one JSONL line. */
    @Override
    public SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            EntryBatch toolResultBatch,
            io.github.kongweiguang.ja.agent.domain.approval.RunContinuation postToolContinuation) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResultBatch, "toolResultBatch");
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionState.Completion completion = log.state().completeBatchTransaction(
                    claim, toolResultBatch, postToolContinuation);
            if (completion.alreadyCompleted()) {
                return completion.snapshot();
            }
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, completion.batch());
            List<AttachmentRef> refs = mergeRefs(
                    encoded.refs(), refsOf(completion.attachments()));
            List<StoredAttachment> newAttachments = new ArrayList<>(encoded.newAttachments());
            newAttachments.addAll(completion.attachments());
            AttachmentWrite written = writeAttachments(path, newAttachments);
            try {
                String line = approvalAppendLine(
                        "approval-complete",
                        completion.snapshot(),
                        completion.entries(),
                        refs,
                        encoded.json(),
                        completion.run());
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written, error);
                throw error;
            }
            return completion.snapshot();
        });
    }

    /** Cancels a not-yet-executing batch and appends its cancellation entries. */
    @Override
    public SessionSnapshot cancelWaitingBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            List<SessionEntry> cancellationEntries,
            Instant now) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().cancelWaitingBatch(
                    batchId, expectedBatchVersion, cancellationEntries, now);
            StoredApprovalBatch updated = log.state().findBatch(batchId).orElseThrow();
            StoredRun run = log.state()
                    .findRun(updated.batch().continuation().runId())
                    .orElse(null);
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, updated);
            writeLogWithEncodedAttachments(
                    path,
                    log,
                    approvalAppendLine(
                            "approval-cancel",
                            snapshot,
                            cancellationEntries,
                            encoded.refs(),
                            encoded.json(),
                            run),
                    encoded);
            return snapshot;
        });
    }

    /** Marks an executing batch outcome unknown while retaining its claim identity. */
    @Override
    public void markBatchOutcomeUnknown(
            SessionKey key, String batchId, String claimId, Instant now) {
        Path path = fileFor(key);
        withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            StoredApprovalBatch before = log.state().findBatch(batchId).orElse(null);
            log.state().markBatchOutcomeUnknown(batchId, claimId, now);
            StoredApprovalBatch updated = log.state().findBatch(batchId).orElseThrow();
            if (before != null && before.equals(updated)) {
                return null;
            }
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, updated);
            writeLogWithEncodedAttachments(
                    path,
                    log,
                    approvalUpdateLine(encoded.json(), null, null, encoded.refs()),
                    encoded);
            return null;
        });
    }

    /** Atomically transitions a still-expired executing claim to OUTCOME_UNKNOWN. */
    @Override
    public boolean markExpiredBatchOutcomeUnknown(
            SessionKey key,
            String batchId,
            String claimId,
            long expectedGeneration,
            Instant now) {
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            boolean transitioned = log.state()
                    .markExpiredBatchOutcomeUnknown(batchId, claimId, expectedGeneration, now);
            if (!transitioned) {
                return false;
            }
            StoredApprovalBatch updated = log.state().findBatch(batchId).orElseThrow();
            EncodedApprovalBatch encoded = encodeApprovalBatch(log, updated);
            writeLogWithEncodedAttachments(
                    path,
                    log,
                    approvalUpdateLine(encoded.json(), null, null, encoded.refs()),
                    encoded);
            return true;
        });
    }

    /** Renews the executing batch lease and persists its absolute deadline for restart recovery. */
    @Override
    public void renewBatchClaimLease(
            SessionKey key, String batchId, String claimId, Instant newLeaseExpiresAt) {
        Path path = fileFor(key);
        withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            log.state().renewBatchClaimLease(batchId, claimId, newLeaseExpiresAt);
            StoredApprovalBatch batch = log.state().findBatch(batchId).orElseThrow();
            StoredRun run = log.state()
                    .findRun(batch.batch().continuation().runId())
                    .orElse(null);
            writeLog(
                    path,
                    append(
                            log.lines(),
                            approvalLeaseLine(batchId, claimId, newLeaseExpiresAt, run)));
            return null;
        });
    }

    /** Returns the persisted renewable lease deadline for the executing batch when present. */
    @Override
    public Optional<Instant> findBatchClaimLeaseExpiresAt(SessionKey key, String batchId) {
        Objects.requireNonNull(batchId, "batchId");
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readLog(path);
            if (log.state() == null) {
                return Optional.empty();
            }
            verifyHeaderKey(log.state(), key, path);
            return log.state().findBatchClaimLeaseExpiresAt(batchId);
        });
    }

    /** Scans only the requested tenant/user partition for due pending approvals. */
    @Override
    public List<ExpiredApprovalRef> findExpiredApprovals(
            String tenantId, String userId, Instant now, int limit) {
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        Objects.requireNonNull(now, "now");
        if (limit == 0) {
            return List.of();
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        List<DueApproval> due = new ArrayList<>();
        for (Path path : sessionFiles()) {
            withLock(path, () -> {
                SessionState state = readLog(path).state();
                if (state == null) {
                    return null;
                }
                SessionSnapshot snapshot = state.snapshot();
                if (!fileFor(snapshot.key()).equals(path)) {
                    throw new SessionStorageException(
                            "Session file name does not match stored header identity: " + path, null);
                }
                if (!snapshot.key().tenantId().equals(normalizedTenant)
                        || !snapshot.key().userId().equals(normalizedUser)) {
                    return null;
                }
                state.findOpenBatch().ifPresent(batch -> {
                    if (batch.state() != ApprovalBatchStatus.WAITING) {
                        return;
                    }
                    for (io.github.kongweiguang.ja.agent.domain.approval.ApprovalView view :
                            batch.approvals()) {
                        if (view.status() == ApprovalStatus.PENDING
                                && !now.isBefore(view.request().expiresAt())) {
                            due.add(new DueApproval(
                                    view.request().expiresAt(),
                                    new ExpiredApprovalRef(
                                            snapshot.key(),
                                            batch.batch().batchId(),
                                            view.request().approvalId())));
                        }
                    }
                });
                return null;
            });
        }
        return due.stream()
                .sorted(DueApproval.ORDER)
                .limit(limit)
                .map(DueApproval::reference)
                .toList();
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
                    case "approval-suspend" -> state = replayApprovalSuspend(state, object, path);
                    case "approval-update" -> state = replayApprovalUpdate(state, object, path);
                    case "approval-lease" -> state = replayApprovalLease(state, object, path);
                    case "approval-complete", "approval-cancel" ->
                        state = replayApprovalAppend(state, object, path);
                    case "run-start" -> state = replayRunStart(state, object, path);
                    case "run-finish" -> state = replayRunFinish(state, object, path);
                    case "run-ownership" -> state = replayRunOwnership(state, object, path);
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
     * Replays one entries record including optional attachment metadata and operation binding.
     */
    private static SessionState replayEntries(SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        List<AttachmentRef> refs = attachmentsFromJson(object);
        String operationKey = SessionStoreJson.optionalString(object, "operationKey");
        String runId = SessionStoreJson.optionalString(object, "runId");
        if ((operationKey == null) != (runId == null)) {
            throw JaException.protocolError("Incomplete operation binding record in " + path);
        }
        current.replayEntries(loggedSnapshot, entries, refs, operationKey, runId);
        return current;
    }

    /** Replays one suspended approval batch record and its assistant entry append. */
    private SessionState replayApprovalSuspend(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        if (entries.size() != 1) {
            throw JaException.protocolError(
                    "Approval suspend record must contain one assistant entry in " + path);
        }
        List<AttachmentRef> refs = attachmentsFromJson(object);
        StoredApprovalBatch batch = StoreRecordCodec.storedApprovalBatchFromJson(
                object.get("batch"), attachmentResolver(path));
        StoredRun run = optionalRunFromJson(object);
        current.replayApprovalSuspend(loggedSnapshot, entries.getFirst(), batch, run, refs);
        return current;
    }

    /** Builds a resolver that verifies and materializes a session attachment file during replay. */
    private AttachmentResolver attachmentResolver(Path sessionPath) {
        return reference -> {
            Path file = attachmentFile(sessionPath, reference.attachmentId());
            try {
                if (!Files.isRegularFile(file)) {
                    throw new SessionStorageException(
                            "Missing attachment payload '" + reference.attachmentId()
                                    + "' for session file: " + sessionPath,
                            null);
                }
                byte[] bytes = Files.readAllBytes(file);
                StoredAttachment stored = new StoredAttachment(reference, bytes);
                String base64 = Base64.getEncoder().encodeToString(stored.content());
                return switch (reference.modality()) {
                    case IMAGE -> new ImageContent(base64, reference.mimeType());
                    case PDF, TEXT_DOCUMENT ->
                            new DocumentContent(base64, reference.mimeType(), reference.fileName());
                    case TEXT -> throw JaException.protocolError(
                            "Unsupported persisted attachment modality: " + reference.modality());
                };
            } catch (IOException error) {
                throw new SessionStorageException(
                        "Cannot read attachment payload '" + reference.attachmentId()
                                + "' for session file: " + sessionPath,
                        error);
            }
        };
    }

    /** Computes a lowercase hexadecimal SHA-256 digest for raw attachment bytes. */
    private static String sha256Bytes(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }

    /** Replays one approval batch state update that does not append entries. */
    private SessionState replayApprovalUpdate(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        StoredApprovalBatch batch = StoreRecordCodec.storedApprovalBatchFromJson(
                object.get("batch"), attachmentResolver(path));
        StoredRun run = optionalRunFromJson(object);
        List<AttachmentRef> refs = attachmentsFromJson(object);
        List<io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution> claimResolutions = null;
        JsonValue resolutionsJson = object.get("claimResolutions");
        if (resolutionsJson instanceof JsonArray array) {
            List<io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution> parsed =
                    new ArrayList<>();
            for (JsonValue item : array.values()) {
                parsed.add(StoreRecordCodec.approvalResolutionFromJson(item));
            }
            claimResolutions = List.copyOf(parsed);
        }
        current.replayApprovalUpdate(batch, run, claimResolutions, refs);
        return current;
    }

    /** Replays one persisted executing-lease renewal record. */
    private static SessionState replayApprovalLease(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        String batchId = SessionStoreJson.requiredString(object, "batchId");
        String claimId = SessionStoreJson.requiredString(object, "claimId");
        Instant leaseExpiresAt = Instant.parse(SessionStoreJson.requiredString(object, "leaseExpiresAt"));
        current.replayBatchLease(batchId, claimId, leaseExpiresAt);
        StoredRun run = optionalRunFromJson(object);
        if (run != null) {
            current.replayRunOwnership(run);
        }
        return current;
    }

    /** Replays one approval completion or cancellation transaction with entries and attachments. */
    private SessionState replayApprovalAppend(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        List<AttachmentRef> refs = attachmentsFromJson(object);
        StoredApprovalBatch batch = StoreRecordCodec.storedApprovalBatchFromJson(
                object.get("batch"), attachmentResolver(path));
        StoredRun run = optionalRunFromJson(object);
        current.replayApprovalAppend(loggedSnapshot, entries, refs, batch, run);
        return current;
    }

    /** Replays one atomic run start transaction. */
    private static SessionState replayRunStart(SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        List<AttachmentRef> refs = attachmentsFromJson(object);
        String operationKey = SessionStoreJson.requiredString(object, "operationKey");
        String runId = SessionStoreJson.requiredString(object, "runId");
        StoredRun run = StoreRecordCodec.runFromJson(object.get("run"));
        current.replayRunStart(loggedSnapshot, entries, refs, operationKey, runId, run);
        return current;
    }

    /** Replays one atomic run finish transaction. */
    private static SessionState replayRunFinish(SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        List<AttachmentRef> refs = attachmentsFromJson(object);
        String completedKey = SessionStoreJson.requiredString(object, "completedKey");
        String runId = SessionStoreJson.requiredString(object, "runId");
        StoredRun run = StoreRecordCodec.runFromJson(object.get("run"));
        current.replayRunFinish(loggedSnapshot, entries, refs, completedKey, runId, run);
        return current;
    }

    /** Replays one durable ownership-generation CAS. */
    private static SessionState replayRunOwnership(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        current.replayRunOwnership(StoreRecordCodec.runFromJson(object.get("run")));
        return current;
    }

    /** Decodes a required entries array from one log record. */
    private static List<SessionEntry> entriesFromJson(JsonValue value, Path path) {
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("Missing entries array in " + path);
        }
        List<SessionEntry> entries = new ArrayList<>();
        array.values().forEach(item -> entries.add(SessionStoreJson.entryFromJson(item)));
        return List.copyOf(entries);
    }

    /** Decodes optional attachment metadata references from one log record. */
    private static List<AttachmentRef> attachmentsFromJson(JsonObject object) {
        JsonValue value = object.get("attachments");
        if (value == null || value instanceof JsonNull) {
            return List.of();
        }
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("Attachments field must be an array");
        }
        List<AttachmentRef> references = new ArrayList<>();
        for (JsonValue item : array.values()) {
            references.add(StoreRecordCodec.attachmentRefFromJson(item));
        }
        return List.copyOf(references);
    }

    /** Decodes an optional updated run record stored alongside an approval transition. */
    private static StoredRun optionalRunFromJson(JsonObject object) {
        JsonValue value = object.get("run");
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        return StoreRecordCodec.runFromJson(value);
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

    /**
     * Encodes one approval batch while reusing existing session attachment refs by content digest and
     * collecting only genuinely new queued payloads for the same transaction.
     */
    private EncodedApprovalBatch encodeApprovalBatch(Log log, StoredApprovalBatch batch) {
        List<StoredAttachment> newAttachments = new ArrayList<>();
        List<AttachmentRef> refs = new ArrayList<>();
        AttachmentWriter writer = content -> {
            byte[] bytes = decodeQueueAttachment(content);
            String sha256 = sha256Bytes(bytes);
            String fileName = content instanceof DocumentContent document
                    ? document.fileName()
                    : null;
            AttachmentRef reference = log.state()
                    .findAttachmentRefByContent(
                            content.modality(),
                            content.mimeType(),
                            fileName,
                            bytes.length,
                            sha256)
                    .orElseGet(() -> {
                        AttachmentRef created = new AttachmentRef(
                                "att-" + java.util.UUID.randomUUID(),
                                content.modality(),
                                content.mimeType(),
                                fileName,
                                bytes.length,
                                sha256);
                        newAttachments.add(new StoredAttachment(created, bytes));
                        return created;
                    });
            if (refs.stream().noneMatch(existing -> existing.equals(reference))) {
                refs.add(reference);
            }
            return reference;
        };
        JsonObject json = StoreRecordCodec.storedApprovalBatchToJson(batch, writer);
        return new EncodedApprovalBatch(json, List.copyOf(newAttachments), List.copyOf(refs));
    }

    /** Decodes one queued attachment payload with a safe domain error on malformed Base64. */
    private static byte[] decodeQueueAttachment(AttachmentContent content) {
        try {
            return Base64.getDecoder().decode(content.base64Data());
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment(
                    "Pending queue attachment base64Data is not valid strict base64");
        }
    }

    /** Writes one encoded approval line and rolls back newly created payloads on failure. */
    private void writeLogWithEncodedAttachments(
            Path path, Log log, String line, EncodedApprovalBatch encoded) {
        AttachmentWrite written = writeAttachments(path, encoded.newAttachments());
        try {
            writeLog(path, append(log.lines(), line));
        } catch (RuntimeException error) {
            rollbackAttachments(written, error);
            throw error;
        }
    }

    /** Merges attachment references while preserving first-seen order and removing duplicates. */
    private static List<AttachmentRef> mergeRefs(
            List<AttachmentRef> first, List<AttachmentRef> second) {
        List<AttachmentRef> merged = new ArrayList<>();
        for (AttachmentRef reference : first) {
            if (!merged.contains(reference)) {
                merged.add(reference);
            }
        }
        for (AttachmentRef reference : second) {
            if (!merged.contains(reference)) {
                merged.add(reference);
            }
        }
        return List.copyOf(merged);
    }

    /** Encoded approval batch plus only the newly created payloads and all referenced metadata. */
    private record EncodedApprovalBatch(
            JsonObject json, List<StoredAttachment> newAttachments, List<AttachmentRef> refs) {
    }

    /** Serializes one suspended approval transaction line with optional queued attachment refs. */
    private static String approvalSuspendLine(
            SessionSnapshot snapshot,
            SessionEntry assistantEntry,
            JsonObject encodedBatch,
            StoredRun run,
            List<AttachmentRef> refs) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "approval-suspend")
                .put("snapshot", SessionStoreJson.snapshotToJson(snapshot))
                .put("entries", SessionStoreJson.entriesToJson(List.of(assistantEntry)))
                .put("batch", encodedBatch);
        if (run != null) {
            builder.put("run", StoreRecordCodec.runToJson(run));
        }
        if (!refs.isEmpty()) {
            builder.put("attachments", SessionStoreJson.attachmentRefsToJson(refs));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one approval update including optional frozen claim-time resolutions. */
    private static String approvalUpdateLine(
            JsonObject encodedBatch,
            StoredRun run,
            List<io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution> claimResolutions,
            List<AttachmentRef> refs) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "approval-update")
                .put("batch", encodedBatch);
        if (run != null) {
            builder.put("run", StoreRecordCodec.runToJson(run));
        }
        if (claimResolutions != null) {
            List<JsonValue> encoded = new ArrayList<>();
            for (io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution resolution :
                    claimResolutions) {
                encoded.add(StoreRecordCodec.approvalResolutionToJson(resolution));
            }
            builder.put("claimResolutions", JsonArray.of(encoded));
        }
        if (!refs.isEmpty()) {
            builder.put("attachments", SessionStoreJson.attachmentRefsToJson(refs));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one renewable executing-lease record. */
    private static String approvalLeaseLine(
            String batchId, String claimId, Instant leaseExpiresAt, StoredRun run) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "approval-lease")
                .put("batchId", batchId)
                .put("claimId", claimId)
                .put("leaseExpiresAt", leaseExpiresAt.toString());
        if (run != null) {
            builder.put("run", StoreRecordCodec.runToJson(run));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one approval completion or cancellation transaction line. */
    private static String approvalAppendLine(
            String kind,
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            List<AttachmentRef> refs,
            JsonObject encodedBatch,
            StoredRun run) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", kind)
                .put("snapshot", SessionStoreJson.snapshotToJson(snapshot))
                .put("entries", SessionStoreJson.entriesToJson(entries))
                .put("batch", encodedBatch);
        if (!refs.isEmpty()) {
            builder.put("attachments", SessionStoreJson.attachmentRefsToJson(refs));
        }
        if (run != null) {
            builder.put("run", StoreRecordCodec.runToJson(run));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one atomic run start transaction line. */
    private static String runStartLine(
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            List<AttachmentRef> refs,
            String operationKey,
            String runId,
            StoredRun run) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "run-start")
                .put("snapshot", SessionStoreJson.snapshotToJson(snapshot))
                .put("entries", SessionStoreJson.entriesToJson(entries))
                .put("operationKey", operationKey)
                .put("runId", runId)
                .put("run", StoreRecordCodec.runToJson(run));
        if (!refs.isEmpty()) {
            builder.put("attachments", SessionStoreJson.attachmentRefsToJson(refs));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one atomic run finish transaction line. */
    private static String runFinishLine(
            SessionSnapshot snapshot,
            List<SessionEntry> entries,
            List<AttachmentRef> refs,
            String completedKey,
            String runId,
            StoredRun terminalRun) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "run-finish")
                .put("snapshot", SessionStoreJson.snapshotToJson(snapshot))
                .put("entries", SessionStoreJson.entriesToJson(entries))
                .put("completedKey", completedKey)
                .put("runId", runId)
                .put("run", StoreRecordCodec.runToJson(terminalRun));
        if (!refs.isEmpty()) {
            builder.put("attachments", SessionStoreJson.attachmentRefsToJson(refs));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one durable ownership-generation CAS. */
    private static String runOwnershipLine(StoredRun run) {
        return SessionStoreJson.toJson(JsonObject.builder()
                .put("kind", "run-ownership")
                .put("run", StoreRecordCodec.runToJson(run))
                .build());
    }

    /** Extracts metadata references from stored attachments for log persistence. */
    private static List<AttachmentRef> refsOf(List<StoredAttachment> attachments) {
        return attachments.stream().map(StoredAttachment::reference).toList();
    }

    /** Rejects unsafe attachment identities before deriving any filesystem path. */
    private static String requireSafeAttachmentId(String attachmentId) {
        if (attachmentId == null || attachmentId.isBlank()) {
            throw JaException.invalidArgument("attachmentId cannot be null or blank");
        }
        if (attachmentId.length() > 256) {
            throw JaException.invalidArgument("attachmentId exceeds maximum length of 256");
        }
        if (attachmentId.equals(".") || attachmentId.equals("..") || attachmentId.contains("..")) {
            throw JaException.invalidArgument("attachmentId contains an unsafe path segment");
        }
        for (int index = 0; index < attachmentId.length(); index++) {
            char character = attachmentId.charAt(index);
            if (character == '/' || character == '\\' || character == '\u0000'
                    || Character.isISOControl(character)) {
                throw JaException.invalidArgument("attachmentId contains an unsafe character");
            }
        }
        return attachmentId;
    }

    /** Writes attachment payloads to temporary files and publishes them with atomic moves. */
    private AttachmentWrite writeAttachments(Path sessionPath, List<StoredAttachment> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return AttachmentWrite.none();
        }
        for (StoredAttachment attachment : attachments) {
            requireSafeAttachmentId(attachment.reference().attachmentId());
        }
        Path attachmentDir = attachmentDirectory(sessionPath);
        boolean directoryExisted = Files.exists(attachmentDir);
        List<Path> createdFiles = new ArrayList<>();
        try {
            if (!directoryExisted) {
                Files.createDirectories(attachmentDir);
            } else if (!Files.isDirectory(attachmentDir)) {
                throw new SessionStorageException(
                        "Attachment path is not a directory: " + attachmentDir, null);
            }
            cleanupAttachmentTemps(attachmentDir);
            for (StoredAttachment attachment : attachments) {
                String attachmentId = requireSafeAttachmentId(attachment.reference().attachmentId());
                Path target = attachmentFile(sessionPath, attachmentId);
                boolean existed = Files.exists(target);
                Path temporary = null;
                try {
                    temporary = Files.createTempFile(attachmentDir, "att-", ".tmp");
                    writeBytesDurably(temporary, attachment.content());
                    moveAtomically(temporary, target);
                } finally {
                    if (temporary != null) {
                        try {
                            Files.deleteIfExists(temporary);
                        } catch (IOException cleanupError) {
                            LOGGER.warn("Failed to delete temporary attachment file {}", temporary, cleanupError);
                        }
                    }
                }
                if (!existed) {
                    createdFiles.add(target);
                }
            }
            return new AttachmentWrite(attachmentDir, !directoryExisted, List.copyOf(createdFiles));
        } catch (IOException error) {
            rollbackAttachments(
                    new AttachmentWrite(
                            attachmentDir, !directoryExisted, List.copyOf(createdFiles)),
                    error);
            throw new SessionStorageException(
                    "Cannot write attachment payload for session file: " + sessionPath, error);
        } catch (RuntimeException error) {
            rollbackAttachments(
                    new AttachmentWrite(
                            attachmentDir, !directoryExisted, List.copyOf(createdFiles)),
                    error);
            throw error;
        }
    }

    /**
     * Removes newly created attachment files only when failure precedes publication of the log.
     *
     * <p>Once an atomic rename has completed, a directory-sync failure leaves durability uncertain
     * but the new log may already reference the attachment bodies. Deleting those bodies would
     * corrupt published history, so post-rename failures deliberately preserve every new payload.
     */
    private void rollbackAttachments(AttachmentWrite written, Exception failure) {
        if (written == null
                || written.directory() == null
                || causedByPostRenameFailure(failure)) {
            return;
        }
        for (Path file : written.createdFiles()) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException cleanupError) {
                LOGGER.warn("Failed to roll back attachment file {}", file, cleanupError);
            }
        }
        if (written.directoryCreated()) {
            try {
                Files.deleteIfExists(written.directory());
            } catch (IOException cleanupError) {
                LOGGER.warn("Failed to remove rollback attachment directory {}", written.directory(), cleanupError);
            }
        }
    }

    /** Removes leftover attachment temporary files under the session lock. */
    private void cleanupAttachmentTemps(Path attachmentDir) {
        if (!Files.isDirectory(attachmentDir)) {
            return;
        }
        try (Stream<Path> files = Files.list(attachmentDir)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> requiredFileName(path).endsWith(".tmp"))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException error) {
                            LOGGER.warn("Failed to delete orphan attachment temp {}", path, error);
                        }
                    });
        } catch (IOException error) {
            LOGGER.warn("Failed to scan attachment directory {} for temp files", attachmentDir, error);
        }
    }

    /** Removes leftover log temporary files for one session under the session lock. */
    private void cleanupOrphanedLogTemps(Path sessionPath) {
        String prefix = requiredFileName(sessionPath);
        try (Stream<Path> files = Files.list(directory)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = requiredFileName(path);
                        return name.startsWith(prefix) && name.endsWith(".tmp");
                    })
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException error) {
                            LOGGER.warn("Failed to delete orphan session temp file {}", path, error);
                        }
                    });
        } catch (IOException error) {
            LOGGER.warn("Failed to scan session directory for temp files: {}", directory, error);
        }
    }

    /** Derives the session-private attachment directory from the hashed session file name. */
    private Path attachmentDirectory(Path sessionPath) {
        String fileName = requiredFileName(sessionPath);
        String base = fileName.endsWith(FILE_SUFFIX)
                ? fileName.substring(0, fileName.length() - FILE_SUFFIX.length())
                : fileName;
        Path result = directory.resolve(base + ATTACHMENT_SUFFIX).normalize();
        if (!result.startsWith(directory)) {
            throw new SessionStorageException("Unsafe attachment directory resolution", null);
        }
        return result;
    }

    /** Resolves one attachment payload path using its SHA-256 digest as filename to block traversal. */
    private Path attachmentFile(Path sessionPath, String attachmentId) {
        Path attachmentDir = attachmentDirectory(sessionPath);
        Path result = attachmentDir.resolve(sha256Hex(attachmentId) + ATTACHMENT_FILE_SUFFIX).normalize();
        if (!result.startsWith(attachmentDir)) {
            throw new SessionStorageException("Unsafe attachment file resolution", null);
        }
        return result;
    }

    /** Deletes an attachment directory tree if present. */
    private void deleteDirectoryRecursively(Path target) {
        if (!Files.exists(target)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(target)) {
            List<Path> ordered = paths.sorted(Comparator.reverseOrder()).toList();
            for (Path path : ordered) {
                Files.deleteIfExists(path);
            }
        } catch (IOException error) {
            throw new SessionStorageException("Cannot delete attachment directory: " + target, error);
        }
    }

    /** Atomically and durably replaces a log with its complete new line set. */
    private void writeLog(Path path, List<String> lines) {
        cleanupOrphanedLogTemps(path);
        cleanupAttachmentTemps(attachmentDirectory(path));
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, requiredFileName(path), ".tmp");
            writeBytesDurably(temporary, encodeLines(lines));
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

    /**
     * Validates the target parent before an atomic same-directory move, then syncs that exact
     * directory where supported so a root path cannot fail after the rename has published data.
     */
    private void moveAtomically(Path temporary, Path path) throws IOException {
        Path parent = path.getParent();
        if (parent == null) {
            throw new SessionStorageException("Target path must include a parent directory", null);
        }
        boolean renamed = false;
        try {
            Files.move(
                    temporary,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            renamed = true;
        } catch (AtomicMoveNotSupportedException error) {
            throw new SessionStorageException("Atomic move is not supported for " + path, error);
        }
        if (renamed) {
            try {
                directorySyncer.force(parent);
            } catch (IOException error) {
                throw new PostRenameDurabilityException(path, error);
            }
        }
    }

    /** Returns whether a failure chain proves that an atomic rename already published data. */
    private static boolean causedByPostRenameFailure(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof PostRenameDurabilityException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Flushes bytes through a forced channel before a temporary file becomes visible. */
    private static void writeBytesDurably(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(
                path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    /** Encodes log lines exactly as line-terminated UTF-8 text. */
    private static byte[] encodeLines(List<String> lines) {
        String separator = System.lineSeparator();
        StringBuilder encoded = new StringBuilder();
        for (String line : lines) {
            encoded.append(line).append(separator);
        }
        return encoded.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Flushes directory metadata to disk after an atomic rename.
     *
     * <p>Only genuinely unsupported platform operations are tolerated: an
     * {@link UnsupportedOperationException} from the provider, or a Windows
     * {@link AccessDeniedException} specifically while opening the directory handle. Every real
     * I/O failure during {@link FileChannel#force(boolean)} (or opening a directory on a supported
     * platform) propagates so disk/durability failures are never silently swallowed.
     *
     * @param directory directory whose entry table must be durable
     * @throws IOException when the platform supports directory sync but the sync failed
     */
    private static void forceDirectory(Path directory) throws IOException {
        if (directory == null) {
            return;
        }
        FileChannel channel;
        try {
            channel = FileChannel.open(directory, StandardOpenOption.READ);
        } catch (UnsupportedOperationException error) {
            LOGGER.debug(
                    "Directory durability sync is unsupported by the platform for {}: {}",
                    directory,
                    error.toString());
            return;
        } catch (AccessDeniedException error) {
            if (isWindowsPlatform()) {
                LOGGER.debug(
                        "Directory durability sync is not openable on Windows for {}: {}",
                        directory,
                        error.toString());
                return;
            }
            throw error;
        }
        try (channel) {
            channel.force(true);
        }
    }

    /** Returns whether the current platform is Windows for directory-handle semantics. */
    private static boolean isWindowsPlatform() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win");
    }

    /** Returns all session files in deterministic path order. */
    private List<Path> sessionFiles() {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> requiredFileName(path).endsWith(FILE_SUFFIX))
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
        return directory.resolve(sha256Hex(identity) + FILE_SUFFIX).normalize();
    }

    /** Computes a lowercase hexadecimal SHA-256 digest for filenames and attachment identities. */
    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder(hash.length * 2);
            for (byte item : hash) {
                int unsigned = item & 0xff;
                encoded.append(Character.forDigit((unsigned >>> 4) & 0x0f, 16));
                encoded.append(Character.forDigit(unsigned & 0x0f, 16));
            }
            return encoded.toString();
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
            Path lockPath = path.resolveSibling(requiredFileName(path) + LOCK_SUFFIX);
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

    /**
     * Returns a path's required file name, rejecting root or empty paths explicitly instead of
     * allowing a provider-dependent null dereference during locking or temporary-file creation.
     */
    private static String requiredFileName(Path path) {
        Objects.requireNonNull(path, "path");
        return Objects.requireNonNull(path.getFileName(), "Path must include a file name").toString();
    }

    /** Normalizes a nullable partition value. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    /** Replay result containing both mutable state and original lines for the next atomic append. */
    private record Log(SessionState state, List<String> lines) {
    }

    /** Tracks files created by one attachment write transaction for rollback on failure. */
    private record AttachmentWrite(Path directory, boolean directoryCreated, List<Path> createdFiles) {
        /** Empty outcome used when a transaction carries no attachment payloads. */
        private static AttachmentWrite none() {
            return new AttachmentWrite(null, false, List.of());
        }
    }

    /** Intermediate due-approval record carrying the fixed expiry used for deterministic ordering. */
    private record DueApproval(Instant expiresAt, ExpiredApprovalRef reference) {
        private static final Comparator<DueApproval> ORDER = Comparator.comparing(DueApproval::expiresAt)
                .thenComparing(item -> item.reference().sessionKey().tenantId())
                .thenComparing(item -> item.reference().sessionKey().userId())
                .thenComparing(item -> item.reference().sessionKey().sessionId())
                .thenComparing(item -> item.reference().batchId())
                .thenComparing(item -> item.reference().approvalId());
    }
}
