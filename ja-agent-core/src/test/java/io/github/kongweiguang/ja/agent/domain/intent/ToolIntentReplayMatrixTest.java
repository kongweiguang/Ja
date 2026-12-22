/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.intent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive tests for {@link ToolIntent#canSafeReplay}, {@link ToolIntentState} transitions, and
 * {@link OutcomeResolutionRequest} validation invariants.
 *
 * @author kongweiguang
 */
class ToolIntentReplayMatrixTest {
    private static final RunKey RUN_KEY = RunKey.of(SessionKey.of("session-1"), "run-1");
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final String FINGERPRINT = "sha256:abc123";

    /**
     * Exhaustively tests all 7 * 2 * 2 * 2 * 2 = 112 combinations of intent state, historical policy,
     * current policy, fingerprint equality, and authorization.
     */
    @Test
    void verifiesFullSafeReplayDecisionMatrix() {
        int checked = 0;
        for (ToolIntentState state : ToolIntentState.values()) {
            for (ReplayPolicy historyPolicy : ReplayPolicy.values()) {
                for (ReplayPolicy currentPolicy : ReplayPolicy.values()) {
                    for (boolean fingerprintMatches : new boolean[] {true, false}) {
                        for (boolean authorized : new boolean[] {true, false}) {
                            ToolIntent intent = intent(state, historyPolicy, FINGERPRINT);
                            String observedFingerprint = fingerprintMatches ? FINGERPRINT : "sha256:drifted";
                            boolean expected = state == ToolIntentState.RUNNING
                                    && historyPolicy == ReplayPolicy.SAFE
                                    && currentPolicy == ReplayPolicy.SAFE
                                    && fingerprintMatches
                                    && authorized;
                            assertEquals(
                                    expected,
                                    intent.canSafeReplay(currentPolicy, observedFingerprint, authorized),
                                    "Mismatch for state=" + state
                                            + ", history=" + historyPolicy
                                            + ", current=" + currentPolicy
                                            + ", fpMatch=" + fingerprintMatches
                                            + ", auth=" + authorized);
                            checked++;
                        }
                    }
                }
            }
        }
        assertEquals(112, checked);
    }

    /** Verifies every pair of ToolIntentState transitions and terminal classifications. */
    @Test
    void verifiesExhaustiveToolIntentStateTransitions() {
        Set<ToolIntentState> terminal = EnumSet.of(
                ToolIntentState.SUCCEEDED,
                ToolIntentState.FAILED,
                ToolIntentState.REJECTED,
                ToolIntentState.CANCELLED);
        Map<ToolIntentState, Set<ToolIntentState>> expected = new EnumMap<>(ToolIntentState.class);
        expected.put(
                ToolIntentState.PREPARED,
                EnumSet.of(
                        ToolIntentState.PREPARED,
                        ToolIntentState.RUNNING,
                        ToolIntentState.REJECTED,
                        ToolIntentState.CANCELLED,
                        ToolIntentState.FAILED));
        expected.put(
                ToolIntentState.RUNNING,
                EnumSet.of(
                        ToolIntentState.RUNNING,
                        ToolIntentState.SUCCEEDED,
                        ToolIntentState.FAILED,
                        ToolIntentState.OUTCOME_UNKNOWN));
        expected.put(
                ToolIntentState.OUTCOME_UNKNOWN,
                EnumSet.of(
                        ToolIntentState.OUTCOME_UNKNOWN,
                        ToolIntentState.SUCCEEDED,
                        ToolIntentState.FAILED,
                        ToolIntentState.PREPARED));
        expected.put(ToolIntentState.SUCCEEDED, EnumSet.of(ToolIntentState.SUCCEEDED));
        expected.put(ToolIntentState.FAILED, EnumSet.of(ToolIntentState.FAILED));
        expected.put(ToolIntentState.REJECTED, EnumSet.of(ToolIntentState.REJECTED));
        expected.put(ToolIntentState.CANCELLED, EnumSet.of(ToolIntentState.CANCELLED));

        for (ToolIntentState from : ToolIntentState.values()) {
            assertEquals(terminal.contains(from), from.isTerminal());
            for (ToolIntentState to : ToolIntentState.values()) {
                boolean allowed = expected.get(from).contains(to);
                assertEquals(allowed, from.canTransitionTo(to), from + " -> " + to);
                if (!allowed) {
                    JaException error = assertThrows(JaException.class, () -> from.transitionTo(to));
                    assertEquals(JaErrorCode.INTERNAL_ERROR, error.errorCode());
                }
            }
        }
    }

    /** Verifies composite intentId and validation rules on OutcomeResolutionRequest. */
    @Test
    void validatesIntentIdAndOutcomeResolutionRequest() {
        ToolIntent prepared = intent(ToolIntentState.PREPARED, ReplayPolicy.SAFE, FINGERPRINT);
        assertEquals("batch-1:2", prepared.intentId());

        ToolResult ok = ToolResult.text("confirmed");
        OutcomeResolutionRequest confirmedSucceeded = new OutcomeResolutionRequest(
                RUN_KEY, "batch-1", 2, 5L, OutcomeDisposition.CONFIRM_SUCCEEDED, "ops-1", "verified", "op-1", ok);
        assertEquals(ok, confirmedSucceeded.confirmedResult());

        OutcomeResolutionRequest confirmedFailed = new OutcomeResolutionRequest(
                RUN_KEY, "batch-1", 2, 5L, OutcomeDisposition.CONFIRM_FAILED, "ops-1", "failed", "op-2",
                ToolResult.error("declined"));
        assertEquals(OutcomeDisposition.CONFIRM_FAILED, confirmedFailed.disposition());

        new OutcomeResolutionRequest(
                RUN_KEY, "batch-1", 2, 5L, OutcomeDisposition.AUTHORIZE_RETRY, "ops-1", "idempotent", "op-3", null);
        new OutcomeResolutionRequest(
                RUN_KEY, "batch-1", 2, 5L, OutcomeDisposition.TERMINATE_RUN, "ops-1", "abort", "op-4", null);

        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", 2, 5L, OutcomeDisposition.CONFIRM_SUCCEEDED,
                        "ops-1", "missing", "op-5", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", 2, 5L, OutcomeDisposition.CONFIRM_FAILED,
                        "ops-1", "missing", "op-6", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", -1, 0L, OutcomeDisposition.TERMINATE_RUN,
                        "ops-1", "reason", "op-7", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", 0, -1L, OutcomeDisposition.TERMINATE_RUN,
                        "ops-1", "reason", "op-8", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", 0, 0L, OutcomeDisposition.TERMINATE_RUN,
                        " ", "reason", "op-9", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", 0, 0L, OutcomeDisposition.TERMINATE_RUN,
                        "ops-1", "", "op-10", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutcomeResolutionRequest(
                        RUN_KEY, "batch-1", 0, 0L, OutcomeDisposition.TERMINATE_RUN,
                        "ops-1", "reason", " ", null));
    }

    /** Builds a deterministic tool intent fixture. */
    private static ToolIntent intent(ToolIntentState state, ReplayPolicy policy, String fingerprint) {
        return new ToolIntent(
                RUN_KEY,
                "batch-1",
                2,
                "call-2",
                "charge_card",
                JsonObject.empty(),
                fingerprint,
                policy,
                "exec-2",
                state,
                1,
                3L,
                null,
                null,
                null,
                NOW);
    }
}
