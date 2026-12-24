/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.transition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies Wave 5A core contract fixes covering outcome resolution planning, cancellation event
 * constants, parent child-admission guards, {@code StoredRun} contract invariants,
 * {@code RuntimeSettings.ttftTimeout}, and {@link OperationalMetrics#noop()}.
 *
 * @author kongweiguang
 */
class RunTransitionRulesWave5Test {
    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
    private static final SessionKey SESSION_KEY = SessionKey.of("s-wave5");
    private static final RunKey RUN_KEY = RunKey.of(SESSION_KEY, "r-wave5");
    private static final ModelRef MODEL = ModelRef.mock("m");
    private static final RunProfileSnapshot PROFILE =
            RunProfileSnapshot.fromProfile(RunProfile.defaults("default", MODEL), "1.0", "fp-p", SESSION_KEY);

    /** Verifies P1-01: OUTCOME_UNKNOWN permits transitioning to CANCEL_REQUESTED. */
    @Test
    void outcomeUnknownAllowsTransitionToCancelRequested() {
        assertTrue(RunState.OUTCOME_UNKNOWN.canTransitionTo(RunState.CANCEL_REQUESTED));
        assertEquals(RunState.CANCEL_REQUESTED, RunState.OUTCOME_UNKNOWN.transitionTo(RunState.CANCEL_REQUESTED));
    }

    /** Verifies P1-01: planOutcomeResolution handles remaining unknown, TERMINATE_RUN, cancel, and resume. */
    @Test
    void planOutcomeResolutionCoversAllBranches() {
        CancellationIntent cancel = new CancellationIntent("op-c", "user", "stop", T0);
        StoredRun unknownRun = run(RunState.OUTCOME_UNKNOWN, null, null, null);
        StoredRun unknownCancelled = run(RunState.OUTCOME_UNKNOWN, null, null, cancel);

        ToolIntent stillUnknown = intent(0, ToolIntentState.OUTCOME_UNKNOWN, null, null);
        ToolIntent confirmedOk = intent(1, ToolIntentState.SUCCEEDED, ToolResult.text("ok"), "ops");
        ToolIntent confirmedFail = intent(
                1, ToolIntentState.FAILED, ToolResult.error("failed normally"), "ops");
        ToolIntent terminated = intent(
                0, ToolIntentState.FAILED, ToolResult.error("abort").withTerminate(true), "ops");

        assertEquals(
                new RunTransitionRules.OutcomeResolutionPlan(
                        RunState.OUTCOME_UNKNOWN, ExecutionPhase.EXECUTE_TOOLS),
                RunTransitionRules.planOutcomeResolution(
                        unknownCancelled, List.of(stillUnknown, terminated), OutcomeDisposition.TERMINATE_RUN));

        assertEquals(
                new RunTransitionRules.OutcomeResolutionPlan(RunState.FAILED, ExecutionPhase.FINALIZE_RUN),
                RunTransitionRules.planOutcomeResolution(
                        unknownCancelled, List.of(confirmedOk), OutcomeDisposition.TERMINATE_RUN));

        // Preserves earlier sibling TERMINATE_RUN even when the final disposition is CONFIRM_SUCCEEDED.
        assertEquals(
                new RunTransitionRules.OutcomeResolutionPlan(RunState.FAILED, ExecutionPhase.FINALIZE_RUN),
                RunTransitionRules.planOutcomeResolution(
                        unknownCancelled, List.of(terminated, confirmedOk), OutcomeDisposition.CONFIRM_SUCCEEDED));

        // Normal CONFIRM_FAILED (terminate=false) must not force FAILED.
        assertEquals(
                new RunTransitionRules.OutcomeResolutionPlan(RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS),
                RunTransitionRules.planOutcomeResolution(
                        unknownRun, List.of(confirmedFail), OutcomeDisposition.CONFIRM_FAILED));

        assertEquals(
                new RunTransitionRules.OutcomeResolutionPlan(
                        RunState.CANCEL_REQUESTED, ExecutionPhase.FINALIZE_RUN),
                RunTransitionRules.planOutcomeResolution(
                        unknownCancelled, List.of(confirmedOk), OutcomeDisposition.CONFIRM_SUCCEEDED));

        assertEquals(
                new RunTransitionRules.OutcomeResolutionPlan(RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS),
                RunTransitionRules.planOutcomeResolution(
                        unknownRun, List.of(confirmedOk), OutcomeDisposition.CONFIRM_SUCCEEDED));
    }

    /** Verifies P1-04: parent admission check rejects missing, cancelled, and failed parents while allowing COMPLETED. */
    @Test
    void verifyParentForChildAdmissionRejectsIneligibleParents() {
        CancellationIntent cancel = new CancellationIntent("op-c", "user", "stop", T0);

        JaException missing = assertThrows(
                JaException.class, () -> RunTransitionRules.verifyParentForChildAdmission(null, T0));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, missing.errorCode());

        // Documented public spawnChild API permits spawning a child from a COMPLETED parent run.
        RunTransitionRules.verifyParentForChildAdmission(
                run(RunState.COMPLETED, null, null, null), T0);
        assertThrows(
                SessionConflictException.class,
                () -> RunTransitionRules.verifyParentForChildAdmission(
                        run(RunState.CANCELLED, null, null, null), T0));
        assertThrows(
                SessionConflictException.class,
                () -> RunTransitionRules.verifyParentForChildAdmission(
                        run(RunState.FAILED, null, null, null), T0));
        assertThrows(
                SessionConflictException.class,
                () -> RunTransitionRules.verifyParentForChildAdmission(
                        run(RunState.OUTCOME_UNKNOWN, null, null, null), T0));
        assertThrows(
                SessionConflictException.class,
                () -> RunTransitionRules.verifyParentForChildAdmission(
                        run(RunState.CANCEL_REQUESTED, null, null, null), T0));
        assertThrows(
                SessionConflictException.class,
                () -> RunTransitionRules.verifyParentForChildAdmission(
                        run(RunState.RUNNING, null, null, cancel), T0));

        RunTransitionRules.verifyParentForChildAdmission(run(RunState.RUNNING, null, null, null), T0);
    }

    /** Verifies P1-06: StoredRun requires outputContractId and fingerprint together or both absent. */
    @Test
    void storedRunEnforcesPairedOutputContractMetadata() {
        run(RunState.RUNNING, null, null, null);
        run(RunState.RUNNING, "contract-1", "fp-1", null);

        JaException missingFp = assertThrows(
                JaException.class, () -> run(RunState.RUNNING, "contract-1", null, null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, missingFp.errorCode());

        JaException missingId = assertThrows(
                JaException.class, () -> run(RunState.RUNNING, null, "fp-1", null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, missingId.errorCode());
    }

    /** Verifies P1-07C: canonical cancellation journal event type constants. */
    @Test
    void exposesCanonicalCancellationEventConstants() {
        assertEquals("run.cancel_requested", RunTransitionRules.EVENT_RUN_CANCEL_REQUESTED);
        assertEquals("run.cancelled", RunTransitionRules.EVENT_RUN_CANCELLED);
    }

    /** Verifies P1-14: OperationalMetrics.noop() returns a stable safe no-op implementation. */
    @Test
    void operationalMetricsNoopIsSafeAndShared() {
        OperationalMetrics metrics = OperationalMetrics.noop();
        assertSame(metrics, OperationalMetrics.noop());
        metrics.recordLeaseRenewFailure();
        metrics.recordRecoveryScan(3, 1);
        metrics.recordAdmissionWait(Duration.ofMillis(12));
        metrics.bindActiveSseSubscriptions(() -> 1);
        metrics.bindActiveMcpSessions(() -> 2);
        metrics.bindActiveSandboxContainers(() -> 3);
        metrics.bindRecoveryBacklog(() -> 4);
    }

    /** Verifies P1-12: RuntimeSettings validates and propagates optional ttftTimeout compatibly. */
    @Test
    void runtimeSettingsSupportsOptionalPositiveTtftTimeout() {
        RuntimeSettings defaults = RuntimeSettings.defaults();
        assertNull(defaults.ttftTimeout());

        RuntimeSettings configured = defaults.toBuilder()
                .ttftTimeout(Duration.ofSeconds(5))
                .build();
        assertEquals(Duration.ofSeconds(5), configured.ttftTimeout());
        assertEquals(Duration.ofSeconds(5), configured.toBuilder().build().ttftTimeout());
        assertTrue(configured.toString().contains("ttftTimeout=PT5S"));

        RuntimeSettings legacy22 = new RuntimeSettings(
                defaults.model(),
                defaults.baseUrl(),
                defaults.apiKey(),
                defaults.apiProtocol(),
                defaults.systemPrompt(),
                defaults.thinkingLevel(),
                defaults.maxTokens(),
                defaults.maxTurns(),
                defaults.contextBudget(),
                defaults.contextPolicy(),
                defaults.runBudget(),
                defaults.toolExecutionPolicy(),
                defaults.loopGuardPolicy(),
                defaults.promptCachePolicy(),
                defaults.admissionPolicy(),
                defaults.shutdownTimeout(),
                defaults.executingClaimLease(),
                defaults.sseBufferSize(),
                defaults.sseHeartbeatInterval(),
                defaults.sseMaxTimeout(),
                defaults.temperature(),
                OkHttpTransportOptions.defaults());
        assertNull(legacy22.ttftTimeout());

        assertThrows(
                JaException.class,
                () -> defaults.toBuilder().ttftTimeout(Duration.ZERO).build());
        assertThrows(
                JaException.class,
                () -> defaults.toBuilder().ttftTimeout(Duration.ofSeconds(-1)).build());
    }

    private static StoredRun run(
            RunState state, String contractId, String contractFp, CancellationIntent cancel) {
        return new StoredRun(
                RUN_KEY,
                state,
                ExecutionPhase.EXECUTE_TOOLS,
                1L,
                null,
                null,
                null,
                PROFILE,
                RunAccounting.ZERO,
                contractId,
                contractFp,
                null,
                null,
                0,
                null,
                null,
                null,
                T0,
                T0,
                state.isTerminal() ? T0 : null,
                cancel);
    }

    private static ToolIntent intent(
            int callIndex, ToolIntentState state, ToolResult result, String resolutionActor) {
        return new ToolIntent(
                RUN_KEY,
                "b-1",
                callIndex,
                "tc-" + callIndex,
                "tool",
                JsonObject.empty(),
                "fp-tool",
                ReplayPolicy.NEVER,
                "ek-" + callIndex,
                state,
                0,
                1L,
                result,
                resolutionActor,
                resolutionActor == null ? null : "operator decision",
                T0);
    }
}
