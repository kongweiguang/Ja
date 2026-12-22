/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionKind;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Assertions;

/**
 * Concise test driver for unified {@link SuspensionBatch} approval and interactive user-input
 * lifecycles on an {@link AgentSession}.
 *
 * <p>Tracks optimistic batch revisions across multi-item submissions and generates distinct
 * idempotent operation keys per action so tests focus on domain assertions instead of CAS plumbing.
 *
 * @author kongweiguang
 */
public final class ApprovalScenario {
    private static final long POLL_INTERVAL_MILLIS = 5L;

    private final AgentSession session;
    private final AtomicLong operationSequence = new AtomicLong();

    /** Creates a scenario driver bound to {@code session}. */
    public ApprovalScenario(AgentSession session) {
        this.session = Objects.requireNonNull(session, "session");
    }

    /** Factory alias matching fluent testkit style. */
    public static ApprovalScenario of(AgentSession session) {
        return new ApprovalScenario(session);
    }

    /**
     * Polls until {@code runId} exposes an open {@link SuspensionBatch}, failing with diagnostic
     * run state if {@code timeout} expires first.
     */
    public SuspensionBatch awaitSuspended(String runId, Duration timeout) {
        requireNonBlank(runId, "runId");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout cannot be negative: " + timeout);
        }
        long deadlineNanos = System.nanoTime() + nanosSaturated(timeout);
        while (true) {
            Optional<SuspensionBatch> open = session.openSuspension(runId);
            if (open.isPresent()) {
                return open.get();
            }
            if (System.nanoTime() >= deadlineNanos) {
                String state = session.findRun(runId)
                        .map(run -> run.state().name())
                        .orElse("MISSING");
                return Assertions.fail(
                        "Timed out after " + timeout + " waiting for run '" + runId
                                + "' to suspend (last state=" + state + ")");
            }
            try {
                Thread.sleep(POLL_INTERVAL_MILLIS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return Assertions.fail(
                        "Interrupted while waiting for run '" + runId + "' to suspend", error);
            }
        }
    }

    /** Approves every unresolved approval item in the run's open batch using the latest revision. */
    public SuspensionBatch approveAll(String runId, String actor) {
        return approveAll(runId, actor, "approved");
    }

    /** Approves every unresolved approval item in the run's open batch with an explicit reason. */
    public SuspensionBatch approveAll(String runId, String actor, String reason) {
        return decideAllApprovals(runId, actor, true, reason);
    }

    /** Denies every unresolved approval item in the run's open batch with an explicit reason. */
    public SuspensionBatch denyAll(String runId, String actor, String reason) {
        return decideAllApprovals(runId, actor, false, reason);
    }

    /**
     * Submits typed form values to the first unresolved {@link SuspensionKind#USER_INPUT} item in
     * the run's open suspension batch.
     */
    public SuspensionBatch submitInput(String runId, JsonObject values, String actor) {
        requireNonBlank(runId, "runId");
        Objects.requireNonNull(values, "values");
        requireNonBlank(actor, "actor");
        SuspensionBatch batch = requireOpenBatch(runId);
        SuspensionItem target = batch.items().stream()
                .filter(item -> !item.isResolved() && item.kind() == SuspensionKind.USER_INPUT)
                .findFirst()
                .orElseGet(() -> Assertions.fail(
                        "No pending USER_INPUT item found in suspension batch '"
                                + batch.batchId() + "' for run '" + runId + "'"));
        return session.submitSuspension(
                        runId,
                        batch.batchId(),
                        new SuspensionSubmission(
                                target.itemId(),
                                batch.revision(),
                                nextOperationKey("input"),
                                actor,
                                new InputSubmission(values)))
                .batch();
    }

    /**
     * Submits typed form values to a specific {@code itemId} inside the run's open suspension batch.
     */
    public SuspensionBatch submitInput(
            String runId, String itemId, JsonObject values, String actor) {
        requireNonBlank(runId, "runId");
        requireNonBlank(itemId, "itemId");
        Objects.requireNonNull(values, "values");
        requireNonBlank(actor, "actor");
        SuspensionBatch batch = requireOpenBatch(runId);
        return session.submitSuspension(
                        runId,
                        batch.batchId(),
                        new SuspensionSubmission(
                                itemId,
                                batch.revision(),
                                nextOperationKey("input"),
                                actor,
                                new InputSubmission(values)))
                .batch();
    }

    /** Applies one uniform approval decision across all pending approval items in ordinal order. */
    private SuspensionBatch decideAllApprovals(
            String runId, String actor, boolean approved, String reason) {
        requireNonBlank(runId, "runId");
        requireNonBlank(actor, "actor");
        SuspensionBatch batch = requireOpenBatch(runId);
        ApprovalAnswer answer = new ApprovalAnswer(approved, reason);
        String prefix = approved ? "approve" : "deny";
        int submitted = 0;
        for (SuspensionItem item : batch.items()) {
            if (item.isResolved() || item.kind() != SuspensionKind.APPROVAL) {
                continue;
            }
            batch = session.submitSuspension(
                            runId,
                            batch.batchId(),
                            new SuspensionSubmission(
                                    item.itemId(),
                                    batch.revision(),
                                    nextOperationKey(prefix),
                                    actor,
                                    answer))
                    .batch();
            submitted++;
        }
        String batchId = batch.batchId();
        Assertions.assertTrue(
                submitted > 0,
                () -> "No pending APPROVAL items found in suspension batch '"
                        + batchId + "' for run '" + runId + "'");
        return batch;
    }

    /** Returns the run's open suspension batch or fails with a clear JUnit assertion message. */
    private SuspensionBatch requireOpenBatch(String runId) {
        return session.openSuspension(runId)
                .orElseGet(() -> Assertions.fail(
                        "Expected an open suspension batch for run '" + runId + "'"));
    }

    /** Generates a unique operation key within this scenario instance. */
    private String nextOperationKey(String prefix) {
        return "testkit-" + prefix + "-" + operationSequence.incrementAndGet();
    }

    /** Converts a duration to nanoseconds with saturation for very large timeouts. */
    private static long nanosSaturated(Duration timeout) {
        try {
            return timeout.toNanos();
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }

    /** Rejects null or blank identifier inputs. */
    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
