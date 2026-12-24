/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.local;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.store.transition.BatchClosureValidator;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RenewResult;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.session.OperationKeys;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.Message;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Single-session aggregate enforcing all Ja 1.0 concurrency, fencing, idempotency, and closure
 * invariants in one shared place.
 *
 * <p>Both {@link InMemoryAgentStore} and {@link JsonlAgentStore} execute every transition
 * through this monitor-guarded state machine so their observable semantics remain 100% identical.
 * Validation runs to completion before mutating internal maps so rejected commits never leave
 * partial state behind.
 *
 * @author kongweiguang
 */
final class SessionState {
    /** Reserved actor identity accepted by the store for trusted clock-driven expirations. */
    static final String SYSTEM_EXPIRY_ACTOR = "system:expiry";

    private final Clock clock;
    private SessionSnapshot snapshot;
    private final List<SessionEntry> entries = new ArrayList<>();
    private final Map<String, SessionEntry> entriesById = new LinkedHashMap<>();
    private final Map<String, AttachmentRef> attachmentRefs = new LinkedHashMap<>();
    private final Map<String, StoredAttachment> attachmentContents = new LinkedHashMap<>();
    private final Map<String, OperationBinding> operations = new LinkedHashMap<>();
    private final Map<String, ResolutionBinding> resolutionOperations = new LinkedHashMap<>();
    private final Map<String, StoredRun> runs = new LinkedHashMap<>();
    private final Map<String, Long> lastFenceGeneration = new HashMap<>();
    private final Map<String, RunCheckpoint> checkpoints = new LinkedHashMap<>();
    private final Map<RunBatchKey, List<ToolIntent>> intents = new LinkedHashMap<>();
    private final Map<String, String> executionKeyOwners = new HashMap<>();
    private final Map<RunBatchKey, SuspensionBatch> suspensions = new LinkedHashMap<>();
    private final Map<String, List<JournalEvent>> journal = new LinkedHashMap<>();

    /** Creates state from an existing header during JSONL replay using UTC system clock. */
    SessionState(SessionSnapshot snapshot) {
        this(snapshot, Clock.systemUTC());
    }

    /** Creates state from an existing header during JSONL replay with an explicit clock. */
    SessionState(SessionSnapshot snapshot, Clock clock) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Creates a brand-new empty version-zero session state using UTC system clock. */
    static SessionState create(SessionKey key, String title, Map<String, String> metadata) {
        return create(key, title, metadata, Clock.systemUTC());
    }

