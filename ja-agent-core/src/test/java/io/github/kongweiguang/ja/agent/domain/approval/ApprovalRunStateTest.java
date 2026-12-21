/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Run-state and guardrail contract tests for approval suspension, non-terminal waiting state, and
 * the new {@link GuardrailDecision.Ask} decision.
 *
 * @author kongweiguang
 */
class ApprovalRunStateTest {
    /** Verifies WAITING_APPROVAL sits between COMPACTING and CANCEL_REQUESTED in lifecycle order. */
    @Test
    void runStateOrderIncludesWaitingApprovalBeforeCancelRequested() {
        assertEquals(
                List.of(
                        RunState.ACCEPTED,
                        RunState.RUNNING,
                        RunState.COMPACTING,
                        RunState.WAITING_APPROVAL,
                        RunState.CANCEL_REQUESTED,
                        RunState.COMPLETED,
                        RunState.CANCELLED,
                        RunState.FAILED),
                List.of(RunState.values()));
    }

    /** Verifies waiting for approval is an active suspended state rather than a terminal state. */
    @Test
    void waitingApprovalIsNotTerminal() {
        assertFalse(RunState.WAITING_APPROVAL.isTerminal());
        for (RunState state : RunState.values()) {
            boolean expected = state == RunState.COMPLETED
                    || state == RunState.CANCELLED
                    || state == RunState.FAILED;
            assertEquals(expected, state.isTerminal(), "terminal flag for " + state);
        }
    }

    /** Verifies the complete legal transition matrix including the new approval transitions. */
    @Test
    void allRunStateTransitionsMatchLifecycle() {
        for (RunState from : RunState.values()) {
            for (RunState to : RunState.values()) {
                assertEquals(expectedTransition(from, to), from.canTransitionTo(to), from + " -> " + to);
            }
        }
    }

    /** Verifies illegal transitions fail loudly through the domain transition guard. */
    @Test
    void transitionToRejectsIllegalTransitions() {
        assertEquals(RunState.WAITING_APPROVAL, RunState.RUNNING.transitionTo(RunState.WAITING_APPROVAL));
        assertEquals(RunState.RUNNING, RunState.WAITING_APPROVAL.transitionTo(RunState.RUNNING));
        assertEquals(
                RunState.CANCEL_REQUESTED,
                RunState.WAITING_APPROVAL.transitionTo(RunState.CANCEL_REQUESTED));
        assertEquals(RunState.FAILED, RunState.WAITING_APPROVAL.transitionTo(RunState.FAILED));
        assertThrows(
                JaException.class,
                () -> RunState.WAITING_APPROVAL.transitionTo(RunState.COMPLETED));
        assertThrows(
                JaException.class,
                () -> RunState.WAITING_APPROVAL.transitionTo(RunState.CANCELLED));
        assertThrows(
                JaException.class,
                () -> RunState.WAITING_APPROVAL.transitionTo(RunState.COMPACTING));
        assertThrows(
                JaException.class,
                () -> RunState.COMPLETED.transitionTo(RunState.RUNNING));
    }

    /** Verifies Ask carries a non-blank reason and remains part of the sealed decision hierarchy. */
    @Test
    void guardrailAskRequiresNonBlankReason() {
        GuardrailDecision.Ask ask = new GuardrailDecision.Ask("refund requires finance approval");

        assertEquals("refund requires finance approval", ask.reason());
        assertTrue(ask instanceof GuardrailDecision);
        assertThrows(NullPointerException.class, () -> new GuardrailDecision.Ask(null));
        assertThrows(IllegalArgumentException.class, () -> new GuardrailDecision.Ask("   "));
    }

    /** Computes the expected legal transition matrix independently of the enum implementation. */
    private static boolean expectedTransition(RunState from, RunState to) {
        if (from == to) {
            return true;
        }
        return switch (from) {
            case ACCEPTED -> to == RunState.RUNNING
                    || to == RunState.CANCEL_REQUESTED
                    || to == RunState.CANCELLED
                    || to == RunState.FAILED;
            case RUNNING -> to == RunState.COMPACTING
                    || to == RunState.WAITING_APPROVAL
                    || to == RunState.CANCEL_REQUESTED
                    || to == RunState.COMPLETED
                    || to == RunState.FAILED;
            case COMPACTING -> to == RunState.RUNNING
                    || to == RunState.CANCEL_REQUESTED
                    || to == RunState.FAILED;
            case WAITING_APPROVAL -> to == RunState.RUNNING
                    || to == RunState.CANCEL_REQUESTED
                    || to == RunState.FAILED;
            case CANCEL_REQUESTED -> to == RunState.CANCELLED || to == RunState.FAILED;
            case COMPLETED, CANCELLED, FAILED -> false;
        };
    }
}
