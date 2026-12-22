/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for frozen child-run seed invariants, request/result models, and partition-aware
 * tool call contexts.
 *
 * @author kongweiguang
 */
class InitialContextSeedTest {
    private static final SessionKey SOURCE = new SessionKey("tenant-a", "user-a", "parent-session");
    private static final Instant CAPTURED = Instant.parse("2026-01-02T03:04:05.987654321Z");

    /** Verifies message snapshots are immutable and capture time is normalized to milliseconds. */
    @Test
    void seedDefensivelyCopiesMessagesAndTruncatesCapturedAt() {
        UserMessage first = UserMessage.text("first");
        List<Message> sourceMessages = new ArrayList<>();
        sourceMessages.add(first);

        InitialContextSeed seed = new InitialContextSeed(
                SOURCE, "run-parent", 3L, "entry-3", sourceMessages, "parent summary", 1, CAPTURED);

        sourceMessages.add(UserMessage.text("later"));
        assertEquals(1, seed.messages().size());
        assertEquals(first, seed.messages().getFirst());
        assertEquals(Instant.parse("2026-01-02T03:04:05.987Z"), seed.capturedAt());
        assertEquals(987_000_000, seed.capturedAt().getNano());
        assertThrows(
                UnsupportedOperationException.class,
                () -> seed.messages().add(UserMessage.text("mutated")));
        assertEquals("parent summary", seed.backgroundSummary());
    }

    /** Verifies nullable optional fields are accepted while required seed fields are enforced. */
    @Test
    void seedRejectsInvalidBoundsAndNullRequiredFields() {
        List<Message> messages = List.of(UserMessage.text("task"));
        assertDoesNotThrow(() -> new InitialContextSeed(
                SOURCE, "run-parent", 0L, null, messages, null, 1, CAPTURED));

        assertThrows(
                NullPointerException.class,
                () -> new InitialContextSeed(null, "run-parent", 0L, null, messages, null, 1, CAPTURED));
        assertThrows(
                JaException.class,
                () -> new InitialContextSeed(SOURCE, " ", 0L, null, messages, null, 1, CAPTURED));
        assertThrows(
                JaException.class,
                () -> new InitialContextSeed(SOURCE, null, 0L, null, messages, null, 1, CAPTURED));
        assertThrows(
                JaException.class,
                () -> new InitialContextSeed(SOURCE, "run-parent", -1L, null, messages, null, 1, CAPTURED));
        assertThrows(
                NullPointerException.class,
                () -> new InitialContextSeed(SOURCE, "run-parent", 0L, null, null, null, 1, CAPTURED));
        assertThrows(
                NullPointerException.class,
                () -> new InitialContextSeed(
                        SOURCE,
                        "run-parent",
                        0L,
                        null,
                        java.util.Arrays.asList((Message) null),
                        null,
                        1,
                        CAPTURED));
        assertThrows(
                JaException.class,
                () -> new InitialContextSeed(SOURCE, "run-parent", 0L, null, messages, null, 0, CAPTURED));
        assertThrows(
                JaException.class,
                () -> new InitialContextSeed(SOURCE, "run-parent", 0L, null, messages, null, -1, CAPTURED));
        assertThrows(
                NullPointerException.class,
                () -> new InitialContextSeed(SOURCE, "run-parent", 0L, null, messages, null, 1, null));
    }

    /** Verifies target sessions keep tenant and user partitions while using a new session id. */
    @Test
    void validateTargetSessionEnforcesPartitionAndDistinctSession() {
        InitialContextSeed seed = seed();

        assertDoesNotThrow(() -> seed.validateTargetSession(new SessionKey("tenant-a", "user-a", "child-session")));

        JaException differentTenant = assertThrows(
                JaException.class,
                () -> seed.validateTargetSession(new SessionKey("tenant-b", "user-a", "child-session")));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, differentTenant.errorCode());