    /** Creates a brand-new empty version-zero session state with an explicit clock. */
    static SessionState create(
            SessionKey key, String title, Map<String, String> metadata, Clock clock) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(clock, "clock");
        Instant now = nowMillis(clock);
        return new SessionState(
                new SessionSnapshot(key, 0L, null, null, title, metadata, now, now, null), clock);
    }

    /** Builds and validates a child session state from one prepared {@link ChildRunAdmission}. */
    static ChildBuildResult fromChildAdmission(ChildRunAdmission admission) {
        return fromChildAdmission(admission, Clock.systemUTC());
    }

    /** Builds and validates a child session state from one prepared {@link ChildRunAdmission}. */
    static ChildBuildResult fromChildAdmission(ChildRunAdmission admission, Clock clock) {
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(clock, "clock");
        SessionSnapshot target = admission.snapshot();
        SessionState state = new SessionState(new SessionSnapshot(
                target.key(),
                0L,
                null,
                null,
                target.title(),
                target.metadata(),
                target.createdAt(),
                target.createdAt(),
                null), clock);
        List<SessionEntry> validatedEntries = state.validateEntries(0L, null, admission.initialBatch().entries());
        state.validateAttachments(admission.initialBatch().attachments(), validatedEntries);
        state.applyAttachments(admission.initialBatch().attachments());
        SessionSnapshot updated = state.applyEntriesAndSlot(
                validatedEntries, admission.initialRun().runId(), target.updatedAt());
        if (!updated.equals(target)) {
            throw JaException.protocolError("Prepared child snapshot does not match its entry chain");
        }
        StoredRun run = admission.initialRun();
        state.operations.put(
                admission.operationKey(),
                new OperationBinding(admission.requestFingerprint(), run.runId()));
        state.runs.put(run.runId(), run);
        state.recordFenceGeneration(run);
        state.checkpoints.put(run.runId(), admission.initialCheckpoint());
        List<JournalEvent> events = state.appendJournalDrafts(
                run.key(), admission.events(), target.updatedAt());
        return new ChildBuildResult(state, validatedEntries, events);
    }

    /** Creates a seeded child session from a frozen parent context seed without starting a run. */
    static SeededBuildResult seeded(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        return seeded(childKey, title, metadata, seed, attachments, Clock.systemUTC());
    }

    /** Creates a seeded child session with an explicit clock matching the owning store. */
    static SeededBuildResult seeded(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments,
            Clock clock) {
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        Objects.requireNonNull(clock, "clock");
        List<StoredAttachment> explicitAttachments = List.copyOf(
                Objects.requireNonNull(attachments, "attachments"));
        seed.validateTargetSession(childKey);
        Instant now = nowMillis(clock);
        Instant entryTime = seed.capturedAt();
        SessionState state = new SessionState(
                new SessionSnapshot(childKey, 0L, null, null, title, metadata, now, now, null),
                clock);
        boolean[] usedExplicit = new boolean[explicitAttachments.size()];
        List<StoredAttachment> derivedAttachments = new ArrayList<>();
        AttachmentWriter writer = attachment -> {
            byte[] bytes = decodeBase64(attachment.base64Data());
            String sha256 = sha256Hex(bytes);
            String fileName = attachment instanceof DocumentContent document
                    ? document.fileName()
                    : null;
            for (int index = 0; index < explicitAttachments.size(); index++) {
                if (usedExplicit[index]) {
                    continue;
                }
                StoredAttachment candidate = explicitAttachments.get(index);
                AttachmentRef reference = candidate.reference();
                if (reference.modality() == attachment.modality()
                        && reference.mimeType().equalsIgnoreCase(attachment.mimeType())
                        && Objects.equals(reference.fileName(), fileName)
                        && reference.sizeBytes() == bytes.length
                        && reference.sha256().equalsIgnoreCase(sha256)
                        && Arrays.equals(candidate.content(), bytes)) {
                    usedExplicit[index] = true;
                    return reference;
                }
            }
            AttachmentRef created = new AttachmentRef(
                    "att-" + UUID.randomUUID(),
                    attachment.modality(),
                    attachment.mimeType(),
                    fileName,
                    bytes.length,
                    sha256);
            derivedAttachments.add(new StoredAttachment(created, bytes));
            return created;
        };
        List<SessionEntry> newEntries = new ArrayList<>();
        String parentId = null;
        long revision = 0L;
        for (Message message : seed.messages()) {
            revision++;
            String entryId = "seed-" + UUID.randomUUID();
            JsonObject payload = MessageCodec.toJson(message, writer);
            newEntries.add(new SessionEntry(
                    entryId,
                    childKey.sessionId(),
                    parentId,
                    revision,
                    EntryType.MESSAGE,
                    payload,
                    entryTime));
            parentId = entryId;
        }
        for (int index = 0; index < explicitAttachments.size(); index++) {
            if (!usedExplicit[index]) {
                throw JaException.invalidAttachment(
                        "Passed attachment is not referenced by seeded entries: "
                                + explicitAttachments.get(index).reference().attachmentId());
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
        newEntries.add(new SessionEntry(
                "seed-" + UUID.randomUUID(),
                childKey.sessionId(),
                parentId,
                revision,
                EntryType.CUSTOM,
                source.build(),
                entryTime));
        List<StoredAttachment> allAttachments = new ArrayList<>(explicitAttachments);
        allAttachments.addAll(derivedAttachments);
        List<StoredAttachment> finalAttachments = List.copyOf(allAttachments);
        List<SessionEntry> validatedEntries = state.validateEntries(0L, null, newEntries);
        state.validateAttachments(finalAttachments, validatedEntries);
        state.applyAttachments(finalAttachments);
        state.applyEntriesAndSlot(validatedEntries, null, now);
        return new SeededBuildResult(state, validatedEntries, finalAttachments);
    }

    /** Returns the current immutable session header snapshot. */
    synchronized SessionSnapshot snapshot() {
        return snapshot;
    }

    /** Returns all append-only entries in insertion order. */
    synchronized List<SessionEntry> entries() {
        return List.copyOf(entries);
    }

    /** Returns the complete session tree projection for inspection or maintenance. */
    synchronized SessionTree readTree() {
        return new SessionTree(snapshot, entries);
    }

    /**
     * Reads the header and effective active path from the most recent valid compaction boundary
     * through the current tip at one consistent snapshot revision.
     */
    synchronized SessionReadView readActive() {
        String tipId = snapshot.tipEntryId();
        if (tipId == null) {
            return new SessionReadView(snapshot, null, List.of(), snapshot.version());
        }
        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String currentId = tipId;
        while (currentId != null) {
            SessionEntry entry = entriesById.get(currentId);
            if (entry == null) {
                throw JaException.protocolError("Missing session entry on active path: " + currentId);
            }
            if (!visited.add(currentId)) {
                throw JaException.protocolError("Cycle detected at session entry: " + currentId);
            }
            reversed.add(entry);
            currentId = entry.parentId();
        }
        Collections.reverse(reversed);

        int compactionIndex = -1;
        CompactionPayload boundary = null;
        int sliceStart = 0;
        for (int index = reversed.size() - 1; index >= 0; index--) {
            SessionEntry candidate = reversed.get(index);
            if (candidate.type() != EntryType.COMPACTION) {
                continue;
            }
            CompactionPayload payload = CompactionPayload.fromJson(candidate.payload());
            if (payload.firstKeptEntryId().equals(candidate.id())) {
                compactionIndex = index;
                boundary = payload;
                sliceStart = index + 1;
                break;
            }
            int firstKeptIndex = indexOfEntry(reversed, payload.firstKeptEntryId(), index);
            if (firstKeptIndex >= 0) {
                compactionIndex = index;
                boundary = payload;
                sliceStart = firstKeptIndex;
                break;
            }
            if (compactionIndex < 0) {
                compactionIndex = index;
                boundary = payload;
                sliceStart = index + 1;
            }
        }

        if (compactionIndex < 0) {
            return new SessionReadView(snapshot, null, List.copyOf(reversed), snapshot.version());
        }
        List<SessionEntry> active = new ArrayList<>(Math.max(0, reversed.size() - sliceStart));
        for (int index = sliceStart; index < reversed.size(); index++) {
            if (index != compactionIndex) {
                active.add(reversed.get(index));
            }
        }
        return new SessionReadView(snapshot, boundary, List.copyOf(active), snapshot.version());
    }

    /** Moves only the active tip pointer without copying history. */
    synchronized SessionSnapshot branch(long expectedVersion, String targetEntryId) {
        ensureNotBusyForHeaderMutation();
        verifyVersion(expectedVersion);
        Objects.requireNonNull(targetEntryId, "targetEntryId");
        if (!entriesById.containsKey(targetEntryId)) {
            throw JaException.invalidArgument("Unknown target entry: " + targetEntryId);
        }
        if (targetEntryId.equals(snapshot.tipEntryId())) {
            return snapshot;
        }
        snapshot = new SessionSnapshot(
                snapshot.key(),
                Math.addExact(snapshot.version(), 1L),
                targetEntryId,
                snapshot.activeRunId(),
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                nowMillis(),
                snapshot.archivedAt());
        return snapshot;
    }

    /** Updates session title and metadata with optimistic-lock comparison. */
    synchronized SessionSnapshot updateMetadata(
            long expectedVersion, String title, Map<String, String> metadata) {
        ensureNotBusyForHeaderMutation();
        verifyVersion(expectedVersion);
        Objects.requireNonNull(metadata, "metadata");
        snapshot = new SessionSnapshot(
                snapshot.key(),
                Math.addExact(snapshot.version(), 1L),
                snapshot.tipEntryId(),
                snapshot.activeRunId(),
                title,
                metadata,
                snapshot.createdAt(),
                nowMillis(),
                snapshot.archivedAt());
        return snapshot;
    }

    /** Marks an idle session archived at {@code now}, returning the current header when already archived. */
    synchronized SessionSnapshot archive(Instant now) {
        Objects.requireNonNull(now, "now");
        ensureIdleForMaintenance();
        if (snapshot.archivedAt() != null) {
            return snapshot;
        }
        Instant timestamp = now.truncatedTo(ChronoUnit.MILLIS);
        snapshot = new SessionSnapshot(
                snapshot.key(),
                Math.addExact(snapshot.version(), 1L),
                snapshot.tipEntryId(),
                null,
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                timestamp,
                timestamp);
        return snapshot;
    }

    /** Rejects delete, purge, or archive whenever the session owns any active or non-terminal run. */
    synchronized void ensureIdleForMaintenance() {
        if (snapshot.activeRunId() != null) {
            throw new SessionBusyException(snapshot.sessionId());
        }
        for (StoredRun run : runs.values()) {
            if (!run.state().isTerminal()) {
                throw new SessionBusyException(snapshot.sessionId());
            }
        }
    }

    /**
     * Checks whether this session can be permanently purged by retention maintenance.
     *
     * <p>Requires an archive timestamp strictly before {@code cutoff}, no active run slot, only
     * terminal runs, no open suspension batches, and no unresolved {@code OUTCOME_UNKNOWN} tool
     * intents. Parent-child cross-session references are validated separately by the owning store.
     */
    synchronized boolean isEligibleForRetentionPurge(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff");
        if (snapshot.archivedAt() == null || !snapshot.archivedAt().isBefore(cutoff)) {
            return false;
        }
        if (snapshot.activeRunId() != null) {
            return false;
        }
        for (StoredRun run : runs.values()) {
            if (!run.state().isTerminal()) {
                return false;
            }
        }
        for (SuspensionBatch batch : suspensions.values()) {
            if (!batch.state().isTerminal()) {
                return false;
            }
        }
        for (List<ToolIntent> batchIntents : intents.values()) {
            for (ToolIntent intent : batchIntents) {
                if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Collects parent session keys that cannot be purged because this session contains a child run
     * that is either non-terminal, unarchived, or archived at or after {@code cutoff}.
     */
    synchronized void collectProtectedParentKeys(Set<SessionKey> protectedParents, Instant cutoff) {
        Objects.requireNonNull(protectedParents, "protectedParents");
        Objects.requireNonNull(cutoff, "cutoff");
        boolean childSessionProtected =
                snapshot.archivedAt() == null || !snapshot.archivedAt().isBefore(cutoff);
        for (StoredRun run : runs.values()) {
            if (run.parentSessionId() != null && (!run.state().isTerminal() || childSessionProtected)) {
                protectedParents.add(new SessionKey(
                        snapshot.key().tenantId(), snapshot.key().userId(), run.parentSessionId()));
            }
        }
    }

    /** Finds a stored attachment copy by id (memory store path). */
    synchronized Optional<StoredAttachment> findAttachment(String attachmentId) {
        Objects.requireNonNull(attachmentId, "attachmentId");
        AttachmentRef ref = attachmentRefs.get(attachmentId);
        StoredAttachment stored = attachmentContents.get(attachmentId);
        if (ref == null || stored == null) {
            return Optional.empty();
        }
        return Optional.of(new StoredAttachment(ref, stored.content()));
    }

    /** Finds attachment metadata reference by id (JSONL store path). */
    synchronized Optional<AttachmentRef> findAttachmentRef(String attachmentId) {
        return Optional.ofNullable(attachmentRefs.get(attachmentId));
    }

    /** Finds one run record by id. */
    synchronized Optional<StoredRun> findRun(String runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    /** Lists all runs belonging to this session in creation-time then run-id order. */
    synchronized List<StoredRun> listRuns() {
        return runs.values().stream()
                .sorted(Comparator.comparing(StoredRun::createdAt).thenComparing(StoredRun::runId))
                .toList();
    }

    /** Returns an unsorted snapshot of all runs in this session. */
    synchronized List<StoredRun> runs() {
        return List.copyOf(runs.values());
    }

    /** Finds the latest durable checkpoint for {@code runId}. */
    synchronized Optional<RunCheckpoint> findCheckpoint(String runId) {
        return Optional.ofNullable(checkpoints.get(runId));
    }

    /** Finds frozen intents for one batch in original {@code callIndex} order. */
    synchronized List<ToolIntent> findIntents(String runId, String batchId) {
        List<ToolIntent> list = intents.get(new RunBatchKey(runId, batchId));
        return list == null ? List.of() : List.copyOf(list);
    }

    /** Finds all tool intents persisted for one run in deterministic batch/callIndex order. */
    synchronized List<ToolIntent> findAllIntents(String runId) {
        List<ToolIntent> result = new ArrayList<>();
        for (Map.Entry<RunBatchKey, List<ToolIntent>> entry : intents.entrySet()) {
            if (entry.getKey().runId().equals(runId)) {
                result.addAll(entry.getValue());
            }
        }
        result.sort(Comparator.comparing(ToolIntent::batchId).thenComparingInt(ToolIntent::callIndex));
        return List.copyOf(result);
    }

    /** Finds the open ({@code OPEN} or {@code READY}) suspension batch for {@code runId}. */
    synchronized Optional<SuspensionBatch> findOpenSuspension(String runId) {
        for (SuspensionBatch batch : suspensions.values()) {
            if (batch.run().runId().equals(runId) && !batch.state().isTerminal()) {
                return Optional.of(batch);
            }
        }
        return Optional.empty();
    }

    /** Finds one suspension batch by run and batch identity in any lifecycle state. */
    synchronized Optional<SuspensionBatch> findBatch(String runId, String batchId) {
        return Optional.ofNullable(suspensions.get(new RunBatchKey(runId, batchId)));
    }

    /** Returns the highest assigned journal cursor for {@code runId}, or {@code 0L} if empty. */
    synchronized long highWatermark(String runId) {
        List<JournalEvent> events = journal.get(runId);
        return events == null || events.isEmpty() ? 0L : events.getLast().cursor();
    }

    /** Reads up to {@code limit} journal events strictly after {@code afterCursor}. */
    synchronized List<JournalEvent> readJournalAfter(String runId, long afterCursor, int limit) {
        if (afterCursor < 0L) {
            throw JaException.invalidArgument("afterCursor cannot be negative");
        }
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        List<JournalEvent> events = journal.get(runId);
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<JournalEvent> page = new ArrayList<>();
        for (JournalEvent event : events) {
            if (event.cursor() > afterCursor) {
                page.add(event);
                if (page.size() >= limit) {
                    break;
                }
            }
        }
        return List.copyOf(page);
    }

    /** Checks an operation binding (including resolution-prefixed keys) for idempotent replay. */
    synchronized Optional<OperationBinding> findOperation(String operationKey) {
        if (operationKey.startsWith(RunTransitionRules.RESOLUTION_OPERATION_PREFIX)) {
            String raw = operationKey.substring(RunTransitionRules.RESOLUTION_OPERATION_PREFIX.length());
            ResolutionBinding binding = resolutionOperations.get(raw);
            return binding == null
                    ? Optional.empty()
                    : Optional.of(new OperationBinding(binding.fingerprint(), binding.runId()));
        }
        return Optional.ofNullable(operations.get(operationKey));
    }

    /** Builds a {@link CommitResult} for an existing operation replay without mutating state. */
    synchronized CommitResult replayResult(String runId) {
        return new CommitResult(
                snapshot,
                runs.get(runId),
                checkpoints.get(runId),
                highWatermark(runId),
                List.of(),
                true);
    }

    /** Collects runs in this session eligible for lease claim/recovery strictly after {@code after}. */
    synchronized List<StoredRun> findRecoverable(Instant now, RecoveryCursor after) {
        Objects.requireNonNull(now, "now");
        List<StoredRun> matches = new ArrayList<>();
        for (StoredRun run : runs.values()) {
            if (after != null && RecoveryCursor.of(run).compareTo(after) <= 0) {
                continue;
            }
            if (isRecoverable(run, now)) {
                matches.add(run);
            }
        }
        return matches;
    }

    /** Collects overdue pending suspension items in {@code OPEN} batches strictly after {@code after}. */
    synchronized List<DueSuspension> findDue(Instant now, DueSuspensionCursor after) {
        Objects.requireNonNull(now, "now");
        List<DueSuspension> matches = new ArrayList<>();
        for (SuspensionBatch batch : suspensions.values()) {
            if (batch.state() != SuspensionState.OPEN) {
                continue;
            }
            for (SuspensionItem item : batch.items()) {
                Instant effectiveExpiry = item.effectiveExpiresAt();
                if (item.state() != ItemState.PENDING || effectiveExpiry == null) {
                    continue;
                }
                if (effectiveExpiry.isAfter(now)) {
                    continue;
                }
                DueSuspension candidate = new DueSuspension(batch.run(), batch.batchId(), item);
                if (after != null && DueSuspensionCursor.of(candidate).compareTo(after) <= 0) {
                    continue;
                }
                matches.add(candidate);
            }
        }
        return matches;
    }

    /**
     * Atomically starts a new run or replays an already-bound idempotent operation.
     *
     * <p>Operation-key lookup intentionally precedes active-run, version, and tip checks so a
     * retried start request returns the original run even after state has moved forward.
     */
    synchronized StartDelta start(StartRunCommand command) {
        Objects.requireNonNull(command, "command");
        OperationKeys.requireValidOperationKey(command.operationKey());
        OperationBinding existing = operations.get(command.operationKey());
        if (existing != null) {
            if (!existing.requestFingerprint().equals(command.requestFingerprint())) {
                throw new SessionConflictException(
                        snapshot.sessionId(),
                        "Operation key '" + command.operationKey()
                                + "' was already bound with a different request fingerprint");
            }
            CommitResult replay = new CommitResult(
                    snapshot,
                    runs.get(existing.runId()),
                    checkpoints.get(existing.runId()),
                    highWatermark(existing.runId()),
                    List.of(),
                    true);
            return new StartDelta(replay, List.of(), List.of(), List.of());
        }
        if (snapshot.activeRunId() != null) {
            throw new SessionBusyException(snapshot.sessionId());
        }
        verifyVersion(command.expectedSessionVersion());
        verifyTip(command.expectedTipEntryId());
        StoredRun incomingRun = command.run();
        if (runs.containsKey(incomingRun.runId())) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Run already exists: " + incomingRun.runId());
        }
        if (snapshot.archivedAt() != null) {
            throw JaException.executionRejected(
                    "Cannot start a run in archived session: " + snapshot.sessionId());
        }

        List<SessionEntry> validatedEntries = validateEntries(
                command.expectedSessionVersion(),
                command.expectedTipEntryId(),
                command.initialBatch().entries());
        validateAttachments(command.initialBatch().attachments(), validatedEntries);

        Instant now = nowMillis();
        String firstEntryId = incomingRun.firstEntryId() != null
                ? incomingRun.firstEntryId()
                : (validatedEntries.isEmpty() ? null : validatedEntries.getFirst().id());
        StoredRun storedRun = new StoredRun(
                incomingRun.key(),
                incomingRun.state(),
                incomingRun.phase(),
                incomingRun.revision(),
                command.fence(),
                firstEntryId,
                incomingRun.finalEntryId(),
                incomingRun.profile(),
                incomingRun.accounting(),
                incomingRun.outputContractId(),
                incomingRun.outputContractFingerprint(),
                incomingRun.parentSessionId(),
                incomingRun.parentRunId(),
                incomingRun.subrunDepth(),
                incomingRun.errorCode(),
                incomingRun.errorMessage(),
                incomingRun.terminalResultJson(),
                incomingRun.createdAt(),
                now,
                incomingRun.completedAt(),
                incomingRun.cancellation());

        applyAttachments(command.initialBatch().attachments());
        SessionSnapshot updatedSnapshot = applyEntriesAndSlot(
                validatedEntries, storedRun.runId(), now);
        operations.put(
                command.operationKey(),
                new OperationBinding(command.requestFingerprint(), storedRun.runId()));
        runs.put(storedRun.runId(), storedRun);
        recordFenceGeneration(storedRun);
        checkpoints.put(storedRun.runId(), command.checkpoint());
        List<JournalEvent> appendedEvents = appendJournalDrafts(
                storedRun.key(), command.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot,
                storedRun,
                command.checkpoint(),
                highWatermark(storedRun.runId()),
                appendedEvents,
                false);
        return new StartDelta(
                result,
                validatedEntries,
                refsOf(command.initialBatch().attachments()),
                appendedEvents);
    }

    /**
     * Attempts to claim execution ownership with a strictly incremented fencing generation.
     *
     * <p>Run revision is intentionally preserved on claim because ownership fencing uses
     * {@link ExecutionFence#generation()} while {@code revision} tracks committed state transitions.
     */
    synchronized Optional<StoredRun> claim(
            RunKey runKey, String ownerId, Instant now, Instant leaseUntil) {
        Objects.requireNonNull(runKey, "runKey");
        if (ownerId == null || ownerId.isBlank()) {
            throw JaException.invalidArgument("ownerId cannot be blank");
        }
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(leaseUntil, "leaseUntil");
        StoredRun run = runs.get(runKey.runId());
        if (run == null || !run.key().equals(runKey) || !isClaimable(run, now)) {
            return Optional.empty();
        }
        long currentGeneration = run.fence() == null ? 0L : run.fence().generation();
        long priorGeneration = lastFenceGeneration.getOrDefault(run.runId(), 0L);
        long nextGeneration = Math.addExact(Math.max(currentGeneration, priorGeneration), 1L);
        lastFenceGeneration.put(run.runId(), nextGeneration);
        ExecutionFence newFence = new ExecutionFence(ownerId, nextGeneration, leaseUntil);
        RunState nextState = switch (run.state()) {
            case ACCEPTED, SUSPENDED -> RunState.RUNNING;
            case RUNNING -> RunState.RUNNING;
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
        runs.put(updated.runId(), updated);
        return Optional.of(updated);
    }

    /**
     * Renews an active, unexpired lease strictly matching {@code fence.ownerId()} and
     * {@code fence.generation()}, preserving ownership and extending {@code leaseUntil} even when
     * a durable cancellation intent awaits cooperative shutdown.
     */
    synchronized RenewOutcome renew(RunKey runKey, ExecutionFence fence, Instant newLeaseUntil) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(fence, "fence");
        Objects.requireNonNull(newLeaseUntil, "newLeaseUntil");
        Instant now = nowMillis();
        StoredRun run = runs.get(runKey.runId());
        if (run == null || !run.key().equals(runKey)) {
            return RenewOutcome.lost();
        }
        RenewResult renewResult = RunTransitionRules.evaluateRenew(run, fence, now, newLeaseUntil);
        if (!renewResult.isOwned()) {
            return RenewOutcome.lost();
        }
        StoredRun updated = copyRun(
                run,
                run.state(),
                run.phase(),
                run.revision(),
                renewResult.fence(),
                run.firstEntryId(),
                run.finalEntryId(),
                run.accounting(),
                run.errorCode(),
                run.errorMessage(),
                run.terminalResultJson(),
                now,
                run.completedAt());
        runs.put(updated.runId(), updated);
        return new RenewOutcome(renewResult, updated);
    }

    /**
     * Durably records a monotonic cancellation intent following {@link RunTransitionRules#planCancel}.
     *
     * <p>Never mutates {@code ownerId}, {@code generation}, or {@code run_revision} for live
     * non-terminal leases so in-flight non-{@code SAFE} tool results can still commit cleanly.
     */
    synchronized CancelDelta requestCancel(CancelRequest request) {
        Objects.requireNonNull(request, "request");
        RunKey runKey = request.runKey();
        StoredRun run = runs.get(runKey.runId());
        if (run == null || !run.key().equals(runKey)) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Unknown run: " + runKey.runId());
        }
        Instant now = nowMillis();
        RunTransitionRules.CancelPlan plan = RunTransitionRules.planCancel(run, request, now);
        if (run.state().isTerminal()) {
            return new CancelDelta(
                    plan.toResult(runKey), false, snapshot, run, false, List.of(), List.of());
        }

        boolean stateChanged = plan.targetState() != run.state();
        boolean intentAdded = plan.newlyRequested();
        List<SuspensionBatch> cancelledSuspensions = plan.closeOpenSuspension()
                ? cancelOpenSuspensions(runKey, request.actor(), now)
                : List.of();

        boolean clearCheckpoint = false;
        SessionSnapshot updatedSnapshot = snapshot;
        StoredRun updatedRun = run;
        List<JournalEvent> appendedEvents = List.of();

        if (stateChanged || intentAdded) {
            long nextRevision = run.revision();
            ExecutionFence nextFence = run.fence();
            ExecutionPhase nextPhase = run.phase();
            Instant completedAt = run.completedAt();
            if (plan.targetState().isTerminal()) {
                nextRevision = Math.addExact(run.revision(), 1L);
                nextFence = null;
                nextPhase = ExecutionPhase.FINALIZE_RUN;
                completedAt = now;
                checkpoints.remove(run.runId());
                clearCheckpoint = true;
                if (run.runId().equals(snapshot.activeRunId())) {
                    updatedSnapshot = new SessionSnapshot(
                            snapshot.key(),
                            Math.addExact(snapshot.version(), 1L),
                            snapshot.tipEntryId(),
                            null,
                            snapshot.title(),
                            snapshot.metadata(),
                            snapshot.createdAt(),
                            now,
                            snapshot.archivedAt());
                    snapshot = updatedSnapshot;
                }
            }
            updatedRun = new StoredRun(
                    run.key(),
                    plan.targetState(),
                    nextPhase,
                    nextRevision,
                    nextFence,
                    run.firstEntryId(),
                    run.finalEntryId(),
                    run.profile(),
                    run.accounting(),
                    run.outputContractId(),
                    run.outputContractFingerprint(),
                    run.parentSessionId(),
                    run.parentRunId(),
                    run.subrunDepth(),
                    run.errorCode(),
                    run.errorMessage(),
                    run.terminalResultJson(),
                    run.createdAt(),
                    now,
                    completedAt,
                    plan.effectiveIntent());
            runs.put(updatedRun.runId(), updatedRun);

            String eventType = plan.targetState() == RunState.CANCELLED
                    ? RunTransitionRules.EVENT_RUN_CANCELLED
                    : RunTransitionRules.EVENT_RUN_CANCEL_REQUESTED;
            JsonObject payload = JsonObject.builder()
                    .put("operationKey", plan.effectiveIntent().operationKey())
                    .put("actor", plan.effectiveIntent().actor())
                    .put("reason", plan.effectiveIntent().reason())
                    .put("state", plan.targetState().name())
                    .build();
            appendedEvents = appendJournalDrafts(
                    runKey, List.of(new JournalEventDraft(eventType, null, payload)), now);
        }

        boolean persisted = stateChanged || intentAdded || !cancelledSuspensions.isEmpty();
        return new CancelDelta(
                plan.toResult(runKey),
                persisted,
                updatedSnapshot,
                updatedRun,
                clearCheckpoint,
                cancelledSuspensions,
                appendedEvents);
    }

    /**
     * Executes one atomic {@link RunCommit} transaction across session, run, checkpoint, intent,
     * suspension, and journal state after full pre-mutation validation.
     */
    synchronized CommitDelta commit(RunCommit commit) {
        Objects.requireNonNull(commit, "commit");
        RunKey runKey = commit.runKey();
        StoredRun run = runs.get(runKey.runId());
        if (run == null || !run.key().equals(runKey)) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Unknown run: " + runKey.runId());
        }
        // Check idempotent replay before terminal, fence, revision, and tip guards so retries of a
        // completed resolution (including TERMINATE_RUN) return the original committed outcome.
        if (commit instanceof RunCommit.ResolveUnknownOutcome resolve) {
            OutcomeResolutionRequest resolution = resolve.resolution();
            String resolutionFingerprint = resolutionFingerprint(resolution);
            ResolutionBinding existingResolution = resolutionOperations.get(resolution.operationKey());
            if (existingResolution != null) {
                if (!existingResolution.fingerprint().equals(resolutionFingerprint)) {
                    throw new SessionConflictException(
                            snapshot.sessionId(),
                            "Resolution operationKey '" + resolution.operationKey()
                                    + "' was already used with a different disposition");
                }
                if (!existingResolution.runId().equals(run.runId())) {
                    throw new SessionConflictException(
                            snapshot.sessionId(),
                            "Resolution operationKey '" + resolution.operationKey()
                                    + "' was already bound to run '" + existingResolution.runId() + "'");
                }
                return new CommitDelta(
                        new CommitResult(
                                snapshot,
                                run,
                                checkpoints.get(run.runId()),
                                highWatermark(run.runId()),
                                List.of(),
                                true),
                        List.of(),
                        List.of(),
                        false,
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        null);
            }
        }
        if (run.state().isTerminal()) {
            throw new SessionConflictException(
                    snapshot.sessionId(), "Run is already terminal: " + runKey.runId());
        }
        Instant now = nowMillis();
        // OUTCOME_UNKNOWN explicitly releases live execution leases and survives restarts, so human
        // disposition must only enforce owner/generation matching and expiry when an unexpired lease exists.
        boolean allowRestartDisposition = commit instanceof RunCommit.ResolveUnknownOutcome
                && run.state() == RunState.OUTCOME_UNKNOWN
                && (run.fence() == null || run.fence().isExpiredAt(now));
        if (!allowRestartDisposition) {
            RunTransitionRules.verifyActiveFence(snapshot, run, commit.fence(), now);
        }
        if (commit.expectedRevision() != run.revision()) {
            throw new SessionConflictException(
                    snapshot.sessionId(), commit.expectedRevision(), run.revision());
        }
        verifyTip(commit.expectedTipEntryId());

        long nextRevision = Math.addExact(run.revision(), 1L);

        return switch (commit) {
            case RunCommit.AdvancePhase c -> applyAdvancePhase(run, c, nextRevision, now);
            case RunCommit.CommitModelResponse c -> applyCommitModelResponse(run, c, nextRevision, now);
            case RunCommit.PrepareToolBatch c -> applyPrepareToolBatch(run, c, nextRevision, now);
            case RunCommit.RecordToolIntentRunning c -> applyRecordToolIntentRunning(run, c, nextRevision, now);
            case RunCommit.CommitToolIntentResult c -> applyCommitToolIntentResult(run, c, nextRevision, now);
            case RunCommit.CommitToolBatch c -> applyCommitToolBatch(run, c, nextRevision, now);
            case RunCommit.ResolveUnknownOutcome c -> applyResolveUnknownOutcome(run, c, nextRevision, now);
            case RunCommit.CommitCompaction c -> applyCommitCompaction(run, c, nextRevision, now);
            case RunCommit.FinishRun c -> applyFinishRun(run, c, nextRevision, now);
            default -> throw JaException.internalError(
                    "Unsupported RunCommit variant: " + commit.getClass().getName(), null);
        };
    }

    /**
     * Atomically records one submission or clock-driven expiry against {@code batchId}.
     *
     * <p>External callers must call {@link SuspensionSubmission#validateUserSubmission()} before
     * invoking the store because this port method also serves trusted runtime completion of
     * {@link ChildWaitResult} items. Kind symmetry is always enforced here.
     */
    synchronized SuspensionSubmitResult submit(
            RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(submission, "submission");
        Objects.requireNonNull(now, "now");
        RunBatchKey batchKey = new RunBatchKey(runKey.runId(), batchId);
        SuspensionBatch batch = suspensions.get(batchKey);
        if (batch == null || !batch.run().equals(runKey)) {
            throw JaException.suspensionConflict("Unknown suspension batch: " + batchId);
        }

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
                    "Suspension batch '" + batchId + "' is not accepting submissions in state "
                            + batch.state());
        }
        if (submission.expectedRevision() != batch.revision()) {
            throw JaException.suspensionConflict(
                    "Suspension batch revision conflict: expected " + submission.expectedRevision()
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
                    "Unknown suspension item '" + submission.itemId() + "' in batch " + batchId);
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
                    "Suspension item '" + current.itemId() + "' expired at " + effectiveExpiry);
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
        suspensions.put(batchKey, updatedBatch);
        return new SuspensionSubmitResult(updatedBatch, updatedItem, false, allResolved);
    }

    /** Atomically cancels an open ({@code OPEN} or {@code READY}) suspension batch for {@code runKey}. */
    synchronized Optional<SuspensionBatch> cancelOpen(
            RunKey runKey, String actor, String reason, Instant now) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(now, "now");
        Instant timestamp = now.truncatedTo(ChronoUnit.MILLIS);
        for (Map.Entry<RunBatchKey, SuspensionBatch> entry : suspensions.entrySet()) {
            SuspensionBatch batch = entry.getValue();
            if (batch.run().equals(runKey) && !batch.state().isTerminal()) {
                SuspensionBatch cancelled = cancelBatch(batch, actor, timestamp);
                entry.setValue(cancelled);
                return Optional.of(cancelled);
            }
        }
        return Optional.empty();
    }

    /** Replays one {@code snapshot} header mutation from JSONL. */
    synchronized void replaySnapshot(SessionSnapshot restored) {
        Objects.requireNonNull(restored, "restored");
        if (!snapshot.key().equals(restored.key())
                || restored.version() < snapshot.version()
                || !snapshot.createdAt().equals(restored.createdAt())) {
            throw JaException.protocolError("Invalid session snapshot transition during JSONL replay");
        }
        if (restored.tipEntryId() != null && !entriesById.containsKey(restored.tipEntryId())) {
            throw JaException.protocolError("Snapshot references a missing tip during JSONL replay");
        }
        snapshot = restored;
    }

    /** Replays one seeded {@code entries} batch from JSONL. */
    synchronized void replayEntries(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> loggedEntries,
            List<AttachmentRef> loggedAttachments) {
        registerReplayAttachments(loggedAttachments);
        List<SessionEntry> validated = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), loggedEntries);
        for (SessionEntry entry : validated) {
            entries.add(entry);
            entriesById.put(entry.id(), entry);
        }
        snapshot = loggedSnapshot;
    }

    /** Replays one atomic {@code run-start} record from JSONL. */
    synchronized void replayRunStart(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> loggedEntries,
            List<AttachmentRef> loggedAttachments,
            String operationKey,
            String requestFingerprint,
            StoredRun loggedRun,
            RunCheckpoint loggedCheckpoint,
            List<JournalEvent> loggedEvents) {
        registerReplayAttachments(loggedAttachments);
        List<SessionEntry> validated = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), loggedEntries);
        for (SessionEntry entry : validated) {
            entries.add(entry);
            entriesById.put(entry.id(), entry);
        }
        snapshot = loggedSnapshot;
        operations.put(operationKey, new OperationBinding(requestFingerprint, loggedRun.runId()));
        runs.put(loggedRun.runId(), loggedRun);
        recordFenceGeneration(loggedRun);
        checkpoints.put(loggedRun.runId(), loggedCheckpoint);
        replayJournalEvents(loggedRun.runId(), loggedEvents);
    }

    /** Replays a {@code run-claim} or {@code run-renew} record from JSONL. */
    synchronized void replayRunLease(StoredRun loggedRun) {
        Objects.requireNonNull(loggedRun, "loggedRun");
        if (!snapshot.key().equals(loggedRun.sessionKey())) {
            throw JaException.protocolError("Run lease belongs to a different session during replay");
        }
        runs.put(loggedRun.runId(), loggedRun);
        recordFenceGeneration(loggedRun);
    }

    /** Replays one atomic {@code run-commit} record from JSONL. */
    synchronized void replayRunCommit(
            SessionSnapshot loggedSnapshot,
            List<SessionEntry> loggedEntries,
            List<AttachmentRef> loggedAttachments,
            StoredRun loggedRun,
            RunCheckpoint loggedCheckpoint,
            boolean clearCheckpoint,
            List<ToolIntent> loggedIntents,
            List<SuspensionBatch> loggedSuspensions,
            List<JournalEvent> loggedEvents,
            String resolutionOperationKey,
            String resolutionFingerprint) {
        registerReplayAttachments(loggedAttachments);
        if (!loggedEntries.isEmpty()) {
            List<SessionEntry> validated = validateEntries(
                    snapshot.version(), snapshot.tipEntryId(), loggedEntries);
            for (SessionEntry entry : validated) {
                entries.add(entry);
                entriesById.put(entry.id(), entry);
            }
        }
        snapshot = loggedSnapshot;
        runs.put(loggedRun.runId(), loggedRun);
        recordFenceGeneration(loggedRun);
        if (clearCheckpoint) {
            checkpoints.remove(loggedRun.runId());
        } else if (loggedCheckpoint != null) {
            checkpoints.put(loggedRun.runId(), loggedCheckpoint);
        }
        if (!loggedIntents.isEmpty()) {
            Map<RunBatchKey, List<ToolIntent>> grouped = new LinkedHashMap<>();
            for (ToolIntent intent : loggedIntents) {
                RunBatchKey key = new RunBatchKey(intent.run().runId(), intent.batchId());
                grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(intent);
            }
            for (Map.Entry<RunBatchKey, List<ToolIntent>> group : grouped.entrySet()) {
                mergeBatchIntents(group.getKey(), group.getValue());
            }
        }
        for (SuspensionBatch batch : loggedSuspensions) {
            suspensions.put(new RunBatchKey(batch.run().runId(), batch.batchId()), batch);
        }
        replayJournalEvents(loggedRun.runId(), loggedEvents);
        if (resolutionOperationKey != null && resolutionFingerprint != null) {
            resolutionOperations.put(
                    resolutionOperationKey,
                    new ResolutionBinding(resolutionFingerprint, loggedRun.runId()));
        }
    }

    /** Replays one {@code suspension-submit} record from JSONL. */
    synchronized void replaySuspensionSubmit(SuspensionBatch loggedBatch) {
        Objects.requireNonNull(loggedBatch, "loggedBatch");
        suspensions.put(new RunBatchKey(loggedBatch.run().runId(), loggedBatch.batchId()), loggedBatch);
    }

    /** Replays one atomic {@code run-cancel} record from JSONL. */
    synchronized void replayRunCancel(
            SessionSnapshot loggedSnapshot,
            StoredRun loggedRun,
            boolean clearCheckpoint,
            List<SuspensionBatch> loggedSuspensions,
            List<JournalEvent> loggedEvents) {
        Objects.requireNonNull(loggedSnapshot, "loggedSnapshot");
        Objects.requireNonNull(loggedRun, "loggedRun");
        if (!snapshot.key().equals(loggedSnapshot.key())
                || loggedSnapshot.version() < snapshot.version()
                || !snapshot.createdAt().equals(loggedSnapshot.createdAt())) {
            throw JaException.protocolError("Invalid session snapshot transition during run-cancel replay");
        }
        if (!snapshot.key().equals(loggedRun.sessionKey())) {
            throw JaException.protocolError("Run cancel belongs to a different session during replay");
        }
        snapshot = loggedSnapshot;
        runs.put(loggedRun.runId(), loggedRun);
        recordFenceGeneration(loggedRun);
        if (clearCheckpoint) {
            checkpoints.remove(loggedRun.runId());
        }
        for (SuspensionBatch batch : loggedSuspensions) {
            suspensions.put(new RunBatchKey(batch.run().runId(), batch.batchId()), batch);
        }
        replayJournalEvents(loggedRun.runId(), loggedEvents);
    }

    /** Advances the phase without allowing durable tool-call charges to decrease. */
    private CommitDelta applyAdvancePhase(
            StoredRun run, RunCommit.AdvancePhase c, long nextRevision, Instant now) {
        run.state().transitionTo(c.targetState());
        run.phase().transitionTo(c.targetPhase());
        verifyCheckpointRun(c.checkpoint(), run.key());
        RunAccounting accounting = c.checkpoint().accounting().withToolCallsAtLeast(run.accounting().toolCalls());
        RunCheckpoint checkpoint = advanceCheckpointRevision(
                c.checkpoint(), c.checkpoint().revision(), accounting);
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
        runs.put(updatedRun.runId(), updatedRun);
        checkpoints.put(updatedRun.runId(), checkpoint);
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                snapshot, updatedRun, checkpoint, highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result, List.of(), List.of(), false, List.of(), List.of(), events, null, null);
    }

    private CommitDelta applyCommitModelResponse(
            StoredRun run, RunCommit.CommitModelResponse c, long nextRevision, Instant now) {
        run.state().transitionTo(c.targetState());
        run.phase().transitionTo(c.nextPhase());
        RunState nextState = c.targetState() != null ? c.targetState() : run.state();
        if (nextState != run.state()) {
            run.state().transitionTo(nextState);
        }
        verifyCheckpointRun(c.checkpoint(), run.key());
        List<SessionEntry> validatedEntries = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), c.entries().entries());
        validateAttachments(c.entries().attachments(), validatedEntries);
        applyAttachments(c.entries().attachments());
        SessionSnapshot updatedSnapshot = applyEntriesAndSlot(
                validatedEntries, snapshot.activeRunId(), now);
        String firstEntryId = run.firstEntryId() != null
                ? run.firstEntryId()
                : (validatedEntries.isEmpty() ? null : validatedEntries.getFirst().id());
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
        runs.put(updatedRun.runId(), updatedRun);
        checkpoints.put(updatedRun.runId(), c.checkpoint());
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot, updatedRun, c.checkpoint(), highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                validatedEntries,
                refsOf(c.entries().attachments()),
                false,
                List.of(),
                List.of(),
                events,
                null,
                null);
    }

    private CommitDelta applyPrepareToolBatch(
            StoredRun run, RunCommit.PrepareToolBatch c, long nextRevision, Instant now) {
        verifyCheckpointRun(c.checkpoint(), run.key());
        boolean openingSuspension = c.suspension() != null;
        if (openingSuspension) {
            run.state().transitionTo(RunState.SUSPENDED);
            if (!c.suspension().run().equals(run.key())) {
                throw JaException.invalidArgument("Suspension batch runKey must match commit runKey");
            }
            if (findOpenSuspension(run.runId()).isPresent()) {
                throw JaException.suspensionConflict(
                        "Run '" + run.runId() + "' already has an open suspension batch");
            }
        } else if (c.targetState() != run.state()) {
            run.state().transitionTo(c.targetState());
        }
        List<SessionEntry> validatedEntries = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), c.entries().entries());
        validateAttachments(c.entries().attachments(), validatedEntries);
        List<ToolIntent> sortedIntents = validateIntentsForRun(run.key(), c.intents());
        RunTransitionRules.verifyPrepareToolBatch(run, c, sortedIntents);
        for (ToolIntent intent : sortedIntents) {
            if (intents.containsKey(new RunBatchKey(run.runId(), intent.batchId()))) {
                throw JaException.invalidArgument(
                        "ToolIntent batch '" + intent.batchId() + "' is already prepared for run '"
                                + run.runId() + "'");
            }
            validateExecutionKeyAvailable(intent);
        }

        applyAttachments(c.entries().attachments());
        SessionSnapshot updatedSnapshot = applyEntriesAndSlot(
                validatedEntries, snapshot.activeRunId(), now);
        Map<RunBatchKey, List<ToolIntent>> grouped = groupIntentsByBatch(sortedIntents);
        for (Map.Entry<RunBatchKey, List<ToolIntent>> group : grouped.entrySet()) {
            replaceBatchIntents(group.getKey(), group.getValue());
        }
        List<SuspensionBatch> updatedSuspensions = List.of();
        if (openingSuspension) {
            RunBatchKey suspensionKey = new RunBatchKey(run.runId(), c.suspension().batchId());
            suspensions.put(suspensionKey, c.suspension());
            updatedSuspensions = List.of(c.suspension());
        }
        String firstEntryId = run.firstEntryId() != null
                ? run.firstEntryId()
                : (validatedEntries.isEmpty() ? null : validatedEntries.getFirst().id());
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
        runs.put(updatedRun.runId(), updatedRun);
        checkpoints.put(updatedRun.runId(), c.checkpoint());
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot, updatedRun, c.checkpoint(), highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                validatedEntries,
                refsOf(c.entries().attachments()),
                false,
                sortedIntents,
                updatedSuspensions,
                events,
                null,
                null);
    }

    /**
     * Records each newly started execution attempt in durable accounting before its side effect.
     *
     * <p>The existing monotonic intent attempt number is the idempotency marker, so retrying the
     * same transition does not charge the tool twice.
     */
    private CommitDelta applyRecordToolIntentRunning(
            StoredRun run, RunCommit.RecordToolIntentRunning c, long nextRevision, Instant now) {
        RunBatchKey batchKey = new RunBatchKey(run.runId(), c.batchId());
        List<ToolIntent> batchIntents = intents.get(batchKey);
        if (batchIntents == null) {
            throw JaException.invalidArgument("Unknown tool intent batch: " + c.batchId());
        }
        int index = findIntentIndex(batchIntents, c.callIndex());
        if (index < 0) {
            throw JaException.invalidArgument(
                    "Unknown tool intent callIndex " + c.callIndex() + " in batch " + c.batchId());
        }
        ToolIntent current = batchIntents.get(index);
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
        List<ToolIntent> updatedList = new ArrayList<>(batchIntents);
        updatedList.set(index, updatedIntent);
        replaceBatchIntents(batchKey, updatedList);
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
        runs.put(updatedRun.runId(), updatedRun);
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        RunCheckpoint updatedCheckpoint = advanceCheckpointRevision(
                checkpoints.get(run.runId()), nextRevision, accounting);
        if (updatedCheckpoint != null) {
            checkpoints.put(updatedRun.runId(), updatedCheckpoint);
        }
        CommitResult result = new CommitResult(
                snapshot, updatedRun, updatedCheckpoint, highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                List.of(),
                List.of(),
                false,
                List.of(updatedIntent),
                List.of(),
                events,
                null,
                null);
    }

    private CommitDelta applyCommitToolIntentResult(
            StoredRun run, RunCommit.CommitToolIntentResult c, long nextRevision, Instant now) {
        RunBatchKey batchKey = new RunBatchKey(run.runId(), c.batchId());
        List<ToolIntent> batchIntents = intents.get(batchKey);
        if (batchIntents == null) {
            throw JaException.invalidArgument("Unknown tool intent batch: " + c.batchId());
        }
        int index = findIntentIndex(batchIntents, c.callIndex());
        if (index < 0) {
            throw JaException.invalidArgument(
                    "Unknown tool intent callIndex " + c.callIndex() + " in batch " + c.batchId());
        }
        ToolIntent current = batchIntents.get(index);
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
        List<ToolIntent> updatedList = new ArrayList<>(batchIntents);
        updatedList.set(index, updatedIntent);
        replaceBatchIntents(batchKey, updatedList);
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
        runs.put(updatedRun.runId(), updatedRun);
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        RunCheckpoint updatedCheckpoint = advanceCheckpointRevision(checkpoints.get(run.runId()), nextRevision);
        if (updatedCheckpoint != null) {
            checkpoints.put(updatedRun.runId(), updatedCheckpoint);
        }
        CommitResult result = new CommitResult(
                snapshot, updatedRun, updatedCheckpoint, highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                List.of(),
                List.of(),
                false,
                List.of(updatedIntent),
                List.of(),
                events,
                null,
                null);
    }

    /** Commits ordered tool results without allowing durable tool-call charges to decrease. */
    private CommitDelta applyCommitToolBatch(
            StoredRun run, RunCommit.CommitToolBatch c, long nextRevision, Instant now) {
        run.phase().transitionTo(c.nextPhase());
        RunState nextState = c.targetState() != null ? c.targetState() : run.state();
        if (nextState != run.state()) {
            run.state().transitionTo(nextState);
        }
        verifyCheckpointRun(c.checkpoint(), run.key());
        List<ToolIntent> sortedIntents = validateIntentsForRun(run.key(), c.intents());
        for (ToolIntent intent : sortedIntents) {
            validateExecutionKeyAvailable(intent);
        }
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
        List<SessionEntry> validatedEntries = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), c.toolResultsBatch().entries());
        validateAttachments(c.toolResultsBatch().attachments(), validatedEntries);

        List<SuspensionBatch> updatedSuspensions = new ArrayList<>();
        if (c.consumedSuspensionBatchId() != null) {
            RunBatchKey suspensionKey = new RunBatchKey(run.runId(), c.consumedSuspensionBatchId());
            SuspensionBatch suspension = suspensions.get(suspensionKey);
            if (suspension == null || suspension.state() != SuspensionState.READY) {
                throw JaException.suspensionConflict(
                        "Suspension batch '" + c.consumedSuspensionBatchId()
                                + "' must be READY before consumption");
            }
            suspension.state().transitionTo(SuspensionState.CONSUMED);
            SuspensionBatch consumed = new SuspensionBatch(
                    suspension.batchId(),
                    suspension.run(),
                    Math.addExact(suspension.revision(), 1L),
                    SuspensionState.CONSUMED,
                    suspension.items(),
                    suspension.createdAt(),
                    suspension.readyAt());
            updatedSuspensions.add(consumed);
        }

        List<ToolIntent> mergedIntents = sortedIntents;
        if (!sortedIntents.isEmpty()) {
            List<ToolIntent> existingBatch = intents.getOrDefault(
                    new RunBatchKey(run.runId(), batchId), List.of());
            Map<Integer, ToolIntent> existingByIndex = new HashMap<>(existingBatch.size());
            for (ToolIntent existing : existingBatch) {
                existingByIndex.put(existing.callIndex(), existing);
            }
            List<ToolIntent> preserved = new ArrayList<>(sortedIntents.size());
            for (ToolIntent incoming : sortedIntents) {
                preserved.add(RunTransitionRules.preserveAuthoritativeAudit(
                        existingByIndex.get(incoming.callIndex()), incoming));
            }
            mergedIntents = List.copyOf(preserved);
        }

        applyAttachments(c.toolResultsBatch().attachments());
        SessionSnapshot updatedSnapshot = applyEntriesAndSlot(
                validatedEntries, snapshot.activeRunId(), now);
        if (!mergedIntents.isEmpty()) {
            replaceBatchIntents(new RunBatchKey(run.runId(), batchId), mergedIntents);
        }
        for (SuspensionBatch consumed : updatedSuspensions) {
            suspensions.put(new RunBatchKey(run.runId(), consumed.batchId()), consumed);
        }
        RunAccounting accounting = c.accounting().withToolCallsAtLeast(run.accounting().toolCalls());
        RunCheckpoint nextCheckpoint = advanceCheckpointRevision(
                c.checkpoint(), c.checkpoint().revision(), accounting);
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
        runs.put(updatedRun.runId(), updatedRun);
        checkpoints.put(updatedRun.runId(), nextCheckpoint);
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot, updatedRun, nextCheckpoint, highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                validatedEntries,
                refsOf(c.toolResultsBatch().attachments()),
                false,
                mergedIntents,
                updatedSuspensions,
                events,
                null,
                null);
    }

    /** Preserves existing durable tool-call charges while applying an operator resolution. */
    private CommitDelta applyResolveUnknownOutcome(
            StoredRun run, RunCommit.ResolveUnknownOutcome c, long nextRevision, Instant now) {
        OutcomeResolutionRequest resolution = c.resolution();
        if (!resolution.run().equals(run.key())) {
            throw JaException.invalidArgument("OutcomeResolutionRequest runKey must match commit runKey");
        }
        if (!c.updatedIntent().run().equals(run.key())) {
            throw JaException.invalidArgument("updatedIntent runKey must match commit runKey");
        }
        verifyCheckpointRun(c.checkpoint(), run.key());
        run.state().transitionTo(c.targetState());
        run.phase().transitionTo(c.nextPhase());

        String resolutionFingerprint = resolutionFingerprint(resolution);
        RunBatchKey batchKey = new RunBatchKey(run.runId(), resolution.batchId());
        List<ToolIntent> batchIntents = intents.get(batchKey);
        if (batchIntents == null) {
            throw JaException.invalidArgument("Unknown tool intent batch: " + resolution.batchId());
        }
        int index = findIntentIndex(batchIntents, resolution.callIndex());
        if (index < 0) {
            throw JaException.invalidArgument(
                    "Unknown tool intent callIndex " + resolution.callIndex()
                            + " in batch " + resolution.batchId());
        }
        ToolIntent current = batchIntents.get(index);
        RunTransitionRules.verifyResolveUnknownOutcome(run, current, c);
        current.state().transitionTo(c.updatedIntent().state());
        validateExecutionKeyAvailable(c.updatedIntent());

        List<ToolIntent> updatedList = new ArrayList<>(batchIntents);
        updatedList.set(index, c.updatedIntent());
        RunTransitionRules.verifyNoRemainingOutcomeUnknownForResume(run, updatedList, c.targetState());
        replaceBatchIntents(batchKey, updatedList);
        resolutionOperations.put(
                resolution.operationKey(), new ResolutionBinding(resolutionFingerprint, run.runId()));

        boolean terminal = c.targetState().isTerminal();
        List<SuspensionBatch> cancelledSuspensions = List.of();
        if (terminal) {
            cancelledSuspensions = cancelOpenSuspensions(run.key(), resolution.actor(), now);
        }
        // Always release the fence on manual resolution so the next worker must claim a fresh
        // monotonically fenced lease instead of inheriting an operator placeholder or stale lease.
        ExecutionFence nextFence = null;
        String errorCode = terminal ? JaErrorCode.RUN_OUTCOME_UNKNOWN.code() : run.errorCode();
        String errorMessage = terminal ? resolution.reason() : run.errorMessage();
        Instant completedAt = terminal ? now : run.completedAt();
        RunAccounting accounting = c.checkpoint().accounting().withToolCallsAtLeast(run.accounting().toolCalls());
        RunCheckpoint resolvedCheckpoint = advanceCheckpointRevision(
                c.checkpoint(), c.checkpoint().revision(), accounting);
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
        runs.put(updatedRun.runId(), updatedRun);

        SessionSnapshot updatedSnapshot = snapshot;
        RunCheckpoint nextCheckpoint = resolvedCheckpoint;
        boolean clearCheckpoint = false;
        if (terminal) {
            checkpoints.remove(run.runId());
            nextCheckpoint = null;
            clearCheckpoint = true;
            if (run.runId().equals(snapshot.activeRunId())) {
                updatedSnapshot = new SessionSnapshot(
                        snapshot.key(),
                        Math.addExact(snapshot.version(), 1L),
                        snapshot.tipEntryId(),
                        null,
                        snapshot.title(),
                        snapshot.metadata(),
                        snapshot.createdAt(),
                        now,
                        snapshot.archivedAt());
                snapshot = updatedSnapshot;
            }
        } else {
            checkpoints.put(updatedRun.runId(), resolvedCheckpoint);
        }
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot, updatedRun, nextCheckpoint, highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                List.of(),
                List.of(),
                clearCheckpoint,
                List.of(c.updatedIntent()),
                cancelledSuspensions,
                events,
                resolution.operationKey(),
                resolutionFingerprint);
    }

    private CommitDelta applyCommitCompaction(
            StoredRun run, RunCommit.CommitCompaction c, long nextRevision, Instant now) {
        verifyCheckpointRun(c.checkpoint(), run.key());
        List<SessionEntry> validatedEntries = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), c.compactionEntry().entries());
        validateAttachments(c.compactionEntry().attachments(), validatedEntries);
        applyAttachments(c.compactionEntry().attachments());
        SessionSnapshot updatedSnapshot = applyEntriesAndSlot(
                validatedEntries, snapshot.activeRunId(), now);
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
        runs.put(updatedRun.runId(), updatedRun);
        checkpoints.put(updatedRun.runId(), c.checkpoint());
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot, updatedRun, c.checkpoint(), highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                validatedEntries,
                refsOf(c.compactionEntry().attachments()),
                false,
                List.of(),
                List.of(),
                events,
                null,
                null);
    }

    /** Finishes a run while preserving tool calls charged by prior durable intent transitions. */
    private CommitDelta applyFinishRun(
            StoredRun run, RunCommit.FinishRun c, long nextRevision, Instant now) {
        StoredRun requested = c.terminalRun();
        if (!requested.state().isTerminal()) {
            throw JaException.invalidArgument("FinishRun requires a terminal target run state");
        }
        run.state().transitionTo(requested.state());
        RunCheckpoint activeCheckpoint = checkpoints.get(run.runId());
        if (activeCheckpoint != null && activeCheckpoint.batchId() != null) {
            RunTransitionRules.verifyNoUnresolvedInFlightIntents(
                    run,
                    activeCheckpoint,
                    intents.get(new RunBatchKey(run.runId(), activeCheckpoint.batchId())));
        }
        List<SessionEntry> validatedEntries = validateEntries(
                snapshot.version(), snapshot.tipEntryId(), c.finalBatch().entries());
        validateAttachments(c.finalBatch().attachments(), validatedEntries);
        applyAttachments(c.finalBatch().attachments());

        List<SuspensionBatch> cancelledSuspensions = cancelOpenSuspensions(run.key(), null, now);

        String nextActiveRunId = run.runId().equals(snapshot.activeRunId())
                ? null
                : snapshot.activeRunId();
        SessionSnapshot updatedSnapshot = applyEntriesAndSlot(validatedEntries, nextActiveRunId, now);
        String firstEntryId = run.firstEntryId() != null
                ? run.firstEntryId()
                : (requested.firstEntryId() != null
                        ? requested.firstEntryId()
                        : (validatedEntries.isEmpty() ? null : validatedEntries.getFirst().id()));
        String finalEntryId = requested.finalEntryId() != null
                ? requested.finalEntryId()
                : (validatedEntries.isEmpty() ? run.finalEntryId() : validatedEntries.getLast().id());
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
                RunTransitionRules.preserveCancellation(run.cancellation(), requested.cancellation()));
        runs.put(terminalRun.runId(), terminalRun);
        checkpoints.remove(run.runId());
        List<JournalEvent> events = appendJournalDrafts(run.key(), c.events(), now);
        CommitResult result = new CommitResult(
                updatedSnapshot, terminalRun, null, highWatermark(run.runId()), events, false);
        return new CommitDelta(
                result,
                validatedEntries,
                refsOf(c.finalBatch().attachments()),
                true,
                List.of(),
                cancelledSuspensions,
                events,
                null,
                null);
    }

    /** Validates an append batch without mutating state. */
    private List<SessionEntry> validateEntries(
            long expectedVersion, String expectedTipEntryId, List<SessionEntry> newEntries) {
        Objects.requireNonNull(newEntries, "newEntries");
        verifyVersion(expectedVersion);
        verifyTip(expectedTipEntryId);
        if (newEntries.isEmpty()) {
            return List.of();
        }
        List<SessionEntry> validated = new ArrayList<>(newEntries.size());
        Set<String> seenIds = new HashSet<>();
        String expectedParent = expectedTipEntryId;
        long nextRevision = expectedVersion;
        for (SessionEntry entry : newEntries) {
            Objects.requireNonNull(entry, "entry");
            if (!snapshot.sessionId().equals(entry.sessionId())) {
                throw JaException.invalidArgument("Entry belongs to a different session: " + entry.id());
            }
            if (entriesById.containsKey(entry.id()) || !seenIds.add(entry.id())) {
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

    /** Validates attachments against existing metadata and message entry references. */
    private void validateAttachments(
            List<StoredAttachment> attachments, List<SessionEntry> batchEntries) {
        Map<String, AttachmentRef> batchRefs = new LinkedHashMap<>();
        for (StoredAttachment attachment : attachments) {
            Objects.requireNonNull(attachment, "attachment");
            AttachmentRef ref = attachment.reference();
            AttachmentRef existing = attachmentRefs.get(ref.attachmentId());
            if (existing != null && !existing.equals(ref)) {
                throw JaException.invalidAttachment(
                        "Conflicting attachment metadata for id: " + ref.attachmentId());
            }
            AttachmentRef duplicate = batchRefs.putIfAbsent(ref.attachmentId(), ref);
            if (duplicate != null && !duplicate.equals(ref)) {
                throw JaException.invalidAttachment(
                        "Duplicate conflicting attachment id in batch: " + ref.attachmentId());
            }
        }
        for (SessionEntry entry : batchEntries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            for (AttachmentRef ref : MessageCodec.extractAttachmentRefs(entry.payload())) {
                AttachmentRef known = batchRefs.getOrDefault(
                        ref.attachmentId(), attachmentRefs.get(ref.attachmentId()));
                if (known == null) {
                    throw JaException.invalidAttachment(
                            "Entry '" + entry.id() + "' references unknown attachment: "
                                    + ref.attachmentId());
                }
                if (!known.equals(ref)) {
                    throw JaException.invalidAttachment(
                            "Entry '" + entry.id() + "' attachment reference mismatches stored metadata: "
                                    + ref.attachmentId());
                }
            }
        }
    }

    /** Stores validated attachment metadata and defensive binary copies in memory. */
    private void applyAttachments(List<StoredAttachment> attachments) {
        for (StoredAttachment attachment : attachments) {
            AttachmentRef ref = attachment.reference();
            attachmentRefs.putIfAbsent(ref.attachmentId(), ref);
            attachmentContents.putIfAbsent(ref.attachmentId(), new StoredAttachment(ref, attachment.content()));
        }
    }

    /** Registers attachment metadata references during JSONL replay without loading binary files. */
    private void registerReplayAttachments(List<AttachmentRef> refs) {
        for (AttachmentRef ref : refs) {
            AttachmentRef existing = attachmentRefs.putIfAbsent(ref.attachmentId(), ref);
            if (existing != null && !existing.equals(ref)) {
                throw JaException.protocolError(
                        "Conflicting attachment reference during replay: " + ref.attachmentId());
            }
        }
    }

    /**
     * Appends already-validated entries and updates {@code activeRunId}; increments version by one
     * when {@code entries} is empty but {@code activeRunId} changed so CAS callers observe slot flips.
     */
    private SessionSnapshot applyEntriesAndSlot(
            List<SessionEntry> validatedEntries, String nextActiveRunId, Instant updatedAt) {
        boolean slotChanged = !Objects.equals(snapshot.activeRunId(), nextActiveRunId);
        if (validatedEntries.isEmpty() && !slotChanged) {
            return snapshot;
        }
        for (SessionEntry entry : validatedEntries) {
            entries.add(entry);
            entriesById.put(entry.id(), entry);
        }
        long nextVersion = validatedEntries.isEmpty()
                ? Math.addExact(snapshot.version(), 1L)
                : validatedEntries.getLast().revision();
        String nextTip = validatedEntries.isEmpty()
                ? snapshot.tipEntryId()
                : validatedEntries.getLast().id();
        snapshot = new SessionSnapshot(
                snapshot.key(),
                nextVersion,
                nextTip,
                nextActiveRunId,
                snapshot.title(),
                snapshot.metadata(),
                snapshot.createdAt(),
                updatedAt.truncatedTo(ChronoUnit.MILLIS),
                snapshot.archivedAt());
        return snapshot;
    }

    /** Appends journal drafts assigning strictly monotonic 1-based cursors per run. */
    private List<JournalEvent> appendJournalDrafts(
            RunKey runKey, List<JournalEventDraft> drafts, Instant createdAt) {
        if (drafts.isEmpty()) {
            return List.of();
        }
        List<JournalEvent> runJournal = journal.computeIfAbsent(runKey.runId(), ignored -> new ArrayList<>());
        long cursor = runJournal.isEmpty() ? 0L : runJournal.getLast().cursor();
        List<JournalEvent> appended = new ArrayList<>(drafts.size());
        for (JournalEventDraft draft : drafts) {
            cursor = Math.addExact(cursor, 1L);
            JournalEvent event = new JournalEvent(
                    runKey, cursor, draft.eventType(), draft.entryId(), draft.payload(), createdAt);
            runJournal.add(event);
            appended.add(event);
        }
        return List.copyOf(appended);
    }

    /** Replays persisted journal events verifying strictly monotonic cursors. */
    private void replayJournalEvents(String runId, List<JournalEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        List<JournalEvent> runJournal = journal.computeIfAbsent(runId, ignored -> new ArrayList<>());
        long lastCursor = runJournal.isEmpty() ? 0L : runJournal.getLast().cursor();
        for (JournalEvent event : events) {
            if (event.cursor() <= lastCursor) {
                throw JaException.protocolError(
                        "Non-monotonic journal cursor " + event.cursor() + " for run " + runId);
            }
            runJournal.add(event);
            lastCursor = event.cursor();
        }
    }

    /** Tracks the highest observed fence generation per run so re-claims stay strictly monotonic. */
    private void recordFenceGeneration(StoredRun run) {
        if (run != null && run.fence() != null) {
            lastFenceGeneration.merge(run.runId(), run.fence().generation(), Math::max);
        }
    }

    /** Computes the canonical idempotency fingerprint for an operator outcome resolution. */
    private static String resolutionFingerprint(OutcomeResolutionRequest resolution) {
        return RunTransitionRules.resolutionFingerprint(resolution);
    }

    /** Advances a stored checkpoint revision while preserving its existing accounting snapshot. */
    private static RunCheckpoint advanceCheckpointRevision(RunCheckpoint current, long nextRevision) {
        return advanceCheckpointRevision(
                current, nextRevision, current == null ? null : current.accounting());
    }

    /**
     * Advances a checkpoint revision and aligns accounting with the transaction's durable run row.
     *
     * <p>Keeping these values equal lets recovery initialize its budget tracker from the exact
     * charges committed alongside a tool-intent transition.
     */
    private static RunCheckpoint advanceCheckpointRevision(
            RunCheckpoint current, long nextRevision, RunAccounting accounting) {
        if (current == null) {
            return null;
        }
        return new RunCheckpoint(
                current.key(),
                nextRevision,
                current.phase(),
                current.turnIndex(),
                current.expectedTipEntryId(),
                current.assistantEntryId(),
                current.batchId(),
                current.profile(),
                current.turn(),
                accounting,
                current.output(),
                current.queues());
    }

    /** Merges partial intent updates by {@code callIndex} so single-intent commits preserve siblings. */
    private void mergeBatchIntents(RunBatchKey batchKey, List<ToolIntent> updates) {
        List<ToolIntent> existing = intents.get(batchKey);
        List<ToolIntent> merged = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
        for (ToolIntent update : updates) {
            int index = findIntentIndex(merged, update.callIndex());
            if (index >= 0) {
                merged.set(index, update);
            } else {
                merged.add(update);
            }
        }
        replaceBatchIntents(batchKey, merged);
    }

    private void replaceBatchIntents(RunBatchKey batchKey, List<ToolIntent> updated) {
        List<ToolIntent> sorted = new ArrayList<>(updated);
        sorted.sort(Comparator.comparingInt(ToolIntent::callIndex));
        for (ToolIntent intent : sorted) {
            String owner = intentOwnerId(intent);
            String existingOwner = executionKeyOwners.putIfAbsent(intent.executionKey(), owner);
            if (existingOwner != null && !existingOwner.equals(owner)) {
                throw JaException.invalidArgument(
                        "Duplicate tool intent executionKey: " + intent.executionKey());
            }
        }
        intents.put(batchKey, List.copyOf(sorted));
    }

    private void validateExecutionKeyAvailable(ToolIntent intent) {
        String existingOwner = executionKeyOwners.get(intent.executionKey());
        String candidateOwner = intentOwnerId(intent);
        if (existingOwner != null && !existingOwner.equals(candidateOwner)) {
            throw JaException.invalidArgument(
                    "Duplicate tool intent executionKey: " + intent.executionKey());
        }
    }

    private static String intentOwnerId(ToolIntent intent) {
        return intent.run().runId() + ":" + intent.batchId() + ":" + intent.callIndex();
    }

    private static List<ToolIntent> validateIntentsForRun(RunKey runKey, List<ToolIntent> raw) {
        return RunTransitionRules.validateIntentsForRun(runKey, raw);
    }

    private static Map<RunBatchKey, List<ToolIntent>> groupIntentsByBatch(List<ToolIntent> sorted) {
        Map<RunBatchKey, List<ToolIntent>> grouped = new LinkedHashMap<>();
        for (ToolIntent intent : sorted) {
            grouped.computeIfAbsent(
                    new RunBatchKey(intent.run().runId(), intent.batchId()),
                    ignored -> new ArrayList<>())
                    .add(intent);
        }
        return grouped;
    }

    private static int findIntentIndex(List<ToolIntent> list, int callIndex) {
        for (int index = 0; index < list.size(); index++) {
            if (list.get(index).callIndex() == callIndex) {
                return index;
            }
        }
        return -1;
    }

    private boolean isClaimable(StoredRun run, Instant now) {
        if (run.state().isTerminal() || run.state() == RunState.OUTCOME_UNKNOWN) {
            return false;
        }
        if (run.fence() != null && !run.fence().isExpiredAt(now)) {
            return false;
        }
        if (run.state() == RunState.SUSPENDED) {
            return hasClaimableSuspension(run.runId());
        }
        return run.state() == RunState.ACCEPTED
                || run.state() == RunState.RUNNING
                || run.state() == RunState.CANCEL_REQUESTED;
    }

    private boolean isRecoverable(StoredRun run, Instant now) {
        return isClaimable(run, now);
    }

    /**
     * Returns whether a suspended run has at least one {@code READY} or {@code CANCELLED} batch
     * and no remaining {@code OPEN} batch so cancellation can wake a run without letting historical
     * cancelled batches bypass an active wait.
     */
    private boolean hasClaimableSuspension(String runId) {
        boolean claimable = false;
        for (SuspensionBatch batch : suspensions.values()) {
            if (!batch.run().runId().equals(runId)) {
                continue;
            }
            if (batch.state() == SuspensionState.OPEN) {
                return false;
            }
            if (batch.state() == SuspensionState.READY
                    || batch.state() == SuspensionState.CANCELLED) {
                claimable = true;
            }
        }
        return claimable;
    }

    /** Cancels all non-terminal ({@code OPEN} or {@code READY}) suspension batches owned by {@code runKey}. */
    private List<SuspensionBatch> cancelOpenSuspensions(RunKey runKey, String actor, Instant now) {
        List<SuspensionBatch> cancelled = new ArrayList<>();
        for (Map.Entry<RunBatchKey, SuspensionBatch> entry : suspensions.entrySet()) {
            SuspensionBatch batch = entry.getValue();
            if (batch.run().equals(runKey) && !batch.state().isTerminal()) {
                SuspensionBatch updated = cancelBatch(batch, actor, now);
                entry.setValue(updated);
                cancelled.add(updated);
            }
        }
        return cancelled.isEmpty() ? List.of() : List.copyOf(cancelled);
    }

    /** Builds a {@code CANCELLED} copy of {@code batch}, cancelling all {@code PENDING} items. */
    private static SuspensionBatch cancelBatch(SuspensionBatch batch, String actor, Instant now) {
        List<SuspensionItem> cancelledItems = new ArrayList<>(batch.items().size());
        for (SuspensionItem item : batch.items()) {
            if (item.state() == ItemState.PENDING) {
                cancelledItems.add(new SuspensionItem(
                        item.itemId(),
                        item.ordinal(),
                        item.intentId(),
                        item.request(),
                        item.expiresAt(),
                        ItemState.CANCELLED,
                        item.answer(),
                        actor != null && !actor.isBlank() ? actor : item.actor(),
                        item.operationKey(),
                        now));
            } else {
                cancelledItems.add(item);
            }
        }
        return new SuspensionBatch(
                batch.batchId(),
                batch.run(),
                Math.addExact(batch.revision(), 1L),
                SuspensionState.CANCELLED,
                cancelledItems,
                batch.createdAt(),
                batch.readyAt());
    }

    private void ensureNotBusyForHeaderMutation() {
        if (snapshot.activeRunId() != null) {
            throw new SessionBusyException(snapshot.sessionId());
        }
        for (SuspensionBatch batch : suspensions.values()) {
            if (!batch.state().isTerminal()) {
                throw new SessionBusyException(snapshot.sessionId());
            }
        }
    }

    private void verifyVersion(long expectedVersion) {
        RunTransitionRules.verifyVersion(snapshot, expectedVersion);
    }

    private void verifyTip(String expectedTipEntryId) {
        RunTransitionRules.verifyTip(snapshot, expectedTipEntryId);
    }

    private static void verifyCheckpointRun(RunCheckpoint checkpoint, RunKey runKey) {
        RunTransitionRules.verifyCheckpointRun(checkpoint, runKey);
    }

    private static int indexOfEntry(List<SessionEntry> path, String entryId, int beforeIndex) {
        for (int index = 0; index < beforeIndex; index++) {
            if (path.get(index).id().equals(entryId)) {
                return index;
            }
        }
        return -1;
    }

    private static StoredRun copyRun(
            StoredRun base,
            RunState state,
            ExecutionPhase phase,
            long revision,
            ExecutionFence fence,
            String firstEntryId,
            String finalEntryId,
            io.github.kongweiguang.ja.agent.governance.RunAccounting accounting,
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

    private static List<AttachmentRef> refsOf(List<StoredAttachment> attachments) {
        if (attachments.isEmpty()) {
            return List.of();
        }
        return attachments.stream().map(StoredAttachment::reference).toList();
    }

    private static byte[] decodeBase64(String base64Data) {
        try {
            return Base64.getDecoder().decode(Objects.requireNonNull(base64Data, "base64Data"));
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment("Invalid base64 attachment payload", error);
        }
    }

    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }

    private Instant nowMillis() {
        return nowMillis(clock);
    }

    private static Instant nowMillis(Clock clock) {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    /** Composite key isolating tool-intent and suspension batches per run inside one session. */
    private record RunBatchKey(String runId, String batchId) {
    }

    /** Stored idempotency binding pairing a request fingerprint with its run identity. */
    record OperationBinding(String requestFingerprint, String runId) {
    }

    /** Stored idempotency binding for outcome-resolution submissions. */
    private record ResolutionBinding(String fingerprint, String runId) {
    }

    /** Renewal outcome pairing the public {@link RenewResult} with the updated run for JSONL logging. */
    record RenewOutcome(RenewResult result, StoredRun updatedRun) {
        static RenewOutcome lost() {
            return new RenewOutcome(RenewResult.fenceLost(), null);
        }
    }

    /** Delta emitted by {@link #requestCancel(CancelRequest)} for atomic JSONL persistence. */
    record CancelDelta(
            CancelResult result,
            boolean persisted,
            SessionSnapshot snapshot,
            StoredRun run,
            boolean clearCheckpoint,
            List<SuspensionBatch> suspensions,
            List<JournalEvent> journalEvents) {
    }

    /** Delta emitted by {@link #start(StartRunCommand)} for durable JSONL persistence. */
    record StartDelta(
            CommitResult result,
            List<SessionEntry> entries,
            List<AttachmentRef> attachmentRefs,
            List<JournalEvent> journalEvents) {
    }

    /** Delta emitted by {@link #commit(RunCommit)} for durable JSONL persistence. */
    record CommitDelta(
            CommitResult result,
            List<SessionEntry> entries,
            List<AttachmentRef> attachmentRefs,
            boolean clearCheckpoint,
            List<ToolIntent> intents,
            List<SuspensionBatch> suspensions,
            List<JournalEvent> journalEvents,
            String resolutionOperationKey,
            String resolutionFingerprint) {
    }

    /** Prepared child session state and initial persisted artifacts. */
    record ChildBuildResult(
            SessionState state,
            List<SessionEntry> entries,
            List<JournalEvent> journalEvents) {
    }

    /** Prepared seeded session state with entries and derived attachments. */
    record SeededBuildResult(
            SessionState state,
            List<SessionEntry> entries,
            List<StoredAttachment> attachments) {
    }
}
