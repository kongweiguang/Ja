/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * P1-01 regression: historical invalid tool calls must be projected as protocol-valid replay
 * calls so a single malformed tool-call JSON can never permanently poison subsequent turns.
 *
 * <p>Durable history keeps the original {@link ToolCall#invalid} diagnostic for audit fidelity.
 * The projection layer replaces invalid calls with empty-argument valid calls before any provider
 * serializer sees them, allowing the model to receive the paired corrective
 * {@link ToolResultMessage} error and self-correct on the next turn.
 *
 * @author kongweiguang
 */
class InvalidToolCallReplayProjectionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /**
     * Verifies a historical assistant message containing an invalid tool call is projected with
     * a protocol-valid empty-argument call, while the durable entry remains untouched.
     */
    @Test
    void projectsInvalidToolCallAsProtocolValidReplayCall() {
        ToolCall invalid = ToolCall.invalid("call-bad", "weather", "Malformed JSON object (raw length=42)");
        ToolCall valid = ToolCall.of("call-good", "time", JsonObject.builder().put("zone", "UTC").build());
        AssistantMessage assistant = assistant(invalid, valid);
        ToolResultMessage errorResult = new ToolResultMessage(
                "call-bad",
                "weather",
                List.of(TextContent.of("Tool call rejected: malformed arguments")),
                true,
                NOW.plusSeconds(1),
                Duration.ZERO);
        ToolResultMessage okResult = new ToolResultMessage(
                "call-good",
                "time",
                List.of(TextContent.of("UTC")),
                false,
                NOW.plusSeconds(1),
                Duration.ZERO);

        SessionEntry userEntry = messageEntry("e1", null, 1, UserMessage.text("weather?"));
        SessionEntry assistantEntry = messageEntry("e2", "e1", 2, assistant);
        SessionEntry errorEntry = messageEntry("e3", "e2", 3, errorResult);
        SessionEntry okEntry = messageEntry("e4", "e3", 4, okResult);
        SessionEntry nextUser = messageEntry("e5", "e4", 5, UserMessage.text("next question"));
        SessionTree tree = tree(userEntry, assistantEntry, errorEntry, okEntry, nextUser);

        List<Message> projected = new ContextProjection().project(tree);

        // The projected assistant must contain NO invalid tool calls.
        AssistantMessage projectedAssistant = projected.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .findFirst()
                .orElseThrow();
        assertEquals(2, projectedAssistant.toolCalls().size());
        for (ToolCall call : projectedAssistant.toolCalls()) {
            assertFalse(call.hasArgumentsError(),
                    "Projected call " + call.id() + " must not carry an arguments error");
        }

        // The previously-invalid call is now protocol-valid with empty arguments.
        ToolCall replayedBad = projectedAssistant.toolCalls().get(0);
        assertEquals("call-bad", replayedBad.id());
        assertEquals("weather", replayedBad.name());
        assertEquals(0, replayedBad.arguments().size());
        assertFalse(replayedBad.hasArgumentsError());

        // The originally-valid call is unchanged.
        ToolCall replayedGood = projectedAssistant.toolCalls().get(1);
        assertEquals("call-good", replayedGood.id());
        assertEquals("UTC", replayedGood.arguments().getString("zone"));

        // The paired error ToolResultMessage is still present for the model to see.
        List<ToolResultMessage> results = projected.stream()
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
        assertEquals(2, results.size());
        assertEquals("call-bad", results.get(0).toolCallId());
        assertTrue(results.get(0).isError());

        // Durable history is untouched: the persisted entry still carries the invalid call.
        AssistantMessage durable = (AssistantMessage) MessageCodec.fromJson(
                assistantEntry.payload());
        assertTrue(durable.toolCalls().get(0).hasArgumentsError(),
                "Durable history must retain the original invalid call for audit fidelity");
    }

    /**
     * Verifies a follow-up projection after the invalid turn also produces zero invalid calls,
     * proving the session is not permanently poisoned.
     */
    @Test
    void subsequentProjectionAlsoProducesZeroInvalidCalls() {
        ToolCall invalid = ToolCall.invalid("call-bad", "weather", "Malformed JSON object");
        AssistantMessage assistant = assistant(invalid);
        ToolResultMessage errorResult = new ToolResultMessage(
                "call-bad",
                "weather",
                List.of(TextContent.of("Tool call rejected: malformed arguments")),
                true,
                NOW.plusSeconds(1),
                Duration.ZERO);
        AssistantMessage recovery = assistant(
                ToolCall.of("call-fixed", "weather", JsonObject.builder().put("city", "Paris").build()));
        ToolResultMessage okResult = new ToolResultMessage(
                "call-fixed",
                "weather",
                List.of(TextContent.of("sunny")),
                false,
                NOW.plusSeconds(2),
                Duration.ZERO);

        SessionTree tree = tree(
                messageEntry("e1", null, 1, UserMessage.text("weather?")),
                messageEntry("e2", "e1", 2, assistant),
                messageEntry("e3", "e2", 3, errorResult),
                messageEntry("e4", "e3", 4, UserMessage.text("try again")),
                messageEntry("e5", "e4", 5, recovery),
                messageEntry("e6", "e5", 6, okResult),
                messageEntry("e7", "e6", 7, UserMessage.text("next question")));

        List<Message> projected = new ContextProjection().project(tree);

        // No assistant message in the entire projection may carry an invalid tool call.
        long invalidCount = projected.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .flatMap(a -> a.toolCalls().stream())
                .filter(ToolCall::hasArgumentsError)
                .count();
        assertEquals(0, invalidCount,
                "No projected historical assistant message may contain an invalid tool call");
    }

    /**
     * Verifies the sanitization applies through the compaction-boundary projection path too.
     *
     * <p>P1-05 regression: the fixture retains BOTH the invalid assistant call (e2) AND its
     * correlated tool result (e3) on the active path after compaction, so the assertion
     * exercises real sanitization of a retained invalid call rather than passing trivially
     * because the invalid call was compacted away.
     */
    @Test
    void sanitizesInvalidCallsAcrossCompactionBoundary() {
        ToolCall invalid = ToolCall.invalid("call-bad", "weather", "Malformed JSON object");
        AssistantMessage assistant = assistant(invalid);
        ToolResultMessage errorResult = new ToolResultMessage(
                "call-bad",
                "weather",
                List.of(TextContent.of("Tool call rejected")),
                true,
                NOW.plusSeconds(1),
                Duration.ZERO);

        SessionEntry userEntry = messageEntry("e1", null, 1, UserMessage.text("weather?"));
        SessionEntry assistantEntry = messageEntry("e2", "e1", 2, assistant);
        SessionEntry errorEntry = messageEntry("e3", "e2", 3, errorResult);
        // Compaction boundary keeps e2 (the invalid assistant call) and e3 (its tool result)
        // on the active path — firstKeptEntryId points at e2 so both survive compaction.
        SessionEntry compaction = SessionEntry.compaction(
                "e4",
                "s",
                "e3",
                4,
                new io.github.kongweiguang.ja.agent.domain.session.CompactionPayload(
                        "e2", "summary", 100, 50),
                NOW.plusSeconds(4));
        SessionEntry nextUser = messageEntry("e5", "e4", 5, UserMessage.text("next question"));
        SessionTree tree = tree(userEntry, assistantEntry, errorEntry, compaction, nextUser);

        List<Message> projected = new ContextProjection().project(tree);

        // The projected assistant must contain the sanitized (now-valid) tool call.
        AssistantMessage projectedAssistant = projected.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .filter(a -> a.toolCalls().stream().anyMatch(c -> "call-bad".equals(c.id())))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "Expected the retained invalid assistant call (e2) in the projection"));

        // P1-05: e2's projected ToolCall is sanitized — valid, empty arguments, preserved id/name.
        ToolCall sanitized = projectedAssistant.toolCalls().stream()
                .filter(c -> "call-bad".equals(c.id()))
                .findFirst()
                .orElseThrow();
        assertFalse(sanitized.hasArgumentsError(),
                "Projected call must be sanitized (no arguments error)");
        assertEquals(JsonObject.empty(), sanitized.arguments(),
                "Sanitized call must have empty arguments");
        assertEquals("call-bad", sanitized.id(), "Sanitized call must preserve id");
        assertEquals("weather", sanitized.name(), "Sanitized call must preserve name");

        // P1-05: e3's correlated ToolResultMessage is present right after the assistant message.
        int assistantIndex = projected.indexOf(projectedAssistant);
        assertTrue(assistantIndex >= 0 && assistantIndex + 1 < projected.size(),
                "Expected a message right after the projected assistant");
        Message next = projected.get(assistantIndex + 1);
        assertInstanceOf(ToolResultMessage.class, next,
                "Expected the correlated tool result right after the assistant call");
        ToolResultMessage correlatedResult = (ToolResultMessage) next;
        assertEquals("call-bad", correlatedResult.toolCallId(),
                "Tool result must correlate with the sanitized call id");
        assertTrue(correlatedResult.isError(),
                "Correlated tool result must retain its error marker");

        // No invalid tool calls anywhere in the projection.
        long invalidCount = projected.stream()
                .filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .flatMap(a -> a.toolCalls().stream())
                .filter(ToolCall::hasArgumentsError)
                .count();
        assertEquals(0, invalidCount,
                "Compaction-boundary projection must also sanitize invalid tool calls");

        // Durable history still keeps e2 invalid for audit fidelity.
        AssistantMessage durable = (AssistantMessage) MessageCodec.fromJson(
                assistantEntry.payload());
        assertTrue(durable.toolCalls().get(0).hasArgumentsError(),
                "Durable history must retain the original invalid call for audit fidelity");
    }

    /** Creates an assistant message carrying ordered tool calls. */
    private static AssistantMessage assistant(ToolCall... calls) {
        List<ContentBlock> content = new ArrayList<>();
        content.add(TextContent.of("assistant text"));
        content.addAll(List.of(calls));
        return new AssistantMessage(
                content,
                "mock",
                "mock",
                "test",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);
    }

    /** Creates a persisted message entry. */
    private static SessionEntry messageEntry(
            String id, String parentId, long revision, Message message) {
        return new SessionEntry(
                id,
                "s",
                parentId,
                revision,
                EntryType.MESSAGE,
                MessageCodec.toJson(message),
                NOW.plusSeconds(revision));
    }

    /** Builds a Snapshot and tree for session {@code s}. */
    private static SessionTree tree(SessionEntry... entries) {
        List<SessionEntry> list = List.of(entries);
        SessionSnapshot snapshot = new SessionSnapshot(
                SessionKey.of("s"),
                list.size(),
                list.getLast().id(),
                null,
                "title",
                Map.of(),
                NOW,
                NOW.plusSeconds(list.size()),
                null);
        return new SessionTree(snapshot, list);
    }
}