        JaException differentUser = assertThrows(
                JaException.class,
                () -> seed.validateTargetSession(new SessionKey("tenant-a", "user-b", "child-session")));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, differentUser.errorCode());

        JaException sameSession = assertThrows(
                JaException.class,
                () -> seed.validateTargetSession(new SessionKey("tenant-a", "user-a", "parent-session")));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, sameSession.errorCode());

        JaException missingChild = assertThrows(JaException.class, () -> seed.validateTargetSession(null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, missingChild.errorCode());
    }

    /** Verifies ToolCallContext enforces partition alignment, correlation fields, and safe defaults. */
    @Test
    void toolCallContextEnforcesPartitionAlignmentAndSafeDefaults() {
        SessionKey sessionKey = new SessionKey("tenant-a", "user-a", "partitioned-session");
        RunKey runKey = RunKey.of(sessionKey, "run-1");
        ToolCallContext defaulted = new ToolCallContext(
                sessionKey, runKey, "call-1", "exec-1", 0, null, null);
        assertEquals(sessionKey, defaulted.sessionKey());
        assertEquals(runKey, defaulted.runKey());
        assertEquals("partitioned-session", defaulted.sessionId());
        assertEquals("run-1", defaulted.runId());
        assertEquals("call-1", defaulted.toolCallId());
        assertEquals("exec-1", defaulted.executionKey());
        assertEquals(0, defaulted.attempt());
        assertEquals(CancellationToken.none(), defaulted.cancellation());
        assertEquals(ToolUpdateSink.noop(), defaulted.updateSink());
        assertDoesNotThrow(() -> defaulted.onUpdate(ToolResult.text("progress")));
        assertThrows(NullPointerException.class, () -> defaulted.onUpdate(null));

        AtomicReference<ToolResult> seen = new AtomicReference<>();
        ToolCallContext wired = new ToolCallContext(
                sessionKey, runKey, "call-1", "exec-1", 2, CancellationToken.none(), seen::set);
        ToolResult update = ToolResult.text("step");
        wired.onUpdate(update);
        assertEquals(update, seen.get());

        RunKey foreignRun = RunKey.of(new SessionKey("tenant-b", "user-a", "partitioned-session"), "run-1");
        assertThrows(
                JaException.class,
                () -> new ToolCallContext(sessionKey, foreignRun, "call-1", "exec-1", 0, null, null));
        assertThrows(
                JaException.class,
                () -> new ToolCallContext(sessionKey, runKey, " ", "exec-1", 0, null, null));
        assertThrows(
                JaException.class,
                () -> new ToolCallContext(sessionKey, runKey, "call-1", "", 0, null, null));
        assertThrows(
                JaException.class,
                () -> new ToolCallContext(sessionKey, runKey, "call-1", "exec-1", -1, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new ToolCallContext(null, runKey, "call-1", "exec-1", 0, null, null));
    }

    /** Verifies child requests normalize optional metadata and child results validate required fields. */
    @Test
    void childRunRequestAndResultEnforceDomainInvariants() {
        ChildRunRequest<String> inheriting = ChildRunRequest.of("analyze slow queries");
        assertTrue(inheriting.inheritContext());
        assertNull(inheriting.profileId());
        assertNull(inheriting.backgroundSummary());
        assertNull(inheriting.output());
        assertEquals("analyze slow queries", text(inheriting.task()));

        ChildRunRequest<String> prepared = ChildRunRequest.of(UserMessage.text("prepared task"));
        assertTrue(prepared.inheritContext());
        assertNull(prepared.backgroundSummary());

        ChildRunRequest<String> isolated = ChildRunRequest.isolated("isolated task");
        assertFalse(isolated.inheritContext());
        assertNull(isolated.backgroundSummary());
        assertEquals("isolated task", text(isolated.task()));

        ChildRunRequest<String> withProfile = ChildRunRequest.withProfile("worker", "run task");
        assertEquals("worker", withProfile.profileId());
        assertTrue(withProfile.inheritContext());
        assertThrows(JaException.class, () -> ChildRunRequest.withProfile(" ", "task"));

        ChildRunRequest<String> normalized =
                new ChildRunRequest<>("  worker  ", UserMessage.text("task"), "  keep this hint  ", true, null);
        assertEquals("worker", normalized.profileId());
        assertEquals("keep this hint", normalized.backgroundSummary());
        ChildRunRequest<String> blankSummary =
                new ChildRunRequest<>("   ", UserMessage.text("task"), "   \t ", true, null);
        assertNull(blankSummary.profileId());
        assertNull(blankSummary.backgroundSummary());
        assertThrows(NullPointerException.class, () -> new ChildRunRequest<>(null, null, null, true, null));

        RunKey childKey = RunKey.of(SessionKey.of("child-session"), "run-child");
        ChildRunResult<String> result = new ChildRunResult<>(
                childKey,
                RunState.COMPLETED,
                "done",
                "value",
                null,
                null);
        assertEquals(childKey, result.childRunKey());
        assertEquals(RunState.COMPLETED, result.terminalState());
        assertTrue(result.isSucceeded());
        assertEquals("done", result.summaryText());
        assertEquals("value", result.value());
        assertEquals(Usage.ZERO, result.usage());
        assertNull(result.failure());

        ChildRunResult<String> failed = new ChildRunResult<>(
                childKey,
                RunState.FAILED,
                null,
                null,
                Usage.ZERO,
                JaException.internalError("boom", null));
        assertFalse(failed.isSucceeded());

        assertThrows(
                NullPointerException.class,
                () -> new ChildRunResult<>(null, RunState.COMPLETED, null, null, Usage.ZERO, null));
        assertThrows(
                NullPointerException.class,
                () -> new ChildRunResult<>(childKey, null, null, null, Usage.ZERO, null));
    }

    /** Creates a valid seed for target-session validation tests. */
    private static InitialContextSeed seed() {
        return new InitialContextSeed(
                SOURCE,
                "run-parent",
                1L,
                "entry-1",
                List.of(UserMessage.text("context")),
                null,
                1,
                CAPTURED);
    }

    /** Extracts plain text from the first text block of a user message. */
    private static String text(UserMessage message) {
        return ((TextContent) message.content().getFirst()).text();
    }
}
