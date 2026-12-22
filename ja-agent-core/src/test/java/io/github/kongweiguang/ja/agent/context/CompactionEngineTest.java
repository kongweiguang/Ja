/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.governance.BudgetTracker;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.SystemMessage;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.RetryContext;
import io.github.kongweiguang.ja.ai.spi.RetryDecision;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies Tier 2 planning, rendering, deterministic/model summarization, and net token-gain gating.
 *
 * @author kongweiguang
 */
class CompactionEngineTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final TokenEstimator estimator = new DefaultTokenEstimator();
    private final CompactionPlanner planner = new CompactionPlanner();

    /** Verifies 3 consecutive compactions remain eligible for previously retained turns (Bug 1). */
    @Test
    void supportsThreeConsecutiveCompactionsAcrossEffectiveHistory() {
        List<SessionEntry> entries = new ArrayList<>();
        String parent = null;
        long rev = 0L;

        // Seed 6 full turns with substantial text so each compaction yields real token savings.
        for (int turn = 1; turn <= 6; turn++) {
            String uId = "u" + turn;
            entries.add(entry(uId, parent, ++rev, UserMessage.text(
                    "turn-" + turn + " " + "user detail ".repeat(80))));
            parent = uId;
            String aId = "a" + turn;
            entries.add(entry(aId, parent, ++rev, assistant(
                    "answer-" + turn + " " + "assistant detail ".repeat(80))));
            parent = aId;
        }

        ContextBudget budget = new ContextBudget(1_200, 100, 0.50, 2);
        ContextPolicy policy = ContextPolicy.fromBudget(budget);
        SummaryGenerator conciseModelStub = new SummaryGenerator() {
            @Override
            public String summarize(List<Message> messages) {
                return "summary";
            }

            @Override
            public SummaryOutput summarize(SummaryInput input, CancellationToken token) {
                int seq = input.previousSummary() == null ? 1 : input.previousSummary().split("step").length;
                return new SummaryOutput("step-" + seq + " summary", "model", new Usage(100, 20, 0, 0, 0, 120));
            }
        };
        DefaultCompactionStrategy strategy = new DefaultCompactionStrategy(estimator, conciseModelStub);

        String previousCompactionId = null;
        for (int round = 1; round <= 3; round++) {
            SessionTree tree = treeOf(entries, rev, parent);
            CompactionOutcome result = strategy.compact(
                    tree,
                    policy,
                    CompactionRequest.manual("focus round " + round),
                    0L,
                    1_000L,
                    EstimateSource.HEURISTIC,
                    CancellationToken.none());
            assertEquals(CompactionStatus.APPLIED, result.status(),
                    "Expected round " + round + " to compact, got " + result);
            assertNotNull(result.payload());
            CompactionPayload payload = result.payload();
            assertEquals(CompactionDetails.CURRENT_VERSION, payload.details().version());
            assertEquals("MANUAL", payload.details().trigger());
            assertEquals("model", payload.details().strategy());
            assertEquals(previousCompactionId, payload.details().previousCompactionId());
            assertEquals("focus round " + round, payload.details().customInstructions());
            assertTrue(payload.tokensAfter() < payload.tokensBefore());
            assertTrue(result.summaryUsage().totalTokens() > 0L);

            String cId = "c" + round;
            entries.add(SessionEntry.compaction(
                    cId, "s", parent, ++rev, payload, NOW.plusSeconds(rev)));
            parent = cId;
            previousCompactionId = cId;

            // Append one new turn before the next compaction round.
            String uId = "u-extra-" + round;
            entries.add(entry(uId, parent, ++rev, UserMessage.text(
                    "extra-" + round + " " + "new work ".repeat(80))));
            parent = uId;
            String aId = "a-extra-" + round;
            entries.add(entry(aId, parent, ++rev, assistant(
                    "extra-ans-" + round + " " + "new result ".repeat(80))));
            parent = aId;
        }
    }

    /** Verifies a single user turn with 15 sequential tool exchanges triggers Split-Turn compaction (Bug 2). */
    @Test
    void splitsOversizedSingleTurnAcrossCompletedToolExchanges() {
        List<SessionEntry> entries = new ArrayList<>();
        String parent = null;
        long rev = 0L;

        entries.add(entry("u1", parent, ++rev, UserMessage.text("Analyze all 15 modules")));
        parent = "u1";
        for (int i = 1; i <= 15; i++) {
            String callId = "call-" + i;
            String aId = "a-" + i;
            entries.add(entry(aId, parent, ++rev, assistant(
                    "Checking module " + i, ToolCall.of(callId, "read_module", JsonObject.builder().put("id", i).build()))));
            parent = aId;
            String rId = "r-" + i;
            entries.add(entry(rId, parent, ++rev, toolResult(
                    callId, "read_module", "module-" + i + " " + "output line ".repeat(60), false)));
            parent = rId;
        }

        SessionTree tree = treeOf(entries, rev, parent);
        ContextBudget budget = new ContextBudget(1_500, 100, 0.70, 4);
        ContextPolicy policy = new ContextPolicy(
                budget, true, 100, 500, 0.55, 200, 256, 4, true, true, 1);

        CompactionPlanner.PlanOutcome outcome = planner.plan(
                tree, policy, estimator, CompactionTrigger.THRESHOLD, 0L, 5_000L, EstimateSource.HEURISTIC);

        assertTrue(outcome instanceof CompactionPlanner.PlanOutcome.Planned);
        CompactionPlanner.CompactionPlan plan = ((CompactionPlanner.PlanOutcome.Planned) outcome).plan();
        assertTrue(plan.splitTurn());
        assertTrue(plan.removedMessages().isEmpty());
        assertFalse(plan.turnPrefixMessages().isEmpty());
        assertTrue(plan.turnPrefixMessages().getFirst() instanceof UserMessage);
        assertTrue(plan.firstKeptEntryId().startsWith("a-"));
        assertTrue(CompactionPlanner.isSafePartition(
                plan.turnPrefixMessages(),
                plan.retainedEntries().stream()
                        .map(e -> ContextProjection.decodePersistedMessage(e.payload(), null, false))
                        .toList()));
    }

    /** Verifies a tool call retained before an older compaction marker stays paired with its result after it (Bug 1b). */
    @Test
    void pairsToolCallAcrossPreviousCompactionMarker() {
        List<SessionEntry> entries = new ArrayList<>();
        entries.add(entry("u0", null, 1, UserMessage.text("old turn")));
        entries.add(entry("a0", "u0", 2, assistant("calling", ToolCall.of("c-cross", "lookup", JsonObject.empty()))));
        // Previous compaction retained a0 (leaving c-cross open across the compaction boundary).
        CompactionPayload prev = new CompactionPayload("a0", "prior summary", 500, 200);
        entries.add(SessionEntry.compaction("c1", "s", "a0", 3, prev, NOW.plusSeconds(3)));
        entries.add(entry("r0", "c1", 4, toolResult("c-cross", "lookup", "result " + "data ".repeat(80), false)));
        entries.add(entry("u1", "r0", 5, UserMessage.text("recent turn " + "text ".repeat(80))));
        entries.add(entry("a1", "u1", 6, assistant("final answer " + "text ".repeat(80))));

        SessionTree tree = treeOf(entries, 6, "a1");
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(600, 40, 0.50, 1));

        CompactionPlanner.PlanOutcome outcome = planner.plan(
                tree, policy, estimator, CompactionTrigger.THRESHOLD, 0L, 1_000L, EstimateSource.HEURISTIC);

        assertTrue(outcome instanceof CompactionPlanner.PlanOutcome.Planned);
        CompactionPlanner.CompactionPlan plan = ((CompactionPlanner.PlanOutcome.Planned) outcome).plan();
        assertEquals("c1", plan.previousCompactionId());
        assertEquals("prior summary", plan.previousSummary());
        // Must NOT cut between a0 and r0: both must stay together in removedMessages.
        assertEquals("u1", plan.firstKeptEntryId());
        assertEquals(2, plan.removedMessages().size());
        assertTrue(plan.removedMessages().get(0) instanceof AssistantMessage);
        assertTrue(plan.removedMessages().get(1) instanceof ToolResultMessage);
    }

    /** Verifies attachment metadata token budgets are counted without decoding binary payloads (Bug 5). */
    @Test
    void countsAttachmentMetadataTokensWithoutDecodingPayloads() {
        AttachmentRef imageRef = new AttachmentRef(
                "att-1", MediaModality.IMAGE, "image/png", "photo.png", 2048, "a".repeat(64));
        UserMessage rawUser = new UserMessage(List.of(
                TextContent.of("See attached"),
                new ImageContent("AQIDBA==", "image/png")), NOW);
        JsonObject persistedUser = MessageCodec.toJson(rawUser, attachment -> imageRef);
        SessionEntry e1 = new SessionEntry("e1", "s", null, 1, EntryType.MESSAGE, persistedUser, NOW);
        SessionEntry e2 = entry("e2", "e1", 2, assistant("Noted the image."));
        SessionEntry e3 = entry("e3", "e2", 3, UserMessage.text("next question"));
        SessionEntry e4 = entry("e4", "e3", 4, assistant("next answer"));
        SessionTree tree = treeOf(List.of(e1, e2, e3, e4), 4, "e4");

        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(4_000, 200, 0.50, 1));
        CompactionPlanner.PlanOutcome outcome = planner.plan(
                tree, policy, estimator, CompactionTrigger.THRESHOLD, 0L, 3_000L, EstimateSource.HEURISTIC);

        assertTrue(outcome instanceof CompactionPlanner.PlanOutcome.Planned);
        CompactionPlanner.CompactionPlan plan = ((CompactionPlanner.PlanOutcome.Planned) outcome).plan();
        assertEquals(1_024L, plan.attachmentTokensBefore());
        assertTrue(plan.tokensBefore() > 1_024L);
    }

    /** Verifies ALREADY_COMPACTED skips manual/threshold when tip is a compaction entry, while overflow proceeds. */
    @Test
    void handlesAlreadyCompactedTipForManualVsOverflow() {
        List<SessionEntry> entries = new ArrayList<>();
        entries.add(entry("u1", null, 1, UserMessage.text("a ".repeat(100))));
        entries.add(entry("a1", "u1", 2, assistant("b ".repeat(100))));
        entries.add(entry("u2", "a1", 3, UserMessage.text("c ".repeat(100))));
        entries.add(entry("a2", "u2", 4, assistant("d ".repeat(100))));
        CompactionPayload boundary = new CompactionPayload("u2", "sum", 500, 200);
        entries.add(SessionEntry.compaction("c1", "s", "a2", 5, boundary, NOW.plusSeconds(5)));

        SessionTree tree = treeOf(entries, 5, "c1");
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(500, 50, 0.50, 2));

        CompactionPlanner.PlanOutcome manual = planner.plan(
                tree, policy, estimator, CompactionTrigger.MANUAL, 0L, 1_000L, EstimateSource.HEURISTIC);
        assertEquals(
                new CompactionPlanner.PlanOutcome.NoPlan(CompactionOutcome.SkipReason.ALREADY_COMPACTED),
                manual);

        CompactionPlanner.PlanOutcome overflow = planner.plan(
                tree, policy, estimator, CompactionTrigger.OVERFLOW, 0L, 1_000L, EstimateSource.HEURISTIC);
        assertTrue(overflow instanceof CompactionPlanner.PlanOutcome.Planned);
    }

    /** Verifies SummaryTranscriptRenderer includes tool metadata and attachments while excluding thinking/signatures. */
    @Test
    void transcriptRendererFormatsRolesAndExcludesThinkingAndSignatures() {
        UserMessage user = new UserMessage(List.of(
                new TextContent("Inspect report", "opaque-text-sig"),
                new DocumentContent("YQ==", "text/plain", "notes.txt"),
                new ImageContent("AQID", "image/png")));
        AssistantMessage assistant = new AssistantMessage(
                List.of(
                        new ThinkingContent("SECRET_THOUGHT", "opaque-thinking-sig", false),
                        new TextContent("Calling tools", "opaque-assistant-sig"),
                        ToolCall.of("c1", "read_file", JsonObject.builder().put("path", "/tmp/a").build()),
                        ToolCall.invalid("c2", "bad_tool", "bad json")),
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);
        ToolResultMessage errResult = toolResult("c1", "read_file", "permission denied", true);
        SystemMessage system = SystemMessage.of("sys note");

        String rendered = SummaryTranscriptRenderer.render(List.of(user, assistant, errResult, system));

        assertTrue(rendered.contains("[User]: Inspect report"));
        assertTrue(rendered.contains("[Attachment: text/plain, notes.txt,"));
        assertTrue(rendered.contains("[Attachment: image/png,"));
        assertTrue(rendered.contains("[Assistant]: Calling tools"));
        assertTrue(rendered.contains("[Assistant Tool Call]: read_file({\"path\":\"/tmp/a\"})"));
        assertTrue(rendered.contains("[Assistant Tool Call]: bad_tool([invalid arguments])"));
        assertTrue(rendered.contains("[Tool Result | read_file | ERROR]: permission denied"));
        assertTrue(rendered.contains("[System]: sys note"));
        assertFalse(rendered.contains("SECRET_THOUGHT"));
        assertFalse(rendered.contains("opaque-text-sig"));
        assertFalse(rendered.contains("opaque-thinking-sig"));
        assertFalse(rendered.contains("opaque-assistant-sig"));
    }

    /** Verifies deterministic summary preserves Goal, Tool Outcomes (with ERROR), and recent tail excerpt. */
    @Test
    void deterministicSummaryPreservesGoalToolOutcomesAndTail() {
        List<Message> messages = new ArrayList<>();
        messages.add(UserMessage.text("INITIAL_GOAL: migrate database"));
        messages.add(assistant("working", ToolCall.of("c1", "run_sql", JsonObject.empty())));
        messages.add(toolResult("c1", "run_sql", "syntax error on line 9", true));
        for (int i = 0; i < 40; i++) {
            messages.add(assistant("padding-" + i + " " + "filler ".repeat(30)));
        }
        messages.add(UserMessage.text("LATEST_DECISION: rollback v2"));

        SummaryOutput output = new DeterministicSummaryGenerator()
                .summarize(
                        new SummaryInput(null, messages, 1_000, 4_000),
                        CancellationToken.none());

        assertEquals("deterministic", output.strategy());
        assertEquals(Usage.ZERO, output.usage());
        assertTrue(output.summary().length() <= 4_000);
        assertTrue(output.summary().contains("## Goal"));
        assertTrue(output.summary().contains("INITIAL_GOAL: migrate database"));
        assertTrue(output.summary().contains("## Tool Outcomes"));
        assertTrue(output.summary().contains("run_sql"));
        assertTrue(output.summary().contains("ERROR"));
        assertTrue(output.summary().contains("## Recent Context"));
        assertTrue(output.summary().contains("LATEST_DECISION: rollback v2"));
    }

    /** Verifies ModelSummaryGenerator sends structured iterative split prompts, chunks, and accumulates usage. */
    @Test
    void modelSummaryGeneratorChunksRollsAndAccumulatesUsage() {
        List<CompletionRequest> captured = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                captured.add(request);
                int idx = callCount.incrementAndGet();
                return completedStream(assistantWithUsage(
                        "## Goal\nchunk-summary-" + idx,
                        StopReason.STOP,
                        new Usage(100, 25, 0, 0, 0, 125)), sink);
            }
        };

        List<Message> history = new ArrayList<>();
        history.add(assistant("calling", ToolCall.of("c1", "fetch", JsonObject.builder().put("u", "x").build())));
        history.add(toolResult("c1", "fetch", "payload-1 " + "a".repeat(900), false));
        history.add(assistant("mid " + "b".repeat(900)));
        history.add(assistant("late " + "c".repeat(900)));
        List<Message> turnPrefix = List.of(UserMessage.text("split turn request"));

        SummaryInput input = new SummaryInput(
                "older summary", history, turnPrefix, "keep error codes", 256, 1_000, true);
        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                provider, ModelRef.mock("m"), ThinkingLevel.OFF);

        SummaryOutput output = generator.summarize(input, CancellationToken.none());

        assertEquals("model", output.strategy());
        assertTrue(captured.size() >= 2 && captured.size() <= ModelSummaryGenerator.DEFAULT_MAX_CALLS);
        assertEquals(100L * captured.size(), output.usage().inputTokens());
        assertEquals(25L * captured.size(), output.usage().outputTokens());

        for (CompletionRequest req : captured) {
            assertEquals(256, req.maxTokens());
            assertEquals("none", req.metadata().get("ja.cacheRetention"));
            assertTrue(req.tools().isEmpty());
            String userText = ((TextContent) ((UserMessage) req.messages().getFirst())
                    .content()
                    .getFirst()).text();
            assertTrue(userText.contains("<previous-summary>"));
            assertTrue(userText.contains("Additional user focus: keep error codes"));
        }
        String firstUser = ((TextContent) ((UserMessage) captured.getFirst().messages().getFirst())
                .content()
                .getFirst()).text();
        assertTrue(firstUser.contains("older summary"));
        String lastUser = ((TextContent) ((UserMessage) captured.getLast().messages().getFirst())
                .content()
                .getFirst()).text();
        assertTrue(lastUser.contains("<split-turn-prefix>"));
        assertTrue(captured.getLast().systemPrompt().contains("## Current Turn (Split)"));
        assertTrue(captured.stream().anyMatch(req -> ((TextContent) ((UserMessage) req.messages().getFirst())
                .content()
                .getFirst()).text().contains("[Assistant Tool Call]: fetch(")));
    }

    /** Verifies invalid model summary responses fall back to deterministic while preserving usage. */
    @Test
    void modelSummaryGeneratorRejectsLengthErrorToolCallsAndBlank() {
        List<AssistantMessage> badResponses = List.of(
                assistantWithUsage("partial", StopReason.LENGTH, new Usage(50, 10, 0, 0, 0, 60)),
                assistantWithUsage("boom", StopReason.ERROR, new Usage(40, 0, 0, 0, 0, 40)),
                assistantWithUsage("   ", StopReason.STOP, new Usage(30, 1, 0, 0, 0, 31)),
                new AssistantMessage(
                        List.of(
                                TextContent.of("try calling"),
                                ToolCall.of("t1", "shell", JsonObject.empty())),
                        ModelApi.MOCK,
                        "mock",
                        "m",
                        null,
                        new Usage(20, 5, 0, 0, 0, 25),
                        StopReason.TOOL_USE,
                        null,
                        NOW,
                        Duration.ZERO));

        for (AssistantMessage bad : badResponses) {
            ModelProvider provider = new ModelProvider() {
                @Override
                public String api() {
                    return ModelApi.MOCK;
                }

                @Override
                public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                        CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                    return completedStream(bad, sink);
                }
            };
            ModelSummaryGenerator generator = new ModelSummaryGenerator(
                    provider, ModelRef.mock("m"), ThinkingLevel.OFF);
            SummaryOutput output = generator.summarize(
                    new SummaryInput(null, List.of(UserMessage.text("hello")), 200, 2_000),
                    CancellationToken.none());
            assertEquals("deterministic-fallback", output.strategy());
            assertEquals(bad.usage(), output.usage());
            assertTrue(output.summary().contains("## Goal"));
        }
    }

    /** Verifies cancellation propagates immediately without invoking deterministic fallback. */
    @Test
    void modelSummaryGeneratorPropagatesCancellationWithoutFallback() {
        AtomicBoolean fallbackInvoked = new AtomicBoolean();
        SummaryGenerator trackingFallback = messages -> {
            fallbackInvoked.set(true);
            return "should never run";
        };
        ModelProvider abortProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                return completedStream(assistantWithUsage("cut", StopReason.ABORTED, Usage.ZERO), sink);
            }
        };

        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                abortProvider, ModelRef.mock("m"), ThinkingLevel.OFF, trackingFallback, 4);
        JaException aborted = assertThrows(
                JaException.class,
                () -> generator.summarize(
                        new SummaryInput(null, List.of(UserMessage.text("hi")), 200, 2_000),
                        CancellationToken.none()));
        assertEquals(JaErrorCode.CANCELLED, aborted.errorCode());
        assertFalse(fallbackInvoked.get());

        CancellationToken preCancelled = new CancellationToken() {
            @Override
            public boolean isCancelled() {
                return true;
            }

            @Override
            public String reason() {
                return "user abort";
            }

            @Override
            public AutoCloseable onCancel(Runnable callback) {
                return () -> {
                };
            }
        };
        JaException cancelled = assertThrows(
                JaException.class,
                () -> generator.summarize(
                        new SummaryInput(null, List.of(UserMessage.text("hi")), 200, 2_000),
                        preCancelled));
        assertEquals(JaErrorCode.CANCELLED, cancelled.errorCode());
        assertFalse(fallbackInvoked.get());
    }

    /** Verifies the net token gain gate rejects non-shrinking summaries for every trigger type. */
    @Test
    void netTokenGainGateRejectsNonReducingSummary() {
        List<SessionEntry> entries = List.of(
                entry("u1", null, 1, UserMessage.text("short-1")),
                entry("a1", "u1", 2, assistant("ans-1")),
                entry("u2", "a1", 3, UserMessage.text("short-2")),
                entry("a2", "u2", 4, assistant("ans-2")));
        SessionTree tree = treeOf(entries, 4, "a2");
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(200, 20, 0.50, 1));
        SummaryGenerator bloated = messages -> "bloated summary ".repeat(40);
        DefaultCompactionStrategy strategy = new DefaultCompactionStrategy(estimator, bloated);

        for (CompactionTrigger trigger : CompactionTrigger.values()) {
            CompactionOutcome result = strategy.compact(
                    tree,
                    policy,
                    new CompactionRequest(trigger, null, null),
                    0L,
                    500L,
                    EstimateSource.HEURISTIC,
                    CancellationToken.none());
            assertEquals(CompactionStatus.SKIPPED, result.status());
            assertEquals(CompactionOutcome.SkipReason.NO_TOKEN_GAIN.name(), result.reason());
            assertNull(result.payload());
            assertNotNull(result.summaryUsage());
        }
    }

    /** Verifies P1-11: multi-chunk summaries reserve and settle each call against the summary model. */
    @Test
    void modelSummaryGeneratorReservesAndSettlesPerChunkAgainstSummaryModel() {
        ModelRef summaryModel = ModelRef.mock("summary-cheap");
        ModelRef primaryModel = ModelRef.mock("primary-expensive");
        AtomicInteger callCount = new AtomicInteger();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                int idx = callCount.incrementAndGet();
                return completedStream(assistantWithUsage(
                        "## Goal\nchunk-" + idx,
                        StopReason.STOP,
                        new Usage(10, 5, 0, 0, 0, 15)), sink);
            }
        };
        CostEstimator estimatorByModel = (model, usage) -> {
            if (summaryModel.equals(model)) {
                return Optional.of(new MoneyAmount(BigDecimal.valueOf(usage.totalTokens()), "USD"));
            }
            if (primaryModel.equals(model)) {
                return Optional.of(new MoneyAmount(BigDecimal.valueOf(usage.totalTokens() * 100L), "USD"));
            }
            return Optional.empty();
        };
        BudgetTracker tracker = new BudgetTracker(
                RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build(),
                RunAccounting.ZERO,
                estimatorByModel,
                null,
                NOW);

        List<Message> history = List.of(
                assistant("first " + "a".repeat(900)),
                assistant("second " + "b".repeat(900)),
                assistant("third " + "c".repeat(900)));
        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                provider, summaryModel, ThinkingLevel.OFF);
        SummaryOutput output = generator.summarize(
                new SummaryInput(null, history, List.of(), null, 256, 1_000, false),
                tracker,
                CancellationToken.none());

        assertEquals("model", output.strategy());
        assertEquals(summaryModel, generator.model());
        assertTrue(callCount.get() >= 2);
        RunAccounting settled = tracker.snapshot(null);
        assertEquals(callCount.get(), settled.modelCalls());
        assertEquals(Usage.ZERO, settled.reservedUsage());
        assertEquals(0, BigDecimal.valueOf(15L * callCount.get()).compareTo(settled.estimatedCost().amount()));
        assertFalse(settled.unknownUsagePresent());
    }

    /** Verifies P1-11: unpriced summary model fails fast under REQUIRE_PRICING without calling provider. */
    @Test
    void modelSummaryGeneratorEnforcesRequirePricingAndPropagatesThroughCompaction() {
        ModelRef summaryModel = ModelRef.mock("unpriced-summary");
        AtomicInteger calls = new AtomicInteger();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                calls.incrementAndGet();
                return completedStream(assistantWithUsage("ok", StopReason.STOP, Usage.ZERO), sink);
            }
        };
        BudgetTracker tracker = new BudgetTracker(
                RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build(),
                RunAccounting.ZERO,
                CostEstimator.none(),
                null,
                NOW);
        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                provider, summaryModel, ThinkingLevel.OFF);

        JaException direct = assertThrows(
                JaException.class,
                () -> generator.summarize(
                        new SummaryInput(null, List.of(UserMessage.text("hello")), 200, 2_000),
                        tracker,
                        CancellationToken.none()));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, direct.errorCode());
        assertEquals(0, calls.get());

        List<SessionEntry> entries = List.of(
                entry("u1", null, 1, UserMessage.text("old ".repeat(60))),
                entry("a1", "u1", 2, assistant("ans ".repeat(60))),
                entry("u2", "a1", 3, UserMessage.text("new")),
                entry("a2", "u2", 4, assistant("done")));
        DefaultCompactionStrategy strategy = new DefaultCompactionStrategy(estimator, generator);
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(2_000, 100, 0.50, 1));
        JaException viaStrategy = assertThrows(
                JaException.class,
                () -> strategy.compact(
                        treeOf(entries, 4, "a2"),
                        policy,
                        CompactionRequest.manual(),
                        0L,
                        1_500L,
                        EstimateSource.HEURISTIC,
                        tracker,
                        CancellationToken.none()));
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, viaStrategy.errorCode());
        assertEquals(0, calls.get());
    }

    /** Verifies P1-11: ambiguous summary failures mark unknown while pre-bill rejections release. */
    @Test
    void modelSummaryGeneratorMarksUnknownOnTransportFailureAndReleasesOnPreBillFailure() {
        ModelRef summaryModel = ModelRef.mock("summary-priced");
        CostEstimator flatPricing = (model, usage) ->
                Optional.of(new MoneyAmount(BigDecimal.ONE, "USD"));

        ModelProvider ambiguousProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw JaException.providerError("connection dropped", true, 502, null);
            }
        };
        BudgetTracker unknownTracker = new BudgetTracker(
                RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build(),
                RunAccounting.ZERO,
                flatPricing,
                null,
                NOW);
        SummaryOutput unknownFallback = new ModelSummaryGenerator(
                ambiguousProvider, summaryModel, ThinkingLevel.OFF)
                .summarize(
                        new SummaryInput(null, List.of(UserMessage.text("hello")), 200, 2_000),
                        unknownTracker,
                        CancellationToken.none());
        assertEquals("deterministic-fallback", unknownFallback.strategy());
        assertTrue(unknownTracker.snapshot(null).unknownUsagePresent());
        assertEquals(Usage.ZERO, unknownTracker.snapshot(null).reservedUsage());

        ModelProvider preBillProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw JaException.rateLimited("quota rejected", 429, null);
            }
        };
        BudgetTracker releaseTracker = new BudgetTracker(
                RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build(),
                RunAccounting.ZERO,
                flatPricing,
                null,
                NOW);
        SummaryOutput releaseFallback = new ModelSummaryGenerator(
                preBillProvider, summaryModel, ThinkingLevel.OFF)
                .summarize(
                        new SummaryInput(null, List.of(UserMessage.text("hello")), 200, 2_000),
                        releaseTracker,
                        CancellationToken.none());
        assertEquals("deterministic-fallback", releaseFallback.strategy());
        assertFalse(releaseTracker.snapshot(null).unknownUsagePresent());
        assertEquals(Usage.ZERO, releaseTracker.snapshot(null).reservedUsage());
    }

    /** Verifies P1-R8: Start-only stalled summary stream terminates promptly at ttftTimeout with NETWORK_TIMEOUT. */
    @Test
    void modelSummaryGeneratorTerminatesPromptlyAtTtftTimeoutOnStartOnlyStream() {
        AtomicBoolean fallbackInvoked = new AtomicBoolean();
        SummaryGenerator trackingFallback = messages -> {
            fallbackInvoked.set(true);
            return "fallback should not run on TTFT timeout";
        };
        ModelProvider stalledProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                sink.accept(new AssistantMessageEvent.Start(assistantWithUsage("", StopReason.STOP, Usage.ZERO)));
                return new DefaultEventStream<>();
            }
        };
        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                stalledProvider, ModelRef.mock("summary-stalled"), ThinkingLevel.OFF, trackingFallback, 2);
        DefaultCompactionStrategy strategy = new DefaultCompactionStrategy(estimator, generator);
        List<SessionEntry> entries = List.of(
                entry("u1", null, 1, UserMessage.text("old ".repeat(60))),
                entry("a1", "u1", 2, assistant("ans ".repeat(60))),
                entry("u2", "a1", 3, UserMessage.text("new")),
                entry("a2", "u2", 4, assistant("done")));
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(2_000, 100, 0.50, 1));

        long startNanos = System.nanoTime();
        JaException timeout = assertThrows(
                JaException.class,
                () -> strategy.compact(
                        treeOf(entries, 4, "a2"),
                        policy,
                        CompactionRequest.manual(),
                        0L,
                        1_500L,
                        EstimateSource.HEURISTIC,
                        null,
                        Instant.now().plusSeconds(10L),
                        Duration.ofMillis(80L),
                        CancellationToken.none()));
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
        assertEquals(JaErrorCode.NETWORK_TIMEOUT, timeout.errorCode());
        assertFalse(fallbackInvoked.get());
        assertTrue(elapsedMillis < 2_000L, "Expected prompt TTFT abort, took " + elapsedMillis + "ms");
    }

    /** Verifies P1-09: empty TextDelta frames do not disarm the TTFT watchdog. */
    @Test
    void modelSummaryGeneratorIgnoresEmptyTextDeltaForTtftWatchdog() {
        assertEmptyDeltaDoesNotDisarmTtftWatchdog(false);
    }

    /** Verifies P1-09: empty ThinkingDelta frames do not disarm the TTFT watchdog. */
    @Test
    void modelSummaryGeneratorIgnoresEmptyThinkingDeltaForTtftWatchdog() {
        assertEmptyDeltaDoesNotDisarmTtftWatchdog(true);
    }

    /** Runs a stalled summary stream emitting only Start and an empty delta and asserts prompt TTFT timeout. */
    private void assertEmptyDeltaDoesNotDisarmTtftWatchdog(boolean thinkingDelta) {
        AtomicBoolean fallbackInvoked = new AtomicBoolean();
        SummaryGenerator trackingFallback = messages -> {
            fallbackInvoked.set(true);
            return "fallback should not run on empty-delta TTFT timeout";
        };
        AssistantMessage partial = assistantWithUsage("", StopReason.STOP, Usage.ZERO);
        ModelProvider stalledProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                sink.accept(new AssistantMessageEvent.Start(partial));
                if (thinkingDelta) {
                    sink.accept(new AssistantMessageEvent.ThinkingDelta(0, "", partial));
                } else {
                    sink.accept(new AssistantMessageEvent.TextDelta(0, "", partial));
                }
                return new DefaultEventStream<>();
            }
        };
        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                stalledProvider, ModelRef.mock("summary-empty-delta"), ThinkingLevel.OFF, trackingFallback, 2);
        DefaultCompactionStrategy strategy = new DefaultCompactionStrategy(estimator, generator);
        List<SessionEntry> entries = List.of(
                entry("u1", null, 1, UserMessage.text("old ".repeat(60))),
                entry("a1", "u1", 2, assistant("ans ".repeat(60))),
                entry("u2", "a1", 3, UserMessage.text("new")),
                entry("a2", "u2", 4, assistant("done")));
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(2_000, 100, 0.50, 1));

        long startNanos = System.nanoTime();
        JaException timeout = assertThrows(
                JaException.class,
                () -> strategy.compact(
                        treeOf(entries, 4, "a2"),
                        policy,
                        CompactionRequest.manual(),
                        0L,
                        1_500L,
                        EstimateSource.HEURISTIC,
                        null,
                        Instant.now().plusSeconds(10L),
                        Duration.ofMillis(80L),
                        CancellationToken.none()));
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
        assertEquals(JaErrorCode.NETWORK_TIMEOUT, timeout.errorCode());
        assertFalse(fallbackInvoked.get());
        assertTrue(elapsedMillis < 2_000L, "Expected prompt TTFT abort, took " + elapsedMillis + "ms");
    }

    /** Verifies P1-R8: summary provider receives request deadline and stops retry when Retry-After exceeds it. */
    @Test
    void modelSummaryGeneratorPropagatesDeadlineAndStopsRetryBeyondRemainingDeadline() {
        Instant deadline = Instant.now().plusSeconds(2L);
        AtomicReference<Instant> observedDeadline = new AtomicReference<>();
        AtomicReference<RetryDecision> observedDecision = new AtomicReference<>();
        AtomicInteger attempts = new AtomicInteger();
        RetryPolicy retryPolicy = RetryPolicy.exponential(
                3, Duration.ofMillis(10L), Duration.ofSeconds(5L));

        ModelProvider retryAwareProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                int attempt = attempts.incrementAndGet();
                observedDeadline.set(request.deadline());
                JaException rateLimit = JaException.rateLimited(
                        "rate limited", 429, Duration.ofSeconds(10L));
                Duration remaining = request.deadline() == null
                        ? null
                        : Duration.between(Instant.now(), request.deadline());
                RetryDecision decision = retryPolicy.evaluate(
                        new RetryContext(attempt, rateLimit, false, remaining, Instant.now()));
                observedDecision.set(decision);
                throw rateLimit;
            }
        };

        ModelSummaryGenerator generator = new ModelSummaryGenerator(
                retryAwareProvider, ModelRef.mock("summary-deadline"), ThinkingLevel.OFF);
        SummaryOutput output = generator.summarize(
                new SummaryInput(null, List.of(UserMessage.text("hello")), 200, 2_000),
                null,
                deadline,
                Duration.ofSeconds(5L),
                CancellationToken.none());

        assertEquals(deadline, observedDeadline.get());
        assertNotNull(observedDecision.get());
        assertFalse(observedDecision.get().retry());
        assertEquals(1, attempts.get());
        assertEquals("deterministic-fallback", output.strategy());
    }

    /** Builds a session tree rooted at session {@code s}. */
    private static SessionTree treeOf(List<SessionEntry> entries, long version, String tipId) {
        return new SessionTree(
                new SessionSnapshot(SessionKey.of("s"), version, tipId, null, "title", Map.of(), NOW, NOW, null),
                entries);
    }

    /** Creates one message entry. */
    private static SessionEntry entry(String id, String parentId, long revision, Message message) {
        return SessionEntry.message(id, "s", parentId, revision, message, NOW.plusSeconds(revision));
    }

    /** Creates a mock assistant message with optional tool calls. */
    private static AssistantMessage assistant(String text, ToolCall... calls) {
        List<ContentBlock> content = new ArrayList<>();
        if (text != null && !text.isBlank()) {
            content.add(TextContent.of(text));
        }
        content.addAll(List.of(calls));
        return new AssistantMessage(
                content,
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                Usage.ZERO,
                calls.length == 0 ? StopReason.STOP : StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);
    }

    /** Creates a mock assistant message with explicit stop reason and usage. */
    private static AssistantMessage assistantWithUsage(String text, StopReason stopReason, Usage usage) {
        return new AssistantMessage(
                List.of(TextContent.of(text)),
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                usage,
                stopReason,
                null,
                NOW,
                Duration.ZERO);
    }

    /** Creates one tool result message. */
    private static ToolResultMessage toolResult(String callId, String name, String text, boolean isError) {
        return new ToolResultMessage(
                callId, name, List.of(TextContent.of(text)), isError, NOW, Duration.ZERO);
    }

    /** Wraps one completed assistant message into an already-completed event stream. */
    private static EventStream<AssistantMessageEvent, AssistantMessage> completedStream(
            AssistantMessage message, ModelEventSink sink) {
        ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
        AssistantMessageEvent.Done done =
                new AssistantMessageEvent.Done(message.stopReason(), message);
        safeSink.accept(done);
        DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
        stream.complete(done, message);
        return stream;
    }
}
