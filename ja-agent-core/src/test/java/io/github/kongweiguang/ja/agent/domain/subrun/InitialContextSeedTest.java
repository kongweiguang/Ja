/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    /** Verifies legacy session-id constructors and partition-aware SessionKey construction both work. */
    @Test
    void toolCallContextSupportsSessionKeyAndLegacySessionIdCallers() {
        ToolCallContext legacy = new ToolCallContext("legacy-session", "run", "turn", "call", "tool");
        assertEquals(SessionKey.of("legacy-session"), legacy.sessionKey());
        assertEquals("legacy-session", legacy.sessionId());
        assertEquals("run", legacy.runId());
        assertEquals("turn", legacy.turnId());
        assertEquals("call", legacy.toolCallId());
        assertEquals("tool", legacy.toolName());
        assertTrue(legacy.attributes().isEmpty());

        Map<String, Object> originalAttributes = new HashMap<>();
        originalAttributes.put("turnIndex", 2);
        ToolCallContext withAttributes = new ToolCallContext(
                "legacy-session", "run", "turn", "call", "tool", originalAttributes);
        originalAttributes.put("mutated", true);
        assertEquals(Map.of("turnIndex", 2), withAttributes.attributes());
        assertEquals(SessionKey.of("legacy-session"), withAttributes.sessionKey());
        assertThrows(
                UnsupportedOperationException.class,
                () -> withAttributes.attributes().put("new", "value"));
        assertThrows(
                NullPointerException.class,
                () -> new ToolCallContext(
                        "legacy-session", "run", "turn", "call", "tool", Map.of("null", null)));

        SessionKey partitionedKey = new SessionKey("tenant-a", "user-a", "partitioned-session");
        ToolCallContext partitioned = new ToolCallContext(
                partitionedKey, "run", "turn", "call", "tool", Map.of("k", "v"));
        assertEquals(partitionedKey, partitioned.sessionKey());
        assertEquals("partitioned-session", partitioned.sessionId());
        assertEquals(Map.of("k", "v"), partitioned.attributes());

        ToolCallContext noAttributes =
                new ToolCallContext(partitionedKey, "run", "turn", "call", "tool");
        assertEquals(partitionedKey, noAttributes.sessionKey());
        assertEquals("partitioned-session", noAttributes.sessionId());
        assertTrue(noAttributes.attributes().isEmpty());
        assertThrows(
                NullPointerException.class,
                () -> new ToolCallContext((SessionKey) null, "run", "turn", "call", "tool"));
    }

    /** Verifies child requests normalize background hints and child results validate required fields. */
    @Test
    void childRunRequestAndResultEnforceDomainInvariants() {
        ChildRunRequest inheriting = ChildRunRequest.of("analyze slow queries");
        assertTrue(inheriting.inheritContext());
        assertNull(inheriting.backgroundSummary());
        assertEquals("analyze slow queries", text(inheriting.task()));

        ChildRunRequest prepared = ChildRunRequest.of(UserMessage.text("prepared task"));
        assertTrue(prepared.inheritContext());
        assertNull(prepared.backgroundSummary());

        ChildRunRequest isolated = ChildRunRequest.isolated("isolated task");
        assertFalse(isolated.inheritContext());
        assertNull(isolated.backgroundSummary());
        assertEquals("isolated task", text(isolated.task()));

        ChildRunRequest normalized =
                new ChildRunRequest(UserMessage.text("task"), "  keep this hint  ", true);
        assertEquals("keep this hint", normalized.backgroundSummary());
        ChildRunRequest blankSummary =
                new ChildRunRequest(UserMessage.text("task"), "   \t ", true);
        assertNull(blankSummary.backgroundSummary());
        assertThrows(NullPointerException.class, () -> new ChildRunRequest(null, null, true));

        ChildRunResult result = new ChildRunResult(
                SessionKey.of("child-session"),
                "run-parent",
                "run-child",
                RunState.COMPLETED,
                null,
                Usage.ZERO,
                2,
                Duration.ofSeconds(3),
                null);
        assertEquals("child-session", result.childSessionKey().sessionId());
        assertEquals("run-parent", result.parentRunId());
        assertEquals("run-child", result.childRunId());
        assertEquals(RunState.COMPLETED, result.state());
        assertNull(result.finalMessage());
        assertEquals(Usage.ZERO, result.totalUsage());
        assertEquals(2, result.turns());
        assertEquals(Duration.ofSeconds(3), result.duration());
        assertNull(result.errorMessage());

        assertThrows(
                JaException.class,
                () -> new ChildRunResult(
                        SessionKey.of("child-session"),
                        " ",
                        "run-child",
                        RunState.COMPLETED,
                        null,
                        Usage.ZERO,
                        0,
                        Duration.ZERO,
                        null));
        assertThrows(
                JaException.class,
                () -> new ChildRunResult(
                        SessionKey.of("child-session"),
                        "run-parent",
                        " ",
                        RunState.COMPLETED,
                        null,
                        Usage.ZERO,
                        0,
                        Duration.ZERO,
                        null));
        assertThrows(
                JaException.class,
                () -> new ChildRunResult(
                        SessionKey.of("child-session"),
                        "run-parent",
                        "run-child",
                        RunState.COMPLETED,
                        null,
                        Usage.ZERO,
                        -1,
                        Duration.ZERO,
                        null));
        assertThrows(
                NullPointerException.class,
                () -> new ChildRunResult(
                        SessionKey.of("child-session"),
                        "run-parent",
                        "run-child",
                        RunState.COMPLETED,
                        null,
                        null,
                        0,
                        Duration.ZERO,
                        null));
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
