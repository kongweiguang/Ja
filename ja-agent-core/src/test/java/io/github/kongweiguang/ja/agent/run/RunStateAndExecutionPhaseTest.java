/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.run;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive transition-matrix and invariant tests for Ja 1.0 {@link RunState} and
 * {@link ExecutionPhase}.
 *
 * @author kongweiguang
 */
class RunStateAndExecutionPhaseTest {
    /** Verifies every pair of the 8 RunState values matches the exact legal transition table. */
    @Test
    void verifiesExhaustiveRunStateTransitionMatrix() {
        assertEquals(8, RunState.values().length);
        Map<RunState, Set<RunState>> expected = new EnumMap<>(RunState.class);
        expected.put(
                RunState.ACCEPTED,
                EnumSet.of(
                        RunState.ACCEPTED,
                        RunState.RUNNING,
                        RunState.CANCEL_REQUESTED,
                        RunState.CANCELLED,
                        RunState.FAILED));
        expected.put(
                RunState.RUNNING,
                EnumSet.of(
                        RunState.RUNNING,
                        RunState.SUSPENDED,
                        RunState.OUTCOME_UNKNOWN,
                        RunState.CANCEL_REQUESTED,
                        RunState.COMPLETED,
                        RunState.FAILED));
        expected.put(
                RunState.SUSPENDED,
                EnumSet.of(
                        RunState.SUSPENDED,
                        RunState.RUNNING,
                        RunState.CANCEL_REQUESTED,
                        RunState.CANCELLED,
                        RunState.FAILED));
        expected.put(
                RunState.OUTCOME_UNKNOWN,
                EnumSet.of(
                        RunState.OUTCOME_UNKNOWN,
                        RunState.RUNNING,
                        RunState.CANCEL_REQUESTED,
                        RunState.FAILED));
        expected.put(
                RunState.CANCEL_REQUESTED,
                EnumSet.of(
                        RunState.CANCEL_REQUESTED,
                        RunState.CANCELLED,
                        RunState.OUTCOME_UNKNOWN,
                        RunState.FAILED));
        expected.put(RunState.COMPLETED, EnumSet.of(RunState.COMPLETED));
        expected.put(RunState.CANCELLED, EnumSet.of(RunState.CANCELLED));
        expected.put(RunState.FAILED, EnumSet.of(RunState.FAILED));

        for (RunState from : RunState.values()) {
            Set<RunState> allowed = expected.get(from);
            assertThrows(NullPointerException.class, () -> from.canTransitionTo(null));
            for (RunState to : RunState.values()) {
                boolean shouldAllow = allowed.contains(to);
                assertEquals(
                        shouldAllow,
                        from.canTransitionTo(to),
                        "Unexpected RunState transition " + from + " -> " + to);
                if (shouldAllow) {
                    assertEquals(to, from.transitionTo(to));
                } else {
                    JaException error = assertThrows(JaException.class, () -> from.transitionTo(to));
                    assertEquals(JaErrorCode.INTERNAL_ERROR, error.errorCode());
                }
            }
        }
    }

    /** Verifies terminal and blocked invariants across all 8 RunState values. */
    @Test
    void verifiesRunStateTerminalAndBlockedInvariants() {
        Set<RunState> terminal = EnumSet.of(RunState.COMPLETED, RunState.CANCELLED, RunState.FAILED);
        Set<RunState> blocked = EnumSet.of(RunState.SUSPENDED, RunState.OUTCOME_UNKNOWN);

        for (RunState state : RunState.values()) {
            assertEquals(terminal.contains(state), state.isTerminal(), "isTerminal mismatch for " + state);
            assertEquals(blocked.contains(state), state.isBlocked(), "isBlocked mismatch for " + state);
            assertFalse(state.isTerminal() && state.isBlocked(), state + " cannot be both terminal and blocked");
        }
    }

    /** Verifies every pair of the 6 ExecutionPhase values matches the exact legal transition table. */
    @Test
    void verifiesExhaustiveExecutionPhaseTransitionMatrix() {
        assertEquals(6, ExecutionPhase.values().length);
        Map<ExecutionPhase, Set<ExecutionPhase>> expected = new EnumMap<>(ExecutionPhase.class);
        expected.put(
                ExecutionPhase.PREPARE_TURN,
                EnumSet.of(
                        ExecutionPhase.PREPARE_TURN,
                        ExecutionPhase.CALL_MODEL,
                        ExecutionPhase.FINALIZE_RUN));
        expected.put(
                ExecutionPhase.CALL_MODEL,
                EnumSet.of(
                        ExecutionPhase.CALL_MODEL,
                        ExecutionPhase.PREPARE_TOOLS,
                        ExecutionPhase.FINALIZE_TURN,
                        ExecutionPhase.PREPARE_TURN,
                        ExecutionPhase.FINALIZE_RUN));
        expected.put(
                ExecutionPhase.PREPARE_TOOLS,
                EnumSet.of(
                        ExecutionPhase.PREPARE_TOOLS,
                        ExecutionPhase.EXECUTE_TOOLS,
                        ExecutionPhase.FINALIZE_TURN,
                        ExecutionPhase.FINALIZE_RUN));
        expected.put(
                ExecutionPhase.EXECUTE_TOOLS,
                EnumSet.of(
                        ExecutionPhase.EXECUTE_TOOLS,
                        ExecutionPhase.FINALIZE_TURN,
                        ExecutionPhase.FINALIZE_RUN));
        expected.put(
                ExecutionPhase.FINALIZE_TURN,
                EnumSet.of(
                        ExecutionPhase.FINALIZE_TURN,
                        ExecutionPhase.PREPARE_TURN,
                        ExecutionPhase.FINALIZE_RUN));
        expected.put(ExecutionPhase.FINALIZE_RUN, EnumSet.of(ExecutionPhase.FINALIZE_RUN));

        for (ExecutionPhase from : ExecutionPhase.values()) {
            Set<ExecutionPhase> allowed = expected.get(from);
            assertThrows(NullPointerException.class, () -> from.canTransitionTo(null));
            for (ExecutionPhase to : ExecutionPhase.values()) {
                boolean shouldAllow = allowed.contains(to);
                assertEquals(
                        shouldAllow,
                        from.canTransitionTo(to),
                        "Unexpected ExecutionPhase transition " + from + " -> " + to);
                if (shouldAllow) {
                    assertEquals(to, from.transitionTo(to));
                } else {
                    JaException error = assertThrows(JaException.class, () -> from.transitionTo(to));
                    assertEquals(JaErrorCode.INTERNAL_ERROR, error.errorCode());
                }
            }
        }
    }

    /** Verifies RunKey rejects blank and whitespace-padded identifiers to avoid PAD SPACE collisions. */
    @Test
    void runKeyRejectsBlankAndWhitespacePaddedIds() {
        assertTrue(RunKey.of(SessionKey.of("s"), "run-1").sessionId().equals("s"));
        assertThrows(NullPointerException.class, () -> new RunKey(null, "run-1"));
        assertThrows(NullPointerException.class, () -> new RunKey(SessionKey.of("s"), null));
        assertThrows(IllegalArgumentException.class, () -> new RunKey(SessionKey.of("s"), "   "));
        assertThrows(IllegalArgumentException.class, () -> new RunKey(SessionKey.of("s"), "run-1 "));
        assertThrows(IllegalArgumentException.class, () -> new RunKey(SessionKey.of("s"), " run-1"));
    }
}
