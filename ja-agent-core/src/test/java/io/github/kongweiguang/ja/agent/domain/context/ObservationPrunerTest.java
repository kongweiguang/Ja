/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies Tier 1 request-local tool observation pruning semantics and Unicode safety.
 *
 * @author kongweiguang
 */
class ObservationPrunerTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final ObservationPruner pruner = new ObservationPruner();
    private final TokenEstimator estimator = new DefaultTokenEstimator();

    /** Verifies recent tool results within the protection budget remain untouched while older ones prune. */
    @Test
    void protectsNewestToolTokensAndPrunesOlderLargeResults() {
        String olderText = "HEAD-" + "x".repeat(2_000) + "-TAIL";
        String recentText = "RECENT-" + "y".repeat(400) + "-END";
        ToolResultMessage older = new ToolResultMessage(
                "c1",
                "read_file",
                List.of(TextContent.of(olderText)),
                true,
                NOW,
                Duration.ofMillis(42));
        ToolResultMessage recent = new ToolResultMessage(
                "c2",
                "grep",
                List.of(TextContent.of(recentText)),
                false,
                NOW.plusSeconds(10),
                Duration.ofMillis(12));
        List<Message> messages = List.of(UserMessage.text("go"), older, recent);

        int protectedBudget = (int) estimator.estimate(recent) + 50;
        ObservationPruner.PruningOutcome first = pruner.prune(messages, estimator, protectedBudget, 200);
        ObservationPruner.PruningOutcome second = pruner.prune(messages, estimator, protectedBudget, 200);

        assertEquals(1, first.prunedCount());
        assertTrue(first.tokensSaved() > 0L);
        assertEquals(first, second, "Pruning must be deterministic for prompt-cache stability");

        ToolResultMessage prunedOlder = (ToolResultMessage) first.messages().get(1);
        assertEquals("c1", prunedOlder.toolCallId());
        assertEquals("read_file", prunedOlder.toolName());
        assertTrue(prunedOlder.isError());
        assertEquals(NOW, prunedOlder.timestamp());
        assertEquals(Duration.ofMillis(42), prunedOlder.duration());
        String prunedText = ((TextContent) prunedOlder.content().getFirst()).text();
        assertTrue(prunedText.startsWith("HEAD-"));
        assertTrue(prunedText.endsWith("-TAIL"));
        assertTrue(prunedText.contains("older tool output pruned:"));
        assertTrue(prunedText.contains("chars omitted"));

        assertSame(recent, first.messages().get(2));
        // Input list must remain untouched.
        assertSame(older, messages.get(1));
    }

    /** Verifies non-text attachment blocks survive text pruning at their original relative positions. */
    @Test
    void preservesNonTextBlocksAndMetadataWhenPruningMixedToolResults() {
        ImageContent image = new ImageContent("AQIDBA==", "image/png");
        DocumentContent document = new DocumentContent("YQ==", "text/plain", "log.txt");
        ToolResultMessage mixed = new ToolResultMessage(
                "c-mixed",
                "inspect",
                List.of(
                        image,
                        TextContent.of("A".repeat(900)),
                        document,
                        TextContent.of("B".repeat(900))),
                false,
                NOW,
                Duration.ofSeconds(1));

        ObservationPruner.PruningOutcome outcome = pruner.prune(List.of(mixed), estimator, 0, 200);

        assertEquals(1, outcome.prunedCount());
        ToolResultMessage result = (ToolResultMessage) outcome.messages().getFirst();
        assertEquals(3, result.content().size());
        assertSame(image, result.content().get(0));
        assertTrue(result.content().get(1) instanceof TextContent);
        assertSame(document, result.content().get(2));
        String prunedText = ((TextContent) result.content().get(1)).text();
        assertTrue(prunedText.startsWith("AAA"));
        assertTrue(prunedText.endsWith("BBB"));
    }

    /** Verifies emoji surrogate pairs and CJK text are never split into lone surrogates. */
    @Test
    void respectsUnicodeSurrogatePairsAndCjkBoundaries() {
        String emojiAndCjk = "😀🚀中".repeat(400);
        ToolResultMessage result = new ToolResultMessage(
                "c-uni",
                "search",
                List.of(TextContent.of(emojiAndCjk)),
                false,
                NOW,
                Duration.ZERO);

        // Odd preview size intentionally lands inside surrogate pairs on 60/40 boundaries.
        ObservationPruner.PruningOutcome outcome = pruner.prune(List.of(result), estimator, 0, 121);

        assertEquals(1, outcome.prunedCount());
        String text = ((TextContent) ((ToolResultMessage) outcome.messages().getFirst())
                .content()
                .getFirst()).text();
        assertNoLoneSurrogates(text);
        assertTrue(text.contains("chars omitted"));
    }

    /** Verifies pruning skips outputs whose marker overhead would prevent shrinking. */
    @Test
    void skipsWhenPruningWouldNotReduceTextLength() {
        ToolResultMessage borderline = new ToolResultMessage(
                "c-short",
                "echo",
                List.of(TextContent.of("x".repeat(110))),
                false,
                NOW,
                Duration.ZERO);

        ObservationPruner.PruningOutcome outcome = pruner.prune(List.of(borderline), estimator, 0, 100);

        assertEquals(0, outcome.prunedCount());
        assertEquals(0L, outcome.tokensSaved());
        assertSame(borderline, outcome.messages().getFirst());
    }

    /** Verifies protection stops monotonically once cumulative tokens exceed the budget. */
    @Test
    void stopsProtectingOlderResultsMonotonically() {
        ToolResultMessage oldestTiny = ToolResultMessage.text("c0", "t", "tiny");
        ToolResultMessage olderLarge = ToolResultMessage.text("c1", "t", "A".repeat(1_500));
        ToolResultMessage middleLarge = ToolResultMessage.text("c2", "t", "B".repeat(1_500));
        ToolResultMessage newestLarge = ToolResultMessage.text("c3", "t", "C".repeat(1_500));

        // Even with a budget smaller than newestLarge, newestLarge stays protected and older ones prune.
        ObservationPruner.PruningOutcome outcome = pruner.prune(
                List.of(oldestTiny, olderLarge, middleLarge, newestLarge), estimator, 100, 200);

        assertEquals(2, outcome.prunedCount());
        assertSame(oldestTiny, outcome.messages().get(0));
        assertFalse(outcome.messages().get(1) == olderLarge);
        assertFalse(outcome.messages().get(2) == middleLarge);
        assertSame(newestLarge, outcome.messages().get(3));
    }

    /** Asserts every UTF-16 code unit in the string forms valid scalar values. */
    private static void assertNoLoneSurrogates(String text) {
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (Character.isHighSurrogate(ch)) {
                assertTrue(
                        index + 1 < text.length() && Character.isLowSurrogate(text.charAt(index + 1)),
                        "Found dangling high surrogate at index " + index);
                index++;
            } else {
                assertFalse(
                        Character.isLowSurrogate(ch),
                        "Found dangling low surrogate at index " + index);
            }
        }
    }
}
