/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.store.transition.BatchClosureValidator;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.RetentionBatchResult;
import io.github.kongweiguang.ja.agent.store.RunStateSummary;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.session.OperationKeys;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.execution.JdbcCheckpointDao;
import io.github.kongweiguang.ja.agent.store.jdbc.execution.JdbcRunDao;
import io.github.kongweiguang.ja.agent.store.jdbc.execution.JdbcToolIntentDao;
import io.github.kongweiguang.ja.agent.store.jdbc.journal.JdbcJournalDao;
import io.github.kongweiguang.ja.agent.store.jdbc.maintenance.JdbcMaintenanceDao;
import io.github.kongweiguang.ja.agent.store.jdbc.session.JdbcAttachmentDao;
import io.github.kongweiguang.ja.agent.store.jdbc.session.JdbcEntryDao;
import io.github.kongweiguang.ja.agent.store.jdbc.session.JdbcSessionDao;
import io.github.kongweiguang.ja.agent.store.jdbc.suspension.JdbcSuspensionDao;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Clean-slate Ja 1.0 relational {@link AgentStore} coordinating all five persistence ports over
 * the 10-table JDBC schema inside single-transaction boundaries.
 *
 * <p>Enforces the strict lock order {@code Session -> Run -> Checkpoint -> Intent/Suspension ->
 * Journal} across every mutation, and locks parent/child sessions in canonical key order during
 * {@link #admitChildRun(ChildRunAdmission)} so concurrent workers never deadlock. Subpackage DAOs
 * never commit or roll back; this coordinator owns every connection and transaction lifecycle.
 *
 * @author kongweiguang
 */
public final class JdbcAgentStore implements AgentStore {
    /** Reserved actor identity accepted for trusted clock-driven suspension expirations. */
    private static final String SYSTEM_EXPIRY_ACTOR = "system:expiry";
    private static final int MAX_RETENTION_PAGE_SIZE = 256;

    private static final Comparator<SessionKey> SESSION_KEY_ORDER = Comparator
            .comparing(SessionKey::tenantId)
            .thenComparing(SessionKey::userId)
            .thenComparing(SessionKey::sessionId);

    private final DataSource dataSource;
    private final Clock clock;
    private final JdbcSessionDao sessionDao;
    private final JdbcEntryDao entryDao;
    private final JdbcAttachmentDao attachmentDao;
    private final JdbcRunDao runDao;
    private final JdbcCheckpointDao checkpointDao;
    private final JdbcToolIntentDao intentDao;
    private final JdbcSuspensionDao suspensionDao;
    private final JdbcJournalDao journalDao;
    private final JdbcMaintenanceDao maintenanceDao;

    /** Creates a JDBC store using the default Jackson JSON codec and UTC system clock. */
    public JdbcAgentStore(DataSource dataSource) {
        this(dataSource, new JacksonJsonCodec(), Clock.systemUTC());
    }

    /** Creates a JDBC store using a caller-configured JSON codec and UTC system clock. */
    public JdbcAgentStore(DataSource dataSource, JsonCodec jsonCodec) {
        this(dataSource, jsonCodec, Clock.systemUTC());
    }

    /** Creates a JDBC store using caller-supplied data source, JSON codec, and clock. */
    public JdbcAgentStore(DataSource dataSource, JsonCodec jsonCodec, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        JdbcCodec codec = new JdbcCodec(Objects.requireNonNull(jsonCodec, "jsonCodec"));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sessionDao = new JdbcSessionDao(codec);
        this.entryDao = new JdbcEntryDao(codec);
        this.attachmentDao = new JdbcAttachmentDao();
        this.runDao = new JdbcRunDao(codec);
        this.checkpointDao = new JdbcCheckpointDao(codec);
        this.intentDao = new JdbcToolIntentDao(codec);
        this.suspensionDao = new JdbcSuspensionDao(codec);
        this.journalDao = new JdbcJournalDao(codec);
        this.maintenanceDao = new JdbcMaintenanceDao(sessionDao);
    }

    /** Creates an empty session header or rejects duplicate tenant-scoped identities. */
    @Override
    public SessionSnapshot create(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        return JdbcTransactions.execute(
                dataSource,
                "create session",
                connection -> sessionDao.create(
                        connection, key, title, metadata, JdbcTransactions.nowMillis(clock)));
    }

    /** Finds a session header by its full tenant-scoped identity. */
    @Override
    public Optional<SessionSnapshot> find(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return JdbcTransactions.read(
                dataSource, "find session", connection -> sessionDao.find(connection, key));
    }

    /** Reads the session header and active path back to the effective compaction boundary in one transaction. */
    @Override
    public SessionReadView readActive(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return JdbcTransactions.execute(dataSource, "read active session", connection -> {
            SessionSnapshot session = requireSession(connection, key, false);
            return entryDao.readActive(connection, session);
        });
    }

    /** Loads the complete session tree including dead branches in one consistent transaction. */
    @Override
    public SessionTree readTree(SessionKey key) {
        Objects.requireNonNull(key, "key");
        return JdbcTransactions.execute(dataSource, "read session tree", connection -> {
            SessionSnapshot session = requireSession(connection, key, false);
            List<SessionEntry> entries = entryDao.readTree(connection, key);
            return new SessionTree(session, entries);
        });
    }

    /** Moves only the active tip pointer without copying history, guarding against active runs/suspensions. */
    @Override
    public SessionSnapshot branch(SessionKey key, long expectedVersion, String targetEntryId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(targetEntryId, "targetEntryId");
        return JdbcTransactions.execute(dataSource, "branch session", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            SessionSnapshot session = requireSession(connection, key, forUpdate);
            ensureNotBusyForHeaderMutation(connection, session);
            verifyVersion(session, expectedVersion);
            if (!entryDao.exists(connection, key, targetEntryId)) {
                throw JaException.invalidArgument("Unknown target entry: " + targetEntryId);
            }
            if (targetEntryId.equals(session.tipEntryId())) {
                return session;
            }
            SessionSnapshot updated = new SessionSnapshot(
                    session.key(),
                    Math.addExact(session.version(), 1L),
                    targetEntryId,
                    session.activeRunId(),
                    session.title(),
                    session.metadata(),
                    session.createdAt(),
                    JdbcTransactions.nowMillis(clock),
                    session.archivedAt());
            sessionDao.updateHeader(connection, updated);
            return updated;
        });
    }

    /** Updates session title and metadata using optimistic-lock compare-and-set. */
    @Override
    public SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        return JdbcTransactions.execute(dataSource, "update session metadata", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            SessionSnapshot session = requireSession(connection, key, forUpdate);
            ensureNotBusyForHeaderMutation(connection, session);
            verifyVersion(session, expectedVersion);
            SessionSnapshot updated = new SessionSnapshot(
                    session.key(),
                    Math.addExact(session.version(), 1L),
                    session.tipEntryId(),
                    session.activeRunId(),
                    title,
                    metadata,
                    session.createdAt(),
                    JdbcTransactions.nowMillis(clock),
                    session.archivedAt());
            sessionDao.updateHeader(connection, updated);
            return updated;
        });
    }

    /** Finds one stored binary attachment payload scoped by session and attachment identity. */
    @Override
    public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(attachmentId, "attachmentId");
        return JdbcTransactions.read(
                dataSource,
                "find attachment",
                connection -> attachmentDao.find(connection, key, attachmentId));
    }

    /** Deletes an idle session and cascades all dependent records; rejects busy or unknown-outcome sessions. */
    @Override
    public void delete(SessionKey key) {
        Objects.requireNonNull(key, "key");
        JdbcTransactions.execute(dataSource, "delete session", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            Optional<SessionSnapshot> existing = sessionDao.lock(connection, key, forUpdate);
            if (existing.isEmpty()) {
                return null;
            }
            ensureIdleForMaintenance(connection, existing.get());
            sessionDao.delete(connection, key);
            return null;
        });
    }

    /** Atomically creates a child session populated with a frozen context seed and attachments. */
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
        Instant now = JdbcTransactions.nowMillis(clock);
        SeededData seeded = buildSeededData(childKey, seed, attachments);
        return JdbcTransactions.execute(dataSource, "create seeded session", connection -> {
            SessionSnapshot initial = sessionDao.create(connection, childKey, title, metadata, now);
            entryDao.insertEntries(connection, childKey, seeded.entries());
            attachmentDao.validateAndInsert(
                    connection, childKey, seeded.entries(), seeded.attachments(), now);
            SessionSnapshot updated = applyEntriesAndSlot(
                    initial, seeded.entries(), null, now);
            if (!updated.equals(initial)) {
                sessionDao.updateHeader(connection, updated);
            }
            return updated;
        });
    }

    /** Atomically starts a new run or replays an already-bound idempotent operation. */
    @Override
    public CommitResult start(StartRunCommand command) {
        Objects.requireNonNull(command, "command");
        OperationKeys.requireValidOperationKey(command.operationKey());
        return JdbcTransactions.execute(dataSource, "start run", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            SessionKey sessionKey = command.sessionKey();
            SessionSnapshot session = requireSession(connection, sessionKey, forUpdate);

            // Operation-key replay intentionally precedes slot, version, and tip checks.
            Optional<JdbcRunDao.OperationBinding> existingOp =
                    runDao.findOperation(connection, sessionKey, command.operationKey());
            if (existingOp.isPresent()) {
                return replayOperation(
                        connection,
                        session,
                        command.operationKey(),
                        command.requestFingerprint(),
                        existingOp.get());
            }

            if (session.activeRunId() != null) {
                throw new SessionBusyException(session.sessionId());
            }
            verifyVersion(session, command.expectedSessionVersion());
            verifyTip(session, command.expectedTipEntryId());
            StoredRun incoming = command.run();
            if (runDao.findRun(connection, incoming.key()).isPresent()) {
                throw new SessionConflictException(
                        session.sessionId(), "Run already exists: " + incoming.runId());
            }
            if (session.archivedAt() != null) {
                throw JaException.executionRejected(
                        "Cannot start a run in archived session: " + session.sessionId());
            }

            List<SessionEntry> entries = validateEntries(
                    connection,
                    session,
                    command.expectedSessionVersion(),
                    command.expectedTipEntryId(),
                    command.initialBatch().entries());
            Instant now = JdbcTransactions.nowMillis(clock);
            String firstEntryId = incoming.firstEntryId() != null
                    ? incoming.firstEntryId()
                    : (entries.isEmpty() ? null : entries.getFirst().id());
            StoredRun storedRun = new StoredRun(
                    incoming.key(),
                    incoming.state(),
                    incoming.phase(),
                    incoming.revision(),
                    command.fence(),
                    firstEntryId,
                    incoming.finalEntryId(),
                    incoming.profile(),
                    incoming.accounting(),
                    incoming.outputContractId(),
                    incoming.outputContractFingerprint(),
                    incoming.parentSessionId(),
                    incoming.parentRunId(),
                    incoming.subrunDepth(),
                    incoming.errorCode(),
                    incoming.errorMessage(),
                    incoming.terminalResultJson(),
                    incoming.createdAt(),
                    now,
                    incoming.completedAt(),
                    incoming.cancellation());

            entryDao.insertEntries(connection, sessionKey, entries);
            attachmentDao.validateAndInsert(
                    connection, sessionKey, entries, command.initialBatch().attachments(), now);
            SessionSnapshot updatedSession = applyEntriesAndSlot(
                    session, entries, storedRun.runId(), now);
            sessionDao.updateHeader(connection, updatedSession);
            runDao.insertRun(connection, storedRun);
            runDao.insertOperation(
                    connection,
                    sessionKey,
                    command.operationKey(),
                    command.requestFingerprint(),
                    storedRun.runId(),
                    now);
            checkpointDao.upsert(connection, command.checkpoint(), now);
            JdbcJournalDao.AppendResult journal = journalDao.append(
                    connection, storedRun.key(), command.events(), now);
            return new CommitResult(
                    updatedSession,
                    storedRun,
                    command.checkpoint(),
                    journal.highWatermark(),
                    journal.appendedEvents(),
                    false);
        });
    }

    /** Attempts to claim execution ownership of a recoverable run with a strictly higher generation. */
    @Override
    public Optional<ExecutionFence> claim(
            RunKey runKey, String ownerId, Instant now, Instant leaseUntil) {
        Objects.requireNonNull(runKey, "runKey");
        if (ownerId == null || ownerId.isBlank()) {
            throw JaException.invalidArgument("ownerId cannot be blank");
        }
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(leaseUntil, "leaseUntil");
        return JdbcTransactions.execute(dataSource, "claim run", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            if (sessionDao.lock(connection, runKey.sessionKey(), forUpdate).isEmpty()) {
                return Optional.empty();
            }
            Optional<JdbcRunDao.RunRecord> maybeRecord = runDao.lockRun(connection, runKey, forUpdate);
            if (maybeRecord.isEmpty()) {
                return Optional.empty();
            }
            JdbcRunDao.RunRecord record = maybeRecord.get();
            StoredRun run = record.run();
            if (!isClaimable(connection, run, now)) {
                return Optional.empty();
            }
            long nextGeneration = Math.addExact(record.rawGeneration(), 1L);
            ExecutionFence newFence = new ExecutionFence(ownerId, nextGeneration, leaseUntil);
            RunState nextState = switch (run.state()) {
                case ACCEPTED, SUSPENDED, RUNNING -> RunState.RUNNING;
                case CANCEL_REQUESTED -> RunState.CANCEL_REQUESTED;
                default -> throw JaException.internalError(
                        "Unexpected claimable run state: " + run.state(), null);
            };
            StoredRun updated = copyRun(
                    run,
                    nextState,
                    run.phase(),
                    run.revision(),
                    newFence,
                    run.firstEntryId(),
                    run.finalEntryId(),
                    run.accounting(),
                    run.errorCode(),
                    run.errorMessage(),
                    run.terminalResultJson(),
                    now.truncatedTo(ChronoUnit.MILLIS),
                    run.completedAt());
            runDao.updateRun(connection, updated, nextGeneration);
            return Optional.of(newFence);
        });
    }

    /**
     * Renews an active execution lease only when {@code fence} matches owner and generation,
     * still extending the lease when cancellation has been requested so the owner finishes cleanup
     * safely without losing exclusive ownership.
     */
    @Override
    public RenewResult renew(RunKey runKey, ExecutionFence fence, Instant newLeaseUntil) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(fence, "fence");
        Objects.requireNonNull(newLeaseUntil, "newLeaseUntil");
        return JdbcTransactions.execute(dataSource, "renew run lease", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            if (sessionDao.lock(connection, runKey.sessionKey(), forUpdate).isEmpty()) {
                return RenewResult.fenceLost();
            }
            Optional<JdbcRunDao.RunRecord> maybeRecord = runDao.lockRun(connection, runKey, forUpdate);
            if (maybeRecord.isEmpty()) {
                return RenewResult.fenceLost();
            }
            Instant now = JdbcTransactions.nowMillis(clock);
            RenewResult evaluation = RunTransitionRules.evaluateRenew(
                    maybeRecord.get().run(), fence, now, newLeaseUntil);
            if (!evaluation.isOwned()) {
                return evaluation;
            }
            boolean extended = runDao.renew(
                    connection, runKey, fence, evaluation.fence().leaseUntil(), now);
            return extended ? evaluation : RenewResult.fenceLost();
        });
    }

    /**
     * Durably records a monotonic {@link CancellationIntent} without mutating {@code owner_id},
     * {@code generation}, or {@code run_revision} while another owner holds a live lease.
     */
    @Override
    public CancelResult requestCancel(CancelRequest request) {
        Objects.requireNonNull(request, "request");
        return JdbcTransactions.execute(dataSource, "request run cancel", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            RunKey runKey = request.runKey();
            SessionSnapshot session = requireSession(connection, runKey.sessionKey(), forUpdate);
            JdbcRunDao.RunRecord record = runDao.lockRun(connection, runKey, forUpdate)
                    .orElseThrow(() -> new SessionConflictException(
                            session.sessionId(), "Unknown run: " + runKey.runId()));
            StoredRun run = record.run();
            Instant now = JdbcTransactions.nowMillis(clock);
            RunTransitionRules.CancelPlan plan = RunTransitionRules.planCancel(run, request, now);
            if (run.state().isTerminal()) {
                return plan.toResult(runKey);
            }
            CancellationIntent effective = plan.effectiveIntent();
            if (plan.closeOpenSuspension()) {
                for (SuspensionBatch batch : suspensionDao.findOpenOrReadyForRun(
                        connection, runKey, forUpdate)) {
                    cancelSuspensionBatch(connection, batch, effective.actor(), now);
                }
            }
            if (plan.targetState() == RunState.CANCELLED) {
                runDao.convergeCancelled(connection, runKey, effective, now);
                checkpointDao.delete(connection, runKey);
                if (run.runId().equals(session.activeRunId())) {
                    SessionSnapshot released = new SessionSnapshot(
                            session.key(),
                            Math.addExact(session.version(), 1L),
                            session.tipEntryId(),
                            null,
                            session.title(),
                            session.metadata(),
                            session.createdAt(),
                            now,
                            session.archivedAt());
                    sessionDao.updateHeader(connection, released);
                }
                appendCancelJournalEvent(
                        connection,
                        runKey,
                        effective,
                        RunTransitionRules.EVENT_RUN_CANCELLED,
                        plan.targetState(),
                        now);
            } else if (plan.newlyRequested()) {
                runDao.updateCancellationIntent(connection, runKey, effective, now);
                appendCancelJournalEvent(
                        connection,
                        runKey,
                        effective,
                        RunTransitionRules.EVENT_RUN_CANCEL_REQUESTED,
                        plan.targetState(),
                        now);
            }
            return plan.toResult(runKey);
        });
    }

    private void appendCancelJournalEvent(
            Connection connection,
            RunKey runKey,
            CancellationIntent intent,
            String eventType,
            RunState targetState,
            Instant now) throws SQLException {
        JsonObject payload = JsonObject.builder()
                .put("operationKey", intent.operationKey())
                .put("actor", intent.actor())
                .put("reason", intent.reason())
                .put("state", targetState.name())
                .build();
        journalDao.append(connection, runKey, List.of(new JournalEventDraft(eventType, null, payload)), now);
    }

    /** Batch-loads lightweight {@link RunStatus} projections without large JSON columns. */
    @Override
    public Map<RunKey, RunStatus> findRunStatuses(Collection<RunKey> keys) {
        Objects.requireNonNull(keys, "keys");
        if (keys.isEmpty()) {
            return Map.of();
        }
        return JdbcTransactions.read(
                dataSource,
                "find run statuses",
                connection -> runDao.findRunStatuses(connection, keys));
    }

    /**
     * Summarizes effective run state counts via a single SQL aggregation over {@code ja_run} and
     * aggregates persisted {@code estimatedCost} values by normalized currency within one
     * read-only snapshot transaction so counts and costs reflect the same database view.
     */
    @Override
    public RunStateSummary summarizeRunStates() {
        return JdbcTransactions.readSnapshot(
                dataSource,
                "summarize run states",
                runDao::summarizeRunStates);
    }

    /** Executes one atomic {@link RunCommit} transaction across all affected store tables. */
    @Override
    public CommitResult commit(RunCommit commit) {
        Objects.requireNonNull(commit, "commit");
        return JdbcTransactions.execute(dataSource, "commit run transition", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            RunKey runKey = commit.runKey();
            SessionSnapshot session = requireSession(connection, runKey.sessionKey(), forUpdate);
            JdbcRunDao.RunRecord record = runDao.lockRun(connection, runKey, forUpdate)
                    .orElseThrow(() -> new SessionConflictException(
                            session.sessionId(), "Unknown run: " + runKey.runId()));
            StoredRun run = record.run();
            // Outcome-resolution replay intentionally precedes terminal, fence, and revision checks
            // so retried operator dispositions remain idempotent even after state advances or ends.
            if (commit instanceof RunCommit.ResolveUnknownOutcome resolve) {
                Optional<CommitResult> replay = checkResolutionReplay(
                        connection, session, run, resolve);
                if (replay.isPresent()) {
                    return replay.get();
                }
            }
            if (run.state().isTerminal()) {
                throw new SessionConflictException(
                        session.sessionId(), "Run is already terminal: " + runKey.runId());
            }
            Instant now = JdbcTransactions.nowMillis(clock);
            boolean allowRestartDisposition = commit instanceof RunCommit.ResolveUnknownOutcome
                    && run.state() == RunState.OUTCOME_UNKNOWN
                    && (run.fence() == null || run.fence().isExpiredAt(now));
            if (!allowRestartDisposition) {
                RunTransitionRules.verifyActiveFence(session, run, commit.fence(), now);
            }
            if (commit.expectedRevision() != run.revision()) {
                throw new SessionConflictException(
                        session.sessionId(), commit.expectedRevision(), run.revision());
            }
            verifyTip(session, commit.expectedTipEntryId());
            long nextRevision = Math.addExact(run.revision(), 1L);
            long generation = record.rawGeneration();

            return switch (commit) {
                case RunCommit.AdvancePhase c -> applyAdvancePhase(
                        connection, session, run, generation, c, nextRevision, now);
                case RunCommit.CommitModelResponse c -> applyCommitModelResponse(
                        connection, session, run, generation, c, nextRevision, now);
                case RunCommit.PrepareToolBatch c -> applyPrepareToolBatch(
                        connection, session, run, generation, c, nextRevision, now);
                case RunCommit.RecordToolIntentRunning c -> applyRecordToolIntentRunning(
                        connection, session, run, generation, c, nextRevision, now);
                case RunCommit.CommitToolIntentResult c -> applyCommitToolIntentResult(
                        connection, session, run, generation, c, nextRevision, now);
                case RunCommit.CommitToolBatch c -> applyCommitToolBatch(
                        connection, session, run, generation, c, nextRevision, now, forUpdate);
                case RunCommit.ResolveUnknownOutcome c -> applyResolveUnknownOutcome(
                        connection, session, run, generation, c, nextRevision, now, forUpdate);
                case RunCommit.CommitCompaction c -> applyCommitCompaction(
                        connection, session, run, generation, c, nextRevision, now);
                case RunCommit.FinishRun c -> applyFinishRun(
                        connection, session, run, generation, c, nextRevision, now, forUpdate);
                default -> throw JaException.internalError(
                        "Unsupported RunCommit variant: " + commit.getClass().getName(), null);
            };
        });
    }

    /** Finds one durable run record by full tenant-scoped run identity. */
    @Override
    public Optional<StoredRun> findRun(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        return JdbcTransactions.read(
                dataSource, "find run", connection -> runDao.findRun(connection, runKey));
    }

    /** Looks up a persisted start- or resolution-operation binding scoped to {@code sessionKey}. */
    @Override
    public Optional<StoredOperation> findOperation(SessionKey sessionKey, String operationKey) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(operationKey, "operationKey");
        String lookupKey = operationKey.startsWith(RunTransitionRules.RESOLUTION_OPERATION_PREFIX)
                ? hashedResolutionOperationKey(
                        operationKey.substring(RunTransitionRules.RESOLUTION_OPERATION_PREFIX.length()))
                : operationKey;
        return JdbcTransactions.read(
                dataSource,
                "find operation",
                connection -> runDao.findOperation(connection, sessionKey, lookupKey)
                        .map(op -> new StoredOperation(
                                operationKey, op.requestFingerprint(), op.runId())));
    }

    /** Lists durable runs belonging to one session in deterministic creation order. */
    @Override
    public List<StoredRun> listRuns(SessionKey sessionKey) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        return JdbcTransactions.read(
                dataSource, "list runs", connection -> runDao.listRuns(connection, sessionKey));
    }

    /** Lists child runs spawned by {@code parentRun} in deterministic creation order. */
    @Override
    public List<StoredRun> findChildren(RunKey parentRun) {
        Objects.requireNonNull(parentRun, "parentRun");
        return JdbcTransactions.read(
                dataSource, "find child runs", connection -> runDao.findChildren(connection, parentRun));
    }

    /** Finds the latest durable checkpoint for {@code runKey}, if present. */
    @Override
    public Optional<RunCheckpoint> findCheckpoint(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        return JdbcTransactions.read(
                dataSource, "find checkpoint", connection -> checkpointDao.find(connection, runKey));
    }

    /** Lists frozen tool intents for one batch in original call order. */
    @Override
    public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        return JdbcTransactions.read(
                dataSource,
                "find tool intents",
                connection -> intentDao.findBatch(connection, runKey, batchId));
    }

    /** Lists all tool intents persisted for {@code runKey}. */
    @Override
    public List<ToolIntent> findAllIntents(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        return JdbcTransactions.read(
                dataSource,
                "find all tool intents",
                connection -> intentDao.findAllForRun(connection, runKey));
    }

    /** Scans recoverable runs ordered deterministically by composite {@link RecoveryCursor}. */
    @Override
    public List<StoredRun> findRecoverable(Instant now, int limit, RecoveryCursor after) {
        Objects.requireNonNull(now, "now");
        return JdbcTransactions.read(
                dataSource,
                "find recoverable runs",
                connection -> runDao.findRecoverable(connection, now, limit, after));
    }

    /**
     * Atomically locks the parent session boundary, checks durable active-child capacity, and
     * publishes the prepared child aggregate inside one transaction.
     */
    @Override
    public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
        Objects.requireNonNull(admission, "admission");
        return JdbcTransactions.execute(dataSource, "admit child run", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            SessionKey parentKey = admission.parentKey();
            SessionKey childKey = admission.childKey();
            SessionSnapshot existingChild = lockParentAndChild(
                    connection, parentKey, childKey, forUpdate);
            if (existingChild != null) {
                Optional<JdbcRunDao.OperationBinding> op =
                        runDao.findOperation(connection, childKey, admission.operationKey());
                if (op.isPresent()
                        && op.get().requestFingerprint().equals(admission.requestFingerprint())) {
                    return Optional.of(replayOperation(
                            connection,
                            existingChild,
                            admission.operationKey(),
                            admission.requestFingerprint(),
                            op.get()));
                }
                throw new SessionConflictException(
                        childKey.sessionId(), 0L, existingChild.version());
            }

            StoredRun parentRun = runDao.lockRun(connection, admission.parentRun(), forUpdate)
                    .map(JdbcRunDao.RunRecord::run)
                    .orElse(null);
            RunTransitionRules.verifyParentForChildAdmission(
                    parentRun, JdbcTransactions.nowMillis(clock));
            int activeChildren = runDao.countActiveChildren(connection, admission.parentRun());
            if (activeChildren >= admission.maxConcurrentChildren()) {
                return Optional.empty();
            }

            SessionSnapshot target = admission.snapshot();
            SessionSnapshot initialHeader = new SessionSnapshot(
                    childKey,
                    0L,
                    null,
                    null,
                    target.title(),
                    target.metadata(),
                    target.createdAt(),
                    target.createdAt(),
                    null);
            List<SessionEntry> validatedEntries = validateEntries(
                    connection,
                    initialHeader,
                    0L,
                    null,
                    admission.initialBatch().entries());
            SessionSnapshot updatedHeader = applyEntriesAndSlot(
                    initialHeader, validatedEntries, admission.initialRun().runId(), target.updatedAt());
            if (!updatedHeader.equals(target)) {
                throw JaException.protocolError(
                        "Prepared child snapshot does not match its entry chain");
            }
            try {
                sessionDao.insert(connection, target);
            } catch (SQLException error) {
                if (JdbcValues.isDuplicateKey(error)) {
                    throw new SessionConflictException(childKey.sessionId(), 0L, 0L);
                }
                throw error;
            }
            entryDao.insertEntries(connection, childKey, validatedEntries);
            attachmentDao.validateAndInsert(
                    connection,
                    childKey,
                    validatedEntries,
                    admission.initialBatch().attachments(),
                    target.updatedAt());
            StoredRun childRun = admission.initialRun();
            runDao.insertRun(connection, childRun);
            runDao.insertOperation(
                    connection,
                    childKey,
                    admission.operationKey(),
                    admission.requestFingerprint(),
                    childRun.runId(),
                    target.updatedAt());
            checkpointDao.upsert(connection, admission.initialCheckpoint(), target.updatedAt());
            JdbcJournalDao.AppendResult journal = journalDao.append(
                    connection, childRun.key(), admission.events(), target.updatedAt());
            return Optional.of(new CommitResult(
                    target,
                    childRun,
                    admission.initialCheckpoint(),
                    journal.highWatermark(),
                    journal.appendedEvents(),
                    false));
        });
    }

    /** Finds the run's currently open ({@code OPEN} or {@code READY}) suspension batch, if any. */
    @Override
    public Optional<SuspensionBatch> findOpen(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        return JdbcTransactions.read(
                dataSource,
                "find open suspension",
                connection -> suspensionDao.findOpen(connection, runKey, false));
    }

    /** Finds one suspension batch by run and batch identity in any lifecycle state. */
    @Override
    public Optional<SuspensionBatch> findBatch(RunKey runKey, String batchId) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        return JdbcTransactions.read(
                dataSource,
                "find suspension batch",
                connection -> suspensionDao.findBatch(connection, runKey, batchId, false));
    }

    /** Atomically records one submission or clock-driven expiry against {@code batchId}. */
    @Override
    public SuspensionSubmitResult submit(
            RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(submission, "submission");
        Objects.requireNonNull(now, "now");
        return JdbcTransactions.execute(dataSource, "submit suspension answer", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            requireSession(connection, runKey.sessionKey(), forUpdate);
            runDao.lockRun(connection, runKey, forUpdate)
                    .orElseThrow(() -> JaException.suspensionConflict(
                            "Unknown suspension run: " + runKey.runId()));
            SuspensionBatch batch = suspensionDao.findBatch(connection, runKey, batchId, forUpdate)
                    .orElseThrow(() -> JaException.suspensionConflict(
                            "Unknown suspension batch: " + batchId));

            for (SuspensionItem existing : batch.items()) {
                if (submission.operationKey().equals(existing.operationKey())) {
                    if (existing.itemId().equals(submission.itemId())
                            && Objects.equals(existing.answer(), submission.answer())
                            && Objects.equals(existing.actor(), submission.actor())) {
                        return new SuspensionSubmitResult(batch, existing, true, false);
                    }
                    throw JaException.suspensionConflict(
                            "Operation key '" + submission.operationKey()
                                    + "' was already used with different submission payload");
                }
            }

            if (batch.state() != SuspensionState.OPEN) {
                throw JaException.suspensionConflict(
                        "Suspension batch '" + batchId
                                + "' is not accepting submissions in state " + batch.state());
            }
            if (submission.expectedRevision() != batch.revision()) {
                throw JaException.suspensionConflict(
                        "Suspension batch revision conflict: expected "
                                + submission.expectedRevision()
                                + " but actual is " + batch.revision());
            }

            int targetIndex = -1;
            for (int index = 0; index < batch.items().size(); index++) {
                if (batch.items().get(index).itemId().equals(submission.itemId())) {
                    targetIndex = index;
                    break;
                }
            }
            if (targetIndex < 0) {
                throw JaException.suspensionConflict(
                        "Unknown suspension item '" + submission.itemId()
                                + "' in batch " + batchId);
            }

            SuspensionItem current = batch.items().get(targetIndex);
            if (current.isResolved()) {
                throw JaException.suspensionConflict(
                        "Suspension item '" + current.itemId() + "' is already resolved as "
                                + current.state());
            }
            SuspensionAnswer answer = submission.answer();
            if (answer.kind() != current.kind()) {
                throw JaException.invalidArgument(
                        "Answer kind " + answer.kind() + " does not match item request kind "
                                + current.kind());
            }

            Instant effectiveExpiry = current.effectiveExpiresAt();
            boolean expired = effectiveExpiry != null && !effectiveExpiry.isAfter(now);
            boolean isExpiryActor = SYSTEM_EXPIRY_ACTOR.equals(submission.actor());
            if (expired && !isExpiryActor) {
                throw JaException.suspensionExpired(
                        "Suspension item '" + current.itemId() + "' expired at "
                                + effectiveExpiry);
            }
            if (!expired && isExpiryActor) {
                throw JaException.suspensionConflict(
                        "Cannot expire suspension item '" + current.itemId() + "' before "
                                + effectiveExpiry);
            }

            ItemState nextItemState;
            if (expired) {
                nextItemState = ItemState.EXPIRED;
            } else if (answer instanceof ApprovalAnswer approval) {
                nextItemState = approval.approved() ? ItemState.ANSWERED : ItemState.DENIED;
            } else if (answer instanceof InputSubmission || answer instanceof ChildWaitResult) {
                nextItemState = ItemState.ANSWERED;
            } else {
                throw JaException.internalError(
                        "Unsupported suspension answer type: " + answer.getClass().getName(), null);
            }

            current.state().transitionTo(nextItemState);
            Instant decidedAt = now.truncatedTo(ChronoUnit.MILLIS);
            SuspensionItem updatedItem = new SuspensionItem(
                    current.itemId(),
                    current.ordinal(),
                    current.intentId(),
                    current.request(),
                    current.expiresAt(),
                    nextItemState,
                    answer,
                    submission.actor(),
                    submission.operationKey(),
                    decidedAt);

            List<SuspensionItem> updatedItems = new ArrayList<>(batch.items());
            updatedItems.set(targetIndex, updatedItem);
            boolean allResolved = updatedItems.stream().allMatch(SuspensionItem::isResolved);
            SuspensionState nextBatchState = allResolved ? SuspensionState.READY : SuspensionState.OPEN;
            Instant readyAt = allResolved ? decidedAt : batch.readyAt();
            SuspensionBatch updatedBatch = new SuspensionBatch(
                    batch.batchId(),
                    batch.run(),
                    Math.addExact(batch.revision(), 1L),
                    nextBatchState,
                    updatedItems,
                    batch.createdAt(),
                    readyAt);

            suspensionDao.updateItem(connection, runKey, batchId, updatedItem, decidedAt);
            suspensionDao.updateBatch(connection, updatedBatch, decidedAt);
            return new SuspensionSubmitResult(updatedBatch, updatedItem, false, allResolved);
        });
    }

    /** Atomically cancels an open ({@code OPEN} or {@code READY}) suspension batch for {@code runKey}. */
    @Override
    public Optional<SuspensionBatch> cancelOpen(
            RunKey runKey, String actor, String reason, Instant now) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(now, "now");
        Instant timestamp = now.truncatedTo(ChronoUnit.MILLIS);
        return JdbcTransactions.execute(dataSource, "cancel open suspension", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            if (sessionDao.lock(connection, runKey.sessionKey(), forUpdate).isEmpty()) {
                return Optional.empty();
            }
            if (runDao.lockRun(connection, runKey, forUpdate).isEmpty()) {
                return Optional.empty();
            }
            Optional<SuspensionBatch> open = suspensionDao.findOpen(connection, runKey, forUpdate);
            if (open.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(cancelSuspensionBatch(connection, open.get(), actor, timestamp));
        });
    }

    /** Scans expired pending suspension items ordered deterministically by composite {@link DueSuspensionCursor}. */
    @Override
    public List<DueSuspension> findDue(Instant now, int limit, DueSuspensionCursor after) {
        Objects.requireNonNull(now, "now");
        return JdbcTransactions.read(
                dataSource,
                "find due suspensions",
                connection -> suspensionDao.findDue(connection, now, limit, after));
    }

    /** Reads up to {@code limit} milestone journal events strictly after {@code afterCursor}. */
    @Override
    public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
        Objects.requireNonNull(runKey, "runKey");
        return JdbcTransactions.read(
                dataSource,
                "read journal events",
                connection -> journalDao.readAfter(connection, runKey, afterCursor, limit));
    }

    /** Returns the highest committed journal cursor for {@code runKey}, or {@code 0L} when absent. */
    @Override
    public long highWatermark(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        return JdbcTransactions.read(
                dataSource,
                "read journal watermark",
                connection -> journalDao.highWatermark(connection, runKey));
    }

    /** Returns the latest persisted {@link StoredRun} snapshot for reconnect reconciliation. */
    @Override
    public Optional<StoredRun> snapshot(RunKey runKey) {
        return findRun(runKey);
    }

    /** Lists all sessions within one tenant/user partition using bounded pagination. */
    @Override
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        return JdbcTransactions.read(
                dataSource,
                "list sessions",
                connection -> maintenanceDao.listSessions(connection, tenantId, userId, limit, offset));
    }

    /** Lists all sessions across every partition using bounded pagination. */
    @Override
    public List<SessionSnapshot> listAllSessions(int limit, int offset) {
        return JdbcTransactions.read(
                dataSource,
                "list all sessions",
                connection -> maintenanceDao.listAllSessions(connection, limit, offset));
    }

    /** Marks an idle session as archived at {@code now}; rejects busy or unknown-outcome sessions. */
    @Override
    public SessionSnapshot archive(SessionKey key, Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(now, "now");
        return JdbcTransactions.execute(dataSource, "archive session", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            SessionSnapshot session = requireSession(connection, key, forUpdate);
            ensureIdleForMaintenance(connection, session);
            if (session.archivedAt() != null) {
                return session;
            }
            Instant timestamp = now.truncatedTo(ChronoUnit.MILLIS);
            SessionSnapshot archived = new SessionSnapshot(
                    session.key(),
                    Math.addExact(session.version(), 1L),
                    session.tipEntryId(),
                    null,
                    session.title(),
                    session.metadata(),
                    session.createdAt(),
                    timestamp,
                    timestamp);
            sessionDao.updateHeader(connection, archived);
            return archived;
        });
    }

    /** Permanently deletes an idle or archived session and all dependent records. */
    @Override
    public void purge(SessionKey key) {
        delete(key);
    }

    /**
     * Safely purges up to {@code batchSize} archived sessions whose {@code archived_at_ms} is
     * strictly before {@code cutoff}.
     *
     * <p>Candidates are sorted in canonical {@link #SESSION_KEY_ORDER} before locking to avoid
     * deadlocks with {@link #admitChildRun(ChildRunAdmission)}. Any session with an active slot,
     * non-terminal run, open/ready suspension, {@code OUTCOME_UNKNOWN} tool intent, or non-terminal
     * / unarchived child run outside this purge is retained untouched along with its operation
     * bindings and journal history.
     */
    @Override
    public RetentionBatchResult purgeArchivedSessionsBefore(Instant cutoff, int batchSize) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (batchSize < 0) {
            throw JaException.invalidArgument("batchSize cannot be negative");
        }
        if (batchSize == 0) {
            return RetentionBatchResult.EMPTY;
        }
        return JdbcTransactions.execute(dataSource, "purge archived sessions", connection -> {
            boolean forUpdate = JdbcTransactions.supportsForUpdate(connection);
            int inspected = 0;
            int purged = 0;
            int skipped = 0;
            JdbcMaintenanceDao.ArchivedSessionCursor cursor = null;
            while (purged < batchSize) {
                int remaining = batchSize - purged;
                int pageSize = Math.min(remaining, MAX_RETENTION_PAGE_SIZE);
                List<JdbcMaintenanceDao.ArchivedSessionCursor> page =
                        maintenanceDao.findArchivedSessionsPage(connection, cutoff, cursor, pageSize);
                if (page.isEmpty()) {
                    break;
                }
                JdbcMaintenanceDao.ArchivedSessionCursor pageEnd = page.getLast();
                if (cursor != null && cursor.equals(pageEnd)) {
                    break;
                }
                List<SessionKey> candidates = new ArrayList<>(page.size());
                for (JdbcMaintenanceDao.ArchivedSessionCursor entry : page) {
                    candidates.add(entry.sessionKey());
                }
                candidates.sort(SESSION_KEY_ORDER);
                for (SessionKey candidate : candidates) {
                    inspected++;
                    Optional<SessionSnapshot> locked = sessionDao.lock(connection, candidate, forUpdate);
                    if (locked.isEmpty()) {
                        skipped++;
                        continue;
                    }
                    SessionSnapshot session = locked.get();
                    if (session.archivedAt() == null
                            || !session.archivedAt().isBefore(cutoff)
                            || session.activeRunId() != null
                            || runDao.hasNonTerminalRun(connection, candidate)
                            || suspensionDao.hasNonTerminalSuspension(connection, candidate)
                            || intentDao.hasOutcomeUnknownForSession(connection, candidate)
                            || runDao.hasBlockedChildOutsideSession(connection, candidate, cutoff)) {
                        skipped++;
                        continue;
                    }
                    sessionDao.delete(connection, candidate);
                    purged++;
                }
                if (page.size() < pageSize) {
                    break;
                }
                cursor = pageEnd;
            }
            return new RetentionBatchResult(inspected, purged, skipped);
        });
    }

    /** Advances the checkpoint without allowing durable tool-call charges to decrease. */
    private CommitResult applyAdvancePhase(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.AdvancePhase c,
            long nextRevision,
            Instant now) throws SQLException {
        run.state().transitionTo(c.targetState());
        run.phase().transitionTo(c.targetPhase());
        verifyCheckpointRun(c.checkpoint(), run.key());
        RunAccounting accounting = c.checkpoint().accounting().withToolCallsAtLeast(run.accounting().toolCalls());
        RunCheckpoint checkpoint = checkpointWithAccounting(c.checkpoint(), accounting);
        ExecutionFence nextFence = c.targetState().isBlocked() ? null : run.fence();
        StoredRun updatedRun = copyRun(
                run,
                c.targetState(),
                c.targetPhase(),
                nextRevision,
                nextFence,
                run.firstEntryId(),
                run.finalEntryId(),
                accounting,
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        checkpointDao.upsert(connection, checkpoint, now);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                session, updatedRun, checkpoint, journal.highWatermark(), journal.appendedEvents(), false);
    }

    private CommitResult applyCommitModelResponse(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.CommitModelResponse c,
            long nextRevision,
            Instant now) throws SQLException {
        run.state().transitionTo(c.targetState());
        run.phase().transitionTo(c.nextPhase());
        RunState nextState = c.targetState() != null ? c.targetState() : run.state();
        if (nextState != run.state()) {
            run.state().transitionTo(nextState);
        }
        verifyCheckpointRun(c.checkpoint(), run.key());
        List<SessionEntry> entries = validateEntries(
                connection, session, session.version(), session.tipEntryId(), c.entries().entries());
        entryDao.insertEntries(connection, session.key(), entries);
        attachmentDao.validateAndInsert(
                connection, session.key(), entries, c.entries().attachments(), now);
        SessionSnapshot updatedSession = applyEntriesAndSlot(
                session, entries, session.activeRunId(), now);
        if (!updatedSession.equals(session)) {
            sessionDao.updateHeader(connection, updatedSession);
        }
        String firstEntryId = run.firstEntryId() != null
                ? run.firstEntryId()
                : (entries.isEmpty() ? null : entries.getFirst().id());
        ExecutionFence nextFence = c.targetState().isBlocked() ? null : run.fence();
        StoredRun updatedRun = copyRun(
                run,
                c.targetState(),
                c.nextPhase(),
                nextRevision,
                nextFence,
                firstEntryId,
                run.finalEntryId(),
                c.accounting(),
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        checkpointDao.upsert(connection, c.checkpoint(), now);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                updatedSession, updatedRun, c.checkpoint(), journal.highWatermark(), journal.appendedEvents(), false);
    }

    private CommitResult applyPrepareToolBatch(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.PrepareToolBatch c,
            long nextRevision,
            Instant now) throws SQLException {
        verifyCheckpointRun(c.checkpoint(), run.key());
        boolean openingSuspension = c.suspension() != null;
        if (openingSuspension) {
            run.state().transitionTo(RunState.SUSPENDED);
            if (!c.suspension().run().equals(run.key())) {
                throw JaException.invalidArgument("Suspension batch runKey must match commit runKey");
            }
            if (suspensionDao.findOpen(connection, run.key(), false).isPresent()) {
                throw JaException.suspensionConflict(
                        "Run '" + run.runId() + "' already has an open suspension batch");
            }
        } else if (c.targetState() != run.state()) {
            run.state().transitionTo(c.targetState());
        }
        List<SessionEntry> entries = validateEntries(
                connection, session, session.version(), session.tipEntryId(), c.entries().entries());
        List<ToolIntent> sortedIntents = validateIntentsForRun(run.key(), c.intents());
        RunTransitionRules.verifyPrepareToolBatch(run, c, sortedIntents);
        if (!sortedIntents.isEmpty()) {
            String batchId = sortedIntents.getFirst().batchId();
            if (!intentDao.findBatch(connection, run.key(), batchId).isEmpty()) {
                throw JaException.invalidArgument(
                        "ToolIntent batch '" + batchId + "' is already prepared for run '"
                                + run.runId() + "'");
            }
        }
        for (ToolIntent intent : sortedIntents) {
            if (intentDao.isExecutionKeyOwnedByOther(connection, intent)) {
                throw JaException.invalidArgument(
                        "Duplicate tool intent executionKey: " + intent.executionKey());
            }
        }
        entryDao.insertEntries(connection, session.key(), entries);
        attachmentDao.validateAndInsert(
                connection, session.key(), entries, c.entries().attachments(), now);
        SessionSnapshot updatedSession = applyEntriesAndSlot(
                session, entries, session.activeRunId(), now);
        if (!updatedSession.equals(session)) {
            sessionDao.updateHeader(connection, updatedSession);
        }
        for (ToolIntent intent : sortedIntents) {
            intentDao.upsert(connection, intent, now);
        }
        if (openingSuspension) {
            suspensionDao.insertBatch(connection, c.suspension(), now);
        }
        String firstEntryId = run.firstEntryId() != null
                ? run.firstEntryId()
                : (entries.isEmpty() ? null : entries.getFirst().id());
        ExecutionFence retainedFence = openingSuspension ? null : run.fence();
        StoredRun updatedRun = copyRun(
                run,
                c.targetState(),
                c.nextPhase(),
                nextRevision,
                retainedFence,
                firstEntryId,
                run.finalEntryId(),
                c.checkpoint().accounting(),
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        checkpointDao.upsert(connection, c.checkpoint(), now);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                updatedSession, updatedRun, c.checkpoint(), journal.highWatermark(), journal.appendedEvents(), false);
    }

    /**
     * Records each newly started execution attempt in durable accounting before its side effect.
     *
     * <p>The existing monotonic intent attempt number is the idempotency marker, so retrying the
     * same transition does not charge the tool twice.
     */
    private CommitResult applyRecordToolIntentRunning(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.RecordToolIntentRunning c,
            long nextRevision,
            Instant now) throws SQLException {
        ToolIntent current = intentDao.findOne(connection, run.key(), c.batchId(), c.callIndex())
                .orElseThrow(() -> JaException.invalidArgument(
                        "Unknown tool intent callIndex " + c.callIndex()
                                + " in batch " + c.batchId()));
        RunTransitionRules.verifyToolStartAllowed(run, current);
        if (c.attempt() < current.attempt()) {
            throw JaException.invalidArgument(
                    "Tool intent attempt cannot move backward: " + current.attempt() + " -> " + c.attempt());
        }
        current.state().transitionTo(ToolIntentState.RUNNING);
        boolean newlyChargedAttempt = c.chargeToolBudget() && c.attempt() > current.attempt();
        RunAccounting accounting = newlyChargedAttempt
                ? run.accounting().withToolCallsAtLeast(Math.addExact(run.accounting().toolCalls(), 1))
                : run.accounting();
        ToolIntent updatedIntent = new ToolIntent(
                current.run(),
                current.batchId(),
                current.callIndex(),
                current.toolCallId(),
                current.toolName(),
                current.arguments(),
                current.toolFingerprint(),
                current.replayPolicy(),
                current.executionKey(),
                ToolIntentState.RUNNING,
                c.attempt(),
                c.fence().generation(),
                current.result(),
                current.resolutionActor(),
                current.resolutionReason(),
                now,
                current.origin(),
                current.projectedResult());
        intentDao.upsert(connection, updatedIntent, now);
        StoredRun updatedRun = copyRun(
                run,
                run.state(),
                run.phase(),
                nextRevision,
                run.fence(),
                run.firstEntryId(),
                run.finalEntryId(),
                accounting,
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        RunCheckpoint checkpoint = advanceCheckpointRevision(
                connection, run.key(), nextRevision, now, accounting);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                session, updatedRun, checkpoint, journal.highWatermark(), journal.appendedEvents(), false);
    }

    private CommitResult applyCommitToolIntentResult(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.CommitToolIntentResult c,
            long nextRevision,
            Instant now) throws SQLException {
        ToolIntent current = intentDao.findOne(connection, run.key(), c.batchId(), c.callIndex())
                .orElseThrow(() -> JaException.invalidArgument(
                        "Unknown tool intent callIndex " + c.callIndex()
                                + " in batch " + c.batchId()));
        RunTransitionRules.verifyToolResultCommitAllowed(run, current, c.state());
        ToolIntent updatedIntent = new ToolIntent(
                current.run(),
                current.batchId(),
                current.callIndex(),
                current.toolCallId(),
                current.toolName(),
                current.arguments(),
                current.toolFingerprint(),
                current.replayPolicy(),
                current.executionKey(),
                c.state(),
                current.attempt(),
                c.fence().generation(),
                c.result(),
                current.resolutionActor(),
                current.resolutionReason(),
                now,
                current.origin(),
                c.projectedResult());
        intentDao.upsert(connection, updatedIntent, now);
        StoredRun updatedRun = copyRun(
                run,
                run.state(),
                run.phase(),
                nextRevision,
                run.fence(),
                run.firstEntryId(),
                run.finalEntryId(),
                run.accounting(),
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        RunCheckpoint checkpoint = advanceCheckpointRevision(
                connection, run.key(), nextRevision, now);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                session, updatedRun, checkpoint, journal.highWatermark(), journal.appendedEvents(), false);
    }

    /** Commits ordered tool results while preserving every durable tool-call charge. */
    private CommitResult applyCommitToolBatch(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.CommitToolBatch c,
            long nextRevision,
            Instant now,
            boolean forUpdate) throws SQLException {
        run.phase().transitionTo(c.nextPhase());
        RunState nextState = c.targetState() != null ? c.targetState() : run.state();
        if (nextState != run.state()) {
            run.state().transitionTo(nextState);
        }
        verifyCheckpointRun(c.checkpoint(), run.key());
        List<ToolIntent> sortedIntents = validateIntentsForRun(run.key(), c.intents());
        String batchId = sortedIntents.isEmpty()
                ? (c.consumedSuspensionBatchId() != null
                        ? c.consumedSuspensionBatchId()
                        : (c.checkpoint().batchId() != null ? c.checkpoint().batchId() : "empty"))
                : sortedIntents.getFirst().batchId();
        for (ToolIntent intent : sortedIntents) {
            if (!batchId.equals(intent.batchId())) {
                throw JaException.invalidArgument(
                        "CommitToolBatch intents must share a single batchId: " + batchId);
            }
        }
        BatchClosureValidator.validateCompletion(
                batchId, sortedIntents, c.toolResultsBatch().entries());
        List<SessionEntry> entries = validateEntries(
                connection,
                session,
                session.version(),
                session.tipEntryId(),
                c.toolResultsBatch().entries());

        SuspensionBatch consumedBatch = null;
        if (c.consumedSuspensionBatchId() != null) {
            SuspensionBatch suspension = suspensionDao.findBatch(
                    connection, run.key(), c.consumedSuspensionBatchId(), forUpdate)
                    .orElseThrow(() -> JaException.suspensionConflict(
                            "Suspension batch '" + c.consumedSuspensionBatchId()
                                    + "' must be READY before consumption"));
            if (suspension.state() != SuspensionState.READY) {
                throw JaException.suspensionConflict(
                        "Suspension batch '" + c.consumedSuspensionBatchId()
                                + "' must be READY before consumption");
            }
            suspension.state().transitionTo(SuspensionState.CONSUMED);
            consumedBatch = new SuspensionBatch(
                    suspension.batchId(),
                    suspension.run(),
                    Math.addExact(suspension.revision(), 1L),
                    SuspensionState.CONSUMED,
                    suspension.items(),
                    suspension.createdAt(),
                    suspension.readyAt());
        }

        List<ToolIntent> mergedIntents = sortedIntents;
        if (!sortedIntents.isEmpty()) {
            List<ToolIntent> existingBatch = intentDao.findBatch(connection, run.key(), batchId);
            Map<Integer, ToolIntent> existingByIndex = new HashMap<>(existingBatch.size());
            for (ToolIntent existing : existingBatch) {
                existingByIndex.put(existing.callIndex(), existing);
            }
            List<ToolIntent> preserved = new ArrayList<>(sortedIntents.size());
            for (ToolIntent incoming : sortedIntents) {
                ToolIntent existing = existingByIndex.get(incoming.callIndex());
                ToolIntent preservedAudit = RunTransitionRules.preserveAuthoritativeAudit(
                        existing, incoming);
                // Guard against preserveAuthoritativeAudit dropping non-local ToolOrigin when
                // rebuilding an intent snapshot with merged audit metadata.
                ToolOrigin authoritativeOrigin = existing != null
                        ? existing.origin()
                        : incoming.origin();
                if (!Objects.equals(preservedAudit.origin(), authoritativeOrigin)) {
                    preservedAudit = new ToolIntent(
                            preservedAudit.run(),
                            preservedAudit.batchId(),
                            preservedAudit.callIndex(),
                            preservedAudit.toolCallId(),
                            preservedAudit.toolName(),
                            preservedAudit.arguments(),
                            preservedAudit.toolFingerprint(),
                            preservedAudit.replayPolicy(),
                            preservedAudit.executionKey(),
                            preservedAudit.state(),
                            preservedAudit.attempt(),
                            preservedAudit.generation(),
                            preservedAudit.result(),
                            preservedAudit.resolutionActor(),
                            preservedAudit.resolutionReason(),
                            preservedAudit.updatedAt(),
                            authoritativeOrigin,
                            preservedAudit.projectedResult());
                }
                preserved.add(preservedAudit);
            }
            mergedIntents = List.copyOf(preserved);
        }

        entryDao.insertEntries(connection, session.key(), entries);
        attachmentDao.validateAndInsert(
                connection, session.key(), entries, c.toolResultsBatch().attachments(), now);
        SessionSnapshot updatedSession = applyEntriesAndSlot(
                session, entries, session.activeRunId(), now);
        if (!updatedSession.equals(session)) {
            sessionDao.updateHeader(connection, updatedSession);
        }
        for (ToolIntent intent : mergedIntents) {
            intentDao.upsert(connection, intent, now);
        }
        if (consumedBatch != null) {
            suspensionDao.updateBatch(connection, consumedBatch, now);
        }
        RunAccounting accounting = c.accounting().withToolCallsAtLeast(run.accounting().toolCalls());
        RunCheckpoint nextCheckpoint = checkpointWithAccounting(c.checkpoint(), accounting);
        ExecutionFence nextFence = nextState.isBlocked() ? null : run.fence();
        String nextErrorCode = c.errorCode() != null ? c.errorCode() : run.errorCode();
        String nextErrorMessage = c.errorMessage() != null ? c.errorMessage() : run.errorMessage();
        StoredRun updatedRun = copyRun(
                run,
                nextState,
                c.nextPhase(),
                nextRevision,
                nextFence,
                run.firstEntryId(),
                run.finalEntryId(),
                accounting,
                nextErrorCode,
                nextErrorMessage,
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        checkpointDao.upsert(connection, nextCheckpoint, now);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                updatedSession, updatedRun, nextCheckpoint, journal.highWatermark(), journal.appendedEvents(), false);
    }

    /** Applies operator resolution without overwriting accounting charged before the outcome. */
    private CommitResult applyResolveUnknownOutcome(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.ResolveUnknownOutcome c,
            long nextRevision,
            Instant now,
            boolean forUpdate) throws SQLException {
        OutcomeResolutionRequest resolution = c.resolution();
        if (!resolution.run().equals(run.key())) {
            throw JaException.invalidArgument(
                    "OutcomeResolutionRequest runKey must match commit runKey");
        }
        if (!c.updatedIntent().run().equals(run.key())) {
            throw JaException.invalidArgument("updatedIntent runKey must match commit runKey");
        }
        verifyCheckpointRun(c.checkpoint(), run.key());
        run.state().transitionTo(c.targetState());
        run.phase().transitionTo(c.nextPhase());

        String namespacedKey = resolutionOperationKey(resolution);
        String fingerprint = resolutionFingerprint(resolution);

        ToolIntent current = intentDao.findOne(
                connection, run.key(), resolution.batchId(), resolution.callIndex())
                .orElseThrow(() -> JaException.invalidArgument(
                        "Unknown tool intent callIndex " + resolution.callIndex()
                                + " in batch " + resolution.batchId()));
        RunTransitionRules.verifyResolveUnknownOutcome(run, current, c);
        current.state().transitionTo(c.updatedIntent().state());
        List<ToolIntent> batchIntents = intentDao.findBatch(connection, run.key(), resolution.batchId());
        List<ToolIntent> postResolutionIntents = new ArrayList<>(batchIntents.size());
        for (ToolIntent item : batchIntents) {
            postResolutionIntents.add(
                    item.callIndex() == resolution.callIndex() ? c.updatedIntent() : item);
        }
        RunTransitionRules.verifyNoRemainingOutcomeUnknownForResume(
                run, postResolutionIntents, c.targetState());
        if (intentDao.isExecutionKeyOwnedByOther(connection, c.updatedIntent())) {
            throw JaException.invalidArgument(
                    "Duplicate tool intent executionKey: " + c.updatedIntent().executionKey());
        }

        intentDao.upsert(connection, c.updatedIntent(), now);
        runDao.insertOperation(
                connection, session.key(), namespacedKey, fingerprint, run.runId(), now);

        boolean terminal = c.targetState().isTerminal();
        if (terminal) {
            for (SuspensionBatch batch : suspensionDao.findOpenOrReadyForRun(
                    connection, run.key(), forUpdate)) {
                cancelSuspensionBatch(connection, batch, resolution.actor(), now);
            }
        }
        // Always release the fence on manual resolution so the next worker must claim a fresh
        // monotonically fenced lease instead of inheriting an operator placeholder or stale lease.
        ExecutionFence nextFence = null;
        String errorCode = terminal ? JaErrorCode.RUN_OUTCOME_UNKNOWN.code() : run.errorCode();
        String errorMessage = terminal ? resolution.reason() : run.errorMessage();
        Instant completedAt = terminal ? now : run.completedAt();
        RunAccounting accounting = c.checkpoint().accounting().withToolCallsAtLeast(run.accounting().toolCalls());
        RunCheckpoint resolvedCheckpoint = checkpointWithAccounting(c.checkpoint(), accounting);
        StoredRun updatedRun = copyRun(
                run,
                c.targetState(),
                c.nextPhase(),
                nextRevision,
                nextFence,
                run.firstEntryId(),
                run.finalEntryId(),
                accounting,
                errorCode,
                errorMessage,
                run.terminalResultJson(),
                now,
                completedAt);
        runDao.updateRun(connection, updatedRun, generation);

        SessionSnapshot updatedSession = session;
        RunCheckpoint nextCheckpoint = resolvedCheckpoint;
        if (terminal) {
            checkpointDao.delete(connection, run.key());
            nextCheckpoint = null;
            if (run.runId().equals(session.activeRunId())) {
                updatedSession = new SessionSnapshot(
                        session.key(),
                        Math.addExact(session.version(), 1L),
                        session.tipEntryId(),
                        null,
                        session.title(),
                        session.metadata(),
                        session.createdAt(),
                        now,
                        session.archivedAt());
                sessionDao.updateHeader(connection, updatedSession);
            }
        } else {
            checkpointDao.upsert(connection, resolvedCheckpoint, now);
        }
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                updatedSession, updatedRun, nextCheckpoint, journal.highWatermark(), journal.appendedEvents(), false);
    }

    private CommitResult applyCommitCompaction(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.CommitCompaction c,
            long nextRevision,
            Instant now) throws SQLException {
        verifyCheckpointRun(c.checkpoint(), run.key());
        List<SessionEntry> entries = validateEntries(
                connection,
                session,
                session.version(),
                session.tipEntryId(),
                c.compactionEntry().entries());
        entryDao.insertEntries(connection, session.key(), entries);
        attachmentDao.validateAndInsert(
                connection, session.key(), entries, c.compactionEntry().attachments(), now);
        SessionSnapshot updatedSession = applyEntriesAndSlot(
                session, entries, session.activeRunId(), now);
        if (!updatedSession.equals(session)) {
            sessionDao.updateHeader(connection, updatedSession);
        }
        StoredRun updatedRun = copyRun(
                run,
                run.state(),
                run.phase(),
                nextRevision,
                run.fence(),
                run.firstEntryId(),
                run.finalEntryId(),
                c.accounting(),
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runDao.updateRun(connection, updatedRun, generation);
        checkpointDao.upsert(connection, c.checkpoint(), now);
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                updatedSession, updatedRun, c.checkpoint(), journal.highWatermark(), journal.appendedEvents(), false);
    }

    /** Finishes a run while preserving tool calls charged by prior durable intent transitions. */
    private CommitResult applyFinishRun(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            long generation,
            RunCommit.FinishRun c,
            long nextRevision,
            Instant now,
            boolean forUpdate) throws SQLException {
        StoredRun requested = c.terminalRun();
        if (!requested.state().isTerminal()) {
            throw JaException.invalidArgument("FinishRun requires a terminal target run state");
        }
        run.state().transitionTo(requested.state());
        RunCheckpoint activeCheckpoint = checkpointDao.find(connection, run.key()).orElse(null);
        if (activeCheckpoint != null && activeCheckpoint.batchId() != null) {
            RunTransitionRules.verifyNoUnresolvedInFlightIntents(
                    run,
                    activeCheckpoint,
                    intentDao.findBatch(connection, run.key(), activeCheckpoint.batchId()));
        }
        List<SessionEntry> entries = validateEntries(
                connection,
                session,
                session.version(),
                session.tipEntryId(),
                c.finalBatch().entries());
        entryDao.insertEntries(connection, session.key(), entries);
        attachmentDao.validateAndInsert(
                connection, session.key(), entries, c.finalBatch().attachments(), now);

        for (SuspensionBatch batch : suspensionDao.findOpenOrReadyForRun(
                connection, run.key(), forUpdate)) {
            cancelSuspensionBatch(connection, batch, null, now);
        }

        String nextActiveRunId = run.runId().equals(session.activeRunId())
                ? null
                : session.activeRunId();
        SessionSnapshot updatedSession = applyEntriesAndSlot(
                session, entries, nextActiveRunId, now);
        if (!updatedSession.equals(session)) {
            sessionDao.updateHeader(connection, updatedSession);
        }
        String firstEntryId = run.firstEntryId() != null
                ? run.firstEntryId()
                : (requested.firstEntryId() != null
                        ? requested.firstEntryId()
                        : (entries.isEmpty() ? null : entries.getFirst().id()));
        String finalEntryId = requested.finalEntryId() != null
                ? requested.finalEntryId()
                : (entries.isEmpty() ? run.finalEntryId() : entries.getLast().id());
        String errorCode = c.errorCode() != null ? c.errorCode() : requested.errorCode();
        String errorMessage = c.errorMessage() != null ? c.errorMessage() : requested.errorMessage();
        JsonObject terminalResultJson = c.terminalResultJson() != null
                ? c.terminalResultJson()
                : requested.terminalResultJson();
        Instant completedAt = requested.completedAt() != null ? requested.completedAt() : now;
        RunAccounting accounting = requested.accounting().withToolCallsAtLeast(run.accounting().toolCalls());

        StoredRun terminalRun = new StoredRun(
                run.key(),
                requested.state(),
                ExecutionPhase.FINALIZE_RUN,
                nextRevision,
                null,
                firstEntryId,
                finalEntryId,
                requested.profile(),
                accounting,
                requested.outputContractId(),
                requested.outputContractFingerprint(),
                requested.parentSessionId(),
                requested.parentRunId(),
                requested.subrunDepth(),
                errorCode,
                errorMessage,
                terminalResultJson,
                run.createdAt(),
                now,
                completedAt,
                RunTransitionRules.preserveCancellation(
                        run.cancellation(), requested.cancellation()));
        runDao.updateRun(connection, terminalRun, generation);
        checkpointDao.delete(connection, run.key());
        JdbcJournalDao.AppendResult journal = journalDao.append(
                connection, run.key(), c.events(), now);
        return new CommitResult(
                updatedSession, terminalRun, null, journal.highWatermark(), journal.appendedEvents(), false);
    }

    private SessionSnapshot lockParentAndChild(
            Connection connection,
            SessionKey parentKey,
            SessionKey childKey,
            boolean forUpdate) throws SQLException {
        int order = SESSION_KEY_ORDER.compare(parentKey, childKey);
        if (order <= 0) {
            requireSession(connection, parentKey, forUpdate);
            return order == 0
                    ? null
                    : sessionDao.lock(connection, childKey, forUpdate).orElse(null);
        }
        SessionSnapshot child = sessionDao.lock(connection, childKey, forUpdate).orElse(null);
        requireSession(connection, parentKey, forUpdate);
        return child;
    }

    private Optional<CommitResult> checkResolutionReplay(
            Connection connection,
            SessionSnapshot session,
            StoredRun run,
            RunCommit.ResolveUnknownOutcome c) throws SQLException {
        OutcomeResolutionRequest resolution = c.resolution();
        if (!resolution.run().equals(run.key())) {
            throw JaException.invalidArgument(
                    "OutcomeResolutionRequest runKey must match commit runKey");
        }
        String namespacedKey = resolutionOperationKey(resolution);
        String fingerprint = resolutionFingerprint(resolution);
        Optional<JdbcRunDao.OperationBinding> existing =
                runDao.findOperation(connection, session.key(), namespacedKey);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        if (!existing.get().runId().equals(run.runId())
                || !existing.get().requestFingerprint().equals(fingerprint)) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Resolution operationKey '" + resolution.operationKey()
                            + "' was already used with a different disposition");
        }
        RunCheckpoint currentCheckpoint = checkpointDao.find(connection, run.key()).orElse(null);
        long watermark = journalDao.highWatermark(connection, run.key());
        return Optional.of(
                new CommitResult(session, run, currentCheckpoint, watermark, List.of(), true));
    }

    /** Advances the stored checkpoint revision while preserving its existing accounting snapshot. */
    private RunCheckpoint advanceCheckpointRevision(
            Connection connection, RunKey runKey, long nextRevision, Instant now)
            throws SQLException {
        return advanceCheckpointRevision(connection, runKey, nextRevision, now, null);
    }

    /**
     * Advances the stored checkpoint revision and atomically aligns its tool-call accounting.
     *
     * <p>This keeps recovery's budget baseline equal to the run row committed in the same JDBC
     * transaction.
     */
    private RunCheckpoint advanceCheckpointRevision(
            Connection connection,
            RunKey runKey,
            long nextRevision,
            Instant now,
            RunAccounting accounting) throws SQLException {
        Optional<RunCheckpoint> current = checkpointDao.find(connection, runKey);
        if (current.isEmpty()) {
            return null;
        }
        RunCheckpoint existing = current.get();
        RunCheckpoint advanced = new RunCheckpoint(
                existing.key(),
                nextRevision,
                existing.phase(),
                existing.turnIndex(),
                existing.expectedTipEntryId(),
                existing.assistantEntryId(),
                existing.batchId(),
                existing.profile(),
                existing.turn(),
                accounting == null ? existing.accounting() : accounting,
                existing.output(),
                existing.queues());
        checkpointDao.upsert(connection, advanced, now);
        return advanced;
    }

    /**
     * Returns the supplied checkpoint with accounting aligned to its enclosing run commit.
     *
     * <p>Only the checkpoint snapshot is rebuilt; queue and execution-phase data stay exactly as
     * selected by the caller.
     */
    private static RunCheckpoint checkpointWithAccounting(
            RunCheckpoint checkpoint, RunAccounting accounting) {
        return new RunCheckpoint(
                checkpoint.key(),
                checkpoint.revision(),
                checkpoint.phase(),
                checkpoint.turnIndex(),
                checkpoint.expectedTipEntryId(),
                checkpoint.assistantEntryId(),
                checkpoint.batchId(),
                checkpoint.profile(),
                checkpoint.turn(),
                accounting,
                checkpoint.output(),
                checkpoint.queues());
    }

    private static String resolutionOperationKey(OutcomeResolutionRequest resolution) {
        return hashedResolutionOperationKey(resolution.operationKey());
    }

    private static String hashedResolutionOperationKey(String rawOperationKey) {
        return RunTransitionRules.RESOLUTION_OPERATION_PREFIX
                + JdbcValues.sha256Hex(rawOperationKey);
    }

    private static String resolutionFingerprint(OutcomeResolutionRequest resolution) {
        return RunTransitionRules.resolutionFingerprint(resolution);
    }

    /** Cancels one non-terminal suspension batch and all of its {@code PENDING} items in place. */
    private SuspensionBatch cancelSuspensionBatch(
            Connection connection, SuspensionBatch batch, String actor, Instant now)
            throws SQLException {
        List<SuspensionItem> cancelledItems = new ArrayList<>(batch.items().size());
        for (SuspensionItem item : batch.items()) {
            if (item.state() == ItemState.PENDING) {
                SuspensionItem cancelled = new SuspensionItem(
                        item.itemId(),
                        item.ordinal(),
                        item.intentId(),
                        item.request(),
                        item.expiresAt(),
                        ItemState.CANCELLED,
                        item.answer(),
                        actor != null && !actor.isBlank() ? actor : item.actor(),
                        item.operationKey(),
                        now);
                suspensionDao.updateItem(connection, batch.run(), batch.batchId(), cancelled, now);
                cancelledItems.add(cancelled);
            } else {
                cancelledItems.add(item);
            }
        }
        SuspensionBatch cancelledBatch = new SuspensionBatch(
                batch.batchId(),
                batch.run(),
                Math.addExact(batch.revision(), 1L),
                SuspensionState.CANCELLED,
                cancelledItems,
                batch.createdAt(),
                batch.readyAt());
        suspensionDao.updateBatch(connection, cancelledBatch, now);
        return cancelledBatch;
    }

    private CommitResult replayOperation(
            Connection connection,
            SessionSnapshot session,
            String operationKey,
            String requestFingerprint,
            JdbcRunDao.OperationBinding binding) throws SQLException {
        if (!binding.requestFingerprint().equals(requestFingerprint)) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Operation key '" + operationKey
                            + "' was already bound with a different request fingerprint");
        }
        RunKey runKey = new RunKey(session.key(), binding.runId());
        StoredRun run = runDao.findRun(connection, runKey)
                .orElseThrow(() -> new SessionConflictException(
                        session.sessionId(), "Bound run missing for replay: " + binding.runId()));
        RunCheckpoint checkpoint = checkpointDao.find(connection, runKey).orElse(null);
        long watermark = journalDao.highWatermark(connection, runKey);
        return new CommitResult(session, run, checkpoint, watermark, List.of(), true);
    }

    private List<SessionEntry> validateEntries(
            Connection connection,
            SessionSnapshot session,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> newEntries) throws SQLException {
        Objects.requireNonNull(newEntries, "newEntries");
        verifyVersion(session, expectedVersion);
        verifyTip(session, expectedTipEntryId);
        if (newEntries.isEmpty()) {
            return List.of();
        }
        List<SessionEntry> validated = new ArrayList<>(newEntries.size());
        Set<String> seenIds = new HashSet<>();
        String expectedParent = expectedTipEntryId;
        long nextRevision = expectedVersion;
        for (SessionEntry entry : newEntries) {
            Objects.requireNonNull(entry, "entry");
            if (!session.sessionId().equals(entry.sessionId())) {
                throw JaException.invalidArgument(
                        "Entry belongs to a different session: " + entry.id());
            }
            if (!seenIds.add(entry.id()) || entryDao.exists(connection, session.key(), entry.id())) {
                throw JaException.invalidArgument("Duplicate entry id: " + entry.id());
            }
            if (!Objects.equals(expectedParent, entry.parentId())) {
                throw JaException.invalidArgument(
                        "Entry '" + entry.id() + "' parentId must equal '" + expectedParent + "'");
            }
            nextRevision = Math.addExact(nextRevision, 1L);
            if (entry.revision() != nextRevision) {
                throw JaException.invalidArgument(
                        "Entry '" + entry.id() + "' revision must equal " + nextRevision
                                + " but was " + entry.revision());
            }
            validated.add(entry);
            expectedParent = entry.id();
        }
        return List.copyOf(validated);
    }

    private boolean isClaimable(Connection connection, StoredRun run, Instant now)
            throws SQLException {
        if (run.state().isTerminal() || run.state() == RunState.OUTCOME_UNKNOWN) {
            return false;
        }
        if (run.fence() != null && !run.fence().isExpiredAt(now)) {
            return false;
        }
        if (run.state() == RunState.SUSPENDED) {
            return suspensionDao.hasClaimableSuspension(connection, run.key());
        }
        return run.state() == RunState.ACCEPTED
                || run.state() == RunState.RUNNING
                || run.state() == RunState.CANCEL_REQUESTED;
    }

    private void ensureNotBusyForHeaderMutation(Connection connection, SessionSnapshot session)
            throws SQLException {
        if (session.activeRunId() != null
                || suspensionDao.hasNonTerminalSuspension(connection, session.key())) {
            throw new SessionBusyException(session.sessionId());
        }
    }

    private void ensureIdleForMaintenance(Connection connection, SessionSnapshot session)
            throws SQLException {
        if (session.activeRunId() != null || runDao.hasNonTerminalRun(connection, session.key())) {
            throw new SessionBusyException(session.sessionId());
        }
    }

    private SessionSnapshot requireSession(
            Connection connection, SessionKey key, boolean forUpdate) throws SQLException {
        return sessionDao.lock(connection, key, forUpdate)
                .orElseThrow(() -> new SessionNotFoundException(key.sessionId()));
    }

    private static SessionSnapshot applyEntriesAndSlot(
            SessionSnapshot session,
            List<SessionEntry> entries,
            String nextActiveRunId,
            Instant updatedAt) {
        boolean slotChanged = !Objects.equals(session.activeRunId(), nextActiveRunId);
        if (entries.isEmpty() && !slotChanged) {
            return session;
        }
        long nextVersion = entries.isEmpty()
                ? Math.addExact(session.version(), 1L)
                : entries.getLast().revision();
        String nextTip = entries.isEmpty()
                ? session.tipEntryId()
                : entries.getLast().id();
        return new SessionSnapshot(
                session.key(),
                nextVersion,
                nextTip,
                nextActiveRunId,
                session.title(),
                session.metadata(),
                session.createdAt(),
                updatedAt.truncatedTo(ChronoUnit.MILLIS),
                session.archivedAt());
    }

    private static void verifyVersion(SessionSnapshot session, long expectedVersion) {
        RunTransitionRules.verifyVersion(session, expectedVersion);
    }

    private static void verifyTip(SessionSnapshot session, String expectedTipEntryId) {
        RunTransitionRules.verifyTip(session, expectedTipEntryId);
    }

    private static void verifyCheckpointRun(RunCheckpoint checkpoint, RunKey runKey) {
        RunTransitionRules.verifyCheckpointRun(checkpoint, runKey);
    }

    private static List<ToolIntent> validateIntentsForRun(RunKey runKey, List<ToolIntent> raw) {
        return RunTransitionRules.validateIntentsForRun(runKey, raw);
    }

    private static SeededData buildSeededData(
            SessionKey childKey,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        List<StoredAttachment> explicit = List.copyOf(attachments);
        boolean[] usedExplicit = new boolean[explicit.size()];
        List<StoredAttachment> derived = new ArrayList<>();
        AttachmentWriter writer = attachment -> {
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(
                        Objects.requireNonNull(attachment.base64Data(), "base64Data"));
            } catch (IllegalArgumentException error) {
                throw JaException.invalidAttachment("Invalid base64 attachment payload", error);
            }
            String sha256 = JdbcValues.sha256Hex(bytes);
            String fileName = attachment instanceof DocumentContent document
                    ? document.fileName()
                    : null;
            for (int index = 0; index < explicit.size(); index++) {
                if (usedExplicit[index]) {
                    continue;
                }
                StoredAttachment candidate = explicit.get(index);
                AttachmentRef ref = candidate.reference();
                if (ref.modality() == attachment.modality()
                        && ref.mimeType().equalsIgnoreCase(attachment.mimeType())
                        && Objects.equals(ref.fileName(), fileName)
                        && ref.sizeBytes() == bytes.length
                        && ref.sha256().equalsIgnoreCase(sha256)
                        && Arrays.equals(candidate.content(), bytes)) {
                    usedExplicit[index] = true;
                    return ref;
                }
            }
            AttachmentRef created = new AttachmentRef(
                    "att-" + UUID.randomUUID(),
                    attachment.modality(),
                    attachment.mimeType(),
                    fileName,
                    bytes.length,
                    sha256);
            derived.add(new StoredAttachment(created, bytes));
            return created;
        };
        List<SessionEntry> entries = new ArrayList<>();
        String parentId = null;
        long revision = 0L;
        for (Message message : seed.messages()) {
            revision++;
            String entryId = "seed-" + UUID.randomUUID();
            entries.add(new SessionEntry(
                    entryId,
                    childKey.sessionId(),
                    parentId,
                    revision,
                    EntryType.MESSAGE,
                    MessageCodec.toJson(message, writer),
                    seed.capturedAt()));
            parentId = entryId;
        }
        for (int index = 0; index < explicit.size(); index++) {
            if (!usedExplicit[index]) {
                throw JaException.invalidAttachment(
                        "Passed attachment is not referenced by seeded entries: "
                                + explicit.get(index).reference().attachmentId());
            }
        }
        revision++;
        JsonObject.Builder source = JsonObject.builder()
                .put("kind", "initial_context_seed")
                .put("parentSessionId", seed.sourceSessionKey().sessionId())
                .put("parentRunId", seed.parentRunId())
                .put("sourceSessionVersion", seed.sourceSessionVersion())
                .put("depth", (long) seed.depth())
                .put("capturedAt", seed.capturedAt().toString());
        if (seed.sourceTipEntryId() == null) {
            source.putNull("sourceTipEntryId");
        } else {
            source.put("sourceTipEntryId", seed.sourceTipEntryId());
        }
        entries.add(new SessionEntry(
                "seed-" + UUID.randomUUID(),
                childKey.sessionId(),
                parentId,
                revision,
                EntryType.CUSTOM,
                source.build(),
                seed.capturedAt()));
        List<StoredAttachment> allAttachments = new ArrayList<>(explicit);
        allAttachments.addAll(derived);
        return new SeededData(List.copyOf(entries), List.copyOf(allAttachments));
    }

    private static StoredRun copyRun(
            StoredRun base,
            RunState state,
            ExecutionPhase phase,
            long revision,
            ExecutionFence fence,
            String firstEntryId,
            String finalEntryId,
            RunAccounting accounting,
            String errorCode,
            String errorMessage,
            JsonObject terminalResultJson,
            Instant updatedAt,
            Instant completedAt) {
        return new StoredRun(
                base.key(),
                state,
                phase,
                revision,
                fence,
                firstEntryId,
                finalEntryId,
                base.profile(),
                accounting,
                base.outputContractId(),
                base.outputContractFingerprint(),
                base.parentSessionId(),
                base.parentRunId(),
                base.subrunDepth(),
                errorCode,
                errorMessage,
                terminalResultJson,
                base.createdAt(),
                updatedAt,
                completedAt,
                base.cancellation());
    }

    /** Prepared entries and resolved attachments for a seeded child session. */
    private record SeededData(
            List<SessionEntry> entries,
            List<StoredAttachment> attachments) {
    }
}
