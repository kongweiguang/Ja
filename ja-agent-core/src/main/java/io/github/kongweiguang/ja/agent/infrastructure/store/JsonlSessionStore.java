/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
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
import java.time.Instant;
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
                    rollbackAttachments(written);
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
                rollbackAttachments(written);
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
                return Optional.of(new StoredAttachment(reference.get(), Files.readAllBytes(file)));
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
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            OperationAppendResult result = log.state().startRun(
                    expectedVersion, expectedTipEntryId, initialBatch, run, operationKey);
            if (result.existingOperation()) {
                return result;
            }
            List<AttachmentRef> refs = refsOf(initialBatch.attachments());
            AttachmentWrite written = writeAttachments(path, initialBatch.attachments());
            try {
                String line = runStartLine(
                        result.snapshot(), initialBatch.entries(), refs, operationKey, result.runId(), run);
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written);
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
            SessionSnapshot snapshot = log.state().finishRun(
                    expectedVersion, expectedTipEntryId, finalBatch, terminalRun, operationKey);
            if (alreadyCompleted) {
                return snapshot;
            }
            List<AttachmentRef> refs = refsOf(finalBatch.attachments());
            AttachmentWrite written = writeAttachments(path, finalBatch.attachments());
            try {
                String line = runFinishLine(
                        snapshot,
                        finalBatch.entries(),
                        refs,
                        completedKey,
                        terminalRun.runId(),
                        terminalRun);
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written);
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
            SessionState state = SessionState.seeded(childKey, title, metadata, seed, attachments);
            SessionSnapshot finalSnapshot = state.snapshot();
            SessionSnapshot header = new SessionSnapshot(
                    childKey,
                    0L,
                    null,
                    finalSnapshot.title(),
                    finalSnapshot.metadata(),
                    finalSnapshot.createdAt(),
                    finalSnapshot.createdAt());
            List<AttachmentRef> refs = refsOf(attachments);
            AttachmentWrite written = writeAttachments(path, attachments);
            try {
                List<String> lines = List.of(
                        SessionStoreJson.line("session", header, null, null, null),
                        SessionStoreJson.line(
                                "entries", finalSnapshot, state.entries(), null, null, refs));
                writeLog(path, lines);
            } catch (RuntimeException error) {
                rollbackAttachments(written);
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
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            SessionSnapshot snapshot = log.state().suspendBatch(
                    expectedVersion, expectedTipEntryId, assistantEntry, batch);
            StoredApprovalBatch stored = log.state().findBatch(batch.batchId()).orElseThrow();
            StoredRun run = log.state()
                    .findRun(stored.batch().continuation().runId())
                    .orElse(null);
            writeLog(
                    path,
                    append(log.lines(), approvalSuspendLine(snapshot, assistantEntry, stored, run)));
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
                writeLog(path, append(log.lines(), approvalUpdateLine(stored, null)));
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
            writeLog(path, append(log.lines(), approvalUpdateLine(stored, run)));
            return claimed;
        });
    }

    /** Atomically appends tool results and closes the executing batch owned by the claim. */
    @Override
    public SessionSnapshot completeBatch(
            SessionKey key, ApprovalClaim claim, EntryBatch toolResultBatch) {
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResultBatch, "toolResultBatch");
        Path path = fileFor(key);
        return withLock(path, () -> {
            Log log = readRequiredLog(path, key);
            StoredApprovalBatch before = log.state().findBatch(claim.batchId()).orElse(null);
            boolean alreadyCompleted = before != null
                    && before.state() == ApprovalBatchStatus.COMPLETED
                    && Objects.equals(before.claimId(), claim.claimId());
            SessionSnapshot snapshot = log.state().completeBatch(claim, toolResultBatch);
            if (alreadyCompleted) {
                return snapshot;
            }
            StoredApprovalBatch updated = log.state().findBatch(claim.batchId()).orElseThrow();
            List<AttachmentRef> refs = refsOf(toolResultBatch.attachments());
            AttachmentWrite written = writeAttachments(path, toolResultBatch.attachments());
            try {
                String line = approvalAppendLine(
                        "approval-complete", snapshot, toolResultBatch.entries(), refs, updated, null);
                writeLog(path, append(log.lines(), line));
            } catch (RuntimeException error) {
                rollbackAttachments(written);
                throw error;
            }
            return snapshot;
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
            String line = approvalAppendLine(
                    "approval-cancel",
                    snapshot,
                    cancellationEntries,
                    List.of(),
                    updated,
                    run);
            writeLog(path, append(log.lines(), line));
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
            writeLog(path, append(log.lines(), approvalUpdateLine(updated, null)));
            return null;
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
                    case "approval-complete", "approval-cancel" ->
                        state = replayApprovalAppend(state, object, path);
                    case "run-start" -> state = replayRunStart(state, object, path);
                    case "run-finish" -> state = replayRunFinish(state, object, path);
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
    private static SessionState replayApprovalSuspend(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        if (entries.size() != 1) {
            throw JaException.protocolError("Approval suspend record must contain one assistant entry in " + path);
        }
        StoredApprovalBatch batch = StoreRecordCodec.storedApprovalBatchFromJson(object.get("batch"));
        StoredRun run = optionalRunFromJson(object);
        current.replayApprovalSuspend(loggedSnapshot, entries.getFirst(), batch, run);
        return current;
    }

    /** Replays one approval batch state update that does not append entries. */
    private static SessionState replayApprovalUpdate(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        StoredApprovalBatch batch = StoreRecordCodec.storedApprovalBatchFromJson(object.get("batch"));
        StoredRun run = optionalRunFromJson(object);
        current.replayApprovalUpdate(batch, run);
        return current;
    }

    /** Replays one approval completion or cancellation transaction with entries and attachments. */
    private static SessionState replayApprovalAppend(
            SessionState state, JsonObject object, Path path) {
        SessionState current = requireReplayState(state, path);
        SessionSnapshot loggedSnapshot = SessionStoreJson.snapshotFromJson(object.get("snapshot"));
        List<SessionEntry> entries = entriesFromJson(object.get("entries"), path);
        List<AttachmentRef> refs = attachmentsFromJson(object);
        StoredApprovalBatch batch = StoreRecordCodec.storedApprovalBatchFromJson(object.get("batch"));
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

    /** Serializes one suspended approval transaction line. */
    private static String approvalSuspendLine(
            SessionSnapshot snapshot,
            SessionEntry assistantEntry,
            StoredApprovalBatch batch,
            StoredRun run) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "approval-suspend")
                .put("snapshot", SessionStoreJson.snapshotToJson(snapshot))
                .put("entries", SessionStoreJson.entriesToJson(List.of(assistantEntry)))
                .put("batch", StoreRecordCodec.storedApprovalBatchToJson(batch));
        if (run != null) {
            builder.put("run", StoreRecordCodec.runToJson(run));
        }
        return SessionStoreJson.toJson(builder.build());
    }

    /** Serializes one approval batch update line with an optional updated run record. */
    private static String approvalUpdateLine(StoredApprovalBatch batch, StoredRun run) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", "approval-update")
                .put("batch", StoreRecordCodec.storedApprovalBatchToJson(batch));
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
            StoredApprovalBatch batch,
            StoredRun run) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", kind)
                .put("snapshot", SessionStoreJson.snapshotToJson(snapshot))
                .put("entries", SessionStoreJson.entriesToJson(entries))
                .put("batch", StoreRecordCodec.storedApprovalBatchToJson(batch));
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
                    Files.write(
                            temporary,
                            attachment.content(),
                            StandardOpenOption.WRITE,
                            StandardOpenOption.TRUNCATE_EXISTING);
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
            rollbackAttachments(new AttachmentWrite(
                    attachmentDir, !directoryExisted, List.copyOf(createdFiles)));
            throw new SessionStorageException(
                    "Cannot write attachment payload for session file: " + sessionPath, error);
        } catch (RuntimeException error) {
            rollbackAttachments(new AttachmentWrite(
                    attachmentDir, !directoryExisted, List.copyOf(createdFiles)));
            throw error;
        }
    }

    /** Removes newly created attachment files when the enclosing transaction fails. */
    private void rollbackAttachments(AttachmentWrite written) {
        if (written == null || written.directory() == null) {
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
                    .filter(path -> path.getFileName().toString().endsWith(".tmp"))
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
        String prefix = sessionPath.getFileName().toString();
        try (Stream<Path> files = Files.list(directory)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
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
        String fileName = sessionPath.getFileName().toString();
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

    /** Atomically replaces a log with its complete new line set. */
    private void writeLog(Path path, List<String> lines) {
        cleanupOrphanedLogTemps(path);
        cleanupAttachmentTemps(attachmentDirectory(path));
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
