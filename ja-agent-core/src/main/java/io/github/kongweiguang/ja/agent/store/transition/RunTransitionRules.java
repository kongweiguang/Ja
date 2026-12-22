/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.transition;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Shared pure transition invariants reused by Memory, JSONL, and JDBC {@code AgentStore}
 * implementations so optimistic-lock, tip, checkpoint, fence, resolution, and tool-intent
 * validation never drift.
 *
 * @author kongweiguang
 */
public final class RunTransitionRules {
    /** Reserved prefix isolating outcome-resolution idempotency keys from run-start keys. */
    public static final String RESOLUTION_OPERATION_PREFIX = "__ja_res__:";

    private static final Comparator<ToolIntent> INTENT_ORDER =
            Comparator.comparing(ToolIntent::batchId).thenComparingInt(ToolIntent::callIndex);

    /** Prevents instantiation of this stateless rule holder. */
    private RunTransitionRules() {
    }

    /** Verifies the session header matches the caller's expected optimistic-lock version. */
    public static void verifyVersion(SessionSnapshot session, long expectedVersion) {
        Objects.requireNonNull(session, "session");
        if (expectedVersion != session.version()) {
            throw new SessionConflictException(
                    session.sessionId(), expectedVersion, session.version());
        }
    }

    /** Verifies the session's active tip entry matches the caller's expected tip. */
    public static void verifyTip(SessionSnapshot session, String expectedTipEntryId) {
        Objects.requireNonNull(session, "session");
        if (!Objects.equals(expectedTipEntryId, session.tipEntryId())) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Session tip conflict: expected '" + expectedTipEntryId
                            + "' but actual is '" + session.tipEntryId() + "'");
        }
    }

    /**
     * Verifies the persisted run holds an active, unexpired execution lease matching the commit
     * fence's owner and generation.
     */
    public static void verifyActiveFence(
            SessionSnapshot session, StoredRun run, ExecutionFence commitFence, Instant now) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(commitFence, "commitFence");
        Objects.requireNonNull(now, "now");
        ExecutionFence persisted = run.fence();
        if (persisted == null || !persisted.matches(commitFence.ownerId(), commitFence.generation())) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Execution fence mismatch for run '" + run.runId() + "'");
        }
        if (persisted.isExpiredAt(now)) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Execution fence expired for run '" + run.runId() + "' at " + persisted.leaseUntil());
        }
    }

    /** Verifies a committed checkpoint belongs to the exact run identified by {@code runKey}. */
    public static void verifyCheckpointRun(RunCheckpoint checkpoint, RunKey runKey) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(runKey, "runKey");
        if (!runKey.equals(checkpoint.key())) {
            throw JaException.invalidArgument("Checkpoint runKey must match commit runKey");
        }
    }

    /**
     * Validates {@link RunCommit.PrepareToolBatch} phase progression, checkpoint coherence, single
     * batch identity across all intents, and suspension-item intent references.
     */
    public static void verifyPrepareToolBatch(
            StoredRun run, RunCommit.PrepareToolBatch commit, List<ToolIntent> sortedIntents) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(commit, "commit");
        Objects.requireNonNull(sortedIntents, "sortedIntents");
        run.phase().transitionTo(commit.nextPhase());
        if (commit.checkpoint().phase() != commit.nextPhase()) {
            throw JaException.invalidArgument(
                    "PrepareToolBatch checkpoint phase " + commit.checkpoint().phase()
                            + " must match nextPhase " + commit.nextPhase());
        }
        String expectedBatchId = null;
        Set<String> intentIds = new HashSet<>(sortedIntents.size());
        for (ToolIntent intent : sortedIntents) {
            if (expectedBatchId == null) {
                expectedBatchId = intent.batchId();
            } else if (!expectedBatchId.equals(intent.batchId())) {
                throw JaException.invalidArgument(
                        "PrepareToolBatch intents must share a single batchId: expected '"
                                + expectedBatchId + "' but found '" + intent.batchId() + "'");
            }
            intentIds.add(intent.intentId());
        }
        if (expectedBatchId != null && !expectedBatchId.equals(commit.checkpoint().batchId())) {
            throw JaException.invalidArgument(
                    "PrepareToolBatch checkpoint batchId '" + commit.checkpoint().batchId()
                            + "' must match intents batchId '" + expectedBatchId + "'");
        }
        if (commit.suspension() != null) {
            String suspensionBatchId = commit.suspension().batchId();
            if (expectedBatchId != null && !expectedBatchId.equals(suspensionBatchId)) {
                throw JaException.invalidArgument(
                        "PrepareToolBatch suspension batchId '" + suspensionBatchId
                                + "' must match intents batchId '" + expectedBatchId + "'");
            }
            if (commit.checkpoint().batchId() != null
                    && !suspensionBatchId.equals(commit.checkpoint().batchId())) {
                throw JaException.invalidArgument(
                        "PrepareToolBatch checkpoint batchId '" + commit.checkpoint().batchId()
                                + "' must match suspension batchId '" + suspensionBatchId + "'");
            }
            for (SuspensionItem item : commit.suspension().items()) {
                if (item.intentId() != null && !intentIds.contains(item.intentId())) {
                    throw JaException.invalidArgument(
                            "Suspension item '" + item.itemId() + "' references missing intentId '"
                                    + item.intentId() + "'");
                }
            }
        }
    }

    /**
     * Guards {@link RunCommit.FinishRun} from deleting checkpoints and closing a run while its
     * active batch still holds an unresolved {@code OUTCOME_UNKNOWN} or non-{@code SAFE}
     * {@code RUNNING} intent.
     */
    public static void verifyNoUnresolvedInFlightIntents(
            StoredRun run, RunCheckpoint checkpoint, List<ToolIntent> activeBatchIntents) {
        Objects.requireNonNull(run, "run");
        if (checkpoint == null || checkpoint.batchId() == null || activeBatchIntents == null) {
            return;
        }
        for (ToolIntent intent : activeBatchIntents) {
            if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN
                    || (intent.state() == ToolIntentState.RUNNING
                            && intent.replayPolicy() != ReplayPolicy.SAFE)) {
                throw JaException.runOutcomeUnknown(
                        "Cannot finish run '" + run.runId()
                                + "' while intent '" + intent.intentId()
                                + "' is still " + intent.state()
                                + " (replayPolicy=" + intent.replayPolicy() + ")");
            }
        }
    }

    /**
     * Enforces that manual outcome resolution applies strictly when both the run and target tool
     * intent are in {@code OUTCOME_UNKNOWN}.
     */
    public static void verifyResolveUnknownOutcome(
            StoredRun run, ToolIntent current, RunCommit.ResolveUnknownOutcome commit) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(commit, "commit");
        if (run.state() != RunState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "Run '" + run.runId() + "' is not in OUTCOME_UNKNOWN state (actual: "
                            + run.state() + ")");
        }
        if (current.state() != ToolIntentState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "ToolIntent '" + current.intentId()
                            + "' is not in OUTCOME_UNKNOWN state (actual: " + current.state() + ")");
        }
    }

    /**
     * Computes a canonical SHA-256 fingerprint over every semantic field of an operator outcome
     * resolution so idempotent retries match and altered payloads (including {@code reason} or
     * {@code confirmedResult}) conflict cleanly.
     */
    public static String resolutionFingerprint(OutcomeResolutionRequest resolution) {
        Objects.requireNonNull(resolution, "resolution");
        StringBuilder canonical = new StringBuilder(128);
        appendLengthPrefixed(canonical, resolution.batchId());
        appendLengthPrefixed(canonical, Integer.toString(resolution.callIndex()));
        appendLengthPrefixed(canonical, resolution.disposition().name());
        appendLengthPrefixed(canonical, resolution.actor());
        appendLengthPrefixed(canonical, resolution.reason());
        ToolResult confirmed = resolution.confirmedResult();
        if (confirmed == null) {
            canonical.append("null;");
        } else {
            canonical.append("res;");
            appendLengthPrefixed(canonical, confirmed.text());
            canonical.append(confirmed.isError()).append(';');
            canonical.append(confirmed.terminate()).append(';');
            if (confirmed.details() == null) {
                canonical.append("null;");
            } else {
                appendCanonicalJson(canonical, confirmed.details());
                canonical.append(';');
            }
        }
        return sha256Hex(canonical.toString());
    }

    /**
     * Preserves store-authoritative fencing generation and manual-resolution provenance when
     * {@code CommitToolBatch} writes an executor's intent snapshot over an existing row.
     */
    public static ToolIntent preserveAuthoritativeAudit(ToolIntent existing, ToolIntent incoming) {
        Objects.requireNonNull(incoming, "incoming");
        if (existing == null) {
            return incoming;
        }
        long generation = Math.max(existing.generation(), incoming.generation());
        String resolutionActor = existing.resolutionActor() != null
                ? existing.resolutionActor()
                : incoming.resolutionActor();
        String resolutionReason = existing.resolutionReason() != null
                ? existing.resolutionReason()
                : incoming.resolutionReason();
        if (generation == incoming.generation()
                && Objects.equals(resolutionActor, incoming.resolutionActor())
                && Objects.equals(resolutionReason, incoming.resolutionReason())) {
            return incoming;
        }
        return new ToolIntent(
                incoming.run(),
                incoming.batchId(),
                incoming.callIndex(),
                incoming.toolCallId(),
                incoming.toolName(),
                incoming.arguments(),
                incoming.toolFingerprint(),
                incoming.replayPolicy(),
                incoming.executionKey(),
                incoming.state(),
                incoming.attempt(),
                generation,
                incoming.result(),
                resolutionActor,
                resolutionReason,
                incoming.updatedAt());
    }

    /**
     * Validates that every intent belongs to {@code runKey} with unique {@code intentId} and
     * {@code executionKey}, returning a deterministically ordered immutable copy.
     */
    public static List<ToolIntent> validateIntentsForRun(RunKey runKey, List<ToolIntent> raw) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(raw, "intents");
        List<ToolIntent> sorted = new ArrayList<>(raw.size());
        Set<String> seenPositions = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        for (ToolIntent intent : raw) {
            Objects.requireNonNull(intent, "intent");
            if (!runKey.equals(intent.run())) {
                throw JaException.invalidArgument("ToolIntent runKey must match commit runKey");
            }
            if (!seenPositions.add(intent.intentId())) {
                throw JaException.invalidArgument("Duplicate ToolIntent position: " + intent.intentId());
            }
            if (!seenKeys.add(intent.executionKey())) {
                throw JaException.invalidArgument(
                        "Duplicate ToolIntent executionKey in commit: " + intent.executionKey());
            }
            sorted.add(intent);
        }
        sorted.sort(INTENT_ORDER);
        return List.copyOf(sorted);
    }

    /** Appends a length-prefixed string token to avoid delimiter collision in canonical hashes. */
    private static void appendLengthPrefixed(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value).append(';');
    }

    /** Emits JSON canonically with sorted object keys so map order never affects hash equality. */
    private static void appendCanonicalJson(StringBuilder out, JsonValue value) {
        if (value instanceof JsonNull) {
            out.append("null");
        } else if (value instanceof JsonBoolean b) {
            out.append(b.value());
        } else if (value instanceof JsonNumber n) {
            out.append("n:").append(n.value());
        } else if (value instanceof JsonString s) {
            out.append("s:");
            appendLengthPrefixed(out, s.value());
        } else if (value instanceof JsonArray array) {
            out.append('[');
            for (JsonValue item : array.values()) {
                appendCanonicalJson(out, item);
                out.append(',');
            }
            out.append(']');
        } else if (value instanceof JsonObject object) {
            out.append('{');
            TreeMap<String, JsonValue> sorted = new TreeMap<>(object.fields());
            sorted.forEach((key, item) -> {
                appendLengthPrefixed(out, key);
                appendCanonicalJson(out, item);
                out.append(',');
            });
            out.append('}');
        } else {
            appendLengthPrefixed(out, value.toString());
        }
    }

    /** Computes a lowercase hexadecimal SHA-256 digest of UTF-8 text. */
    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }
}
