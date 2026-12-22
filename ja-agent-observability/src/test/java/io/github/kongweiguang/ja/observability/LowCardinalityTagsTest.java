/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.EXPIRES;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.accountingWithCost;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.openBatch;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingApprovalItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.resolvedApprovalItem;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.runKey;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.unlimitedBudget;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionKind;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.observability.infrastructure.LowCardinalityTags;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies every tag normalizer, OTel {@code gen_ai.*} constants, and proves that 10,000 distinct
 * identities and unlisted MCP tool names keep Micrometer meter cardinality strictly constant.
 *
 * @author kongweiguang
 */
class LowCardinalityTagsTest {

    private static final Set<String> ALLOWED_TAG_KEYS = Set.of(
            "outcome",
            "provider",
            "api",
            "kind",
            "tool",
            "strategy",
            "reason",
            "decision",
            "trigger",
            "source",
            "currency",
            "unknown_usage",
            "action",
            "disposition");

    /** Verifies OTel gen_ai.* semantic convention key constants match the specification. */
    @Test
    void exposesOtelGenAiSemanticConventionConstants() {
        assertEquals("gen_ai.system", LowCardinalityTags.GEN_AI_SYSTEM);
        assertEquals("gen_ai.request.model", LowCardinalityTags.GEN_AI_REQUEST_MODEL);
        assertEquals("gen_ai.operation.name", LowCardinalityTags.GEN_AI_OPERATION_NAME);
        assertEquals("gen_ai.usage.input_tokens", LowCardinalityTags.GEN_AI_USAGE_INPUT_TOKENS);
        assertEquals("gen_ai.usage.output_tokens", LowCardinalityTags.GEN_AI_USAGE_OUTPUT_TOKENS);
        assertEquals(
                "gen_ai.response.finish_reasons",
                LowCardinalityTags.GEN_AI_RESPONSE_FINISH_REASONS);
        assertEquals("gen_ai.tool.name", LowCardinalityTags.GEN_AI_TOOL_NAME);
        assertEquals("gen_ai.tool.call.id", LowCardinalityTags.GEN_AI_TOOL_CALL_ID);
    }

    /** Verifies fixed-vocabulary normalization and allowlist collapsing for every tag dimension. */
    @Test
    void normalizesAllTagDimensionsToBoundedValues() {
        LowCardinalityTags tags = new LowCardinalityTags(
                JaObservabilityOptions.builder()
                        .allowedProviders(" Gemini ")
                        .allowedToolNames(" Query_Orders ")
                        .build());

        assertEquals("gemini", tags.provider("GEMINI"));
        assertEquals("gemini", tags.provider(" gemini "));
        assertEquals("other", tags.provider("openai"));
        assertEquals("other", tags.provider("evil-provider-123"));
        assertEquals("other", tags.provider(null));
        assertEquals("other", tags.provider("  "));

        assertEquals("query_orders", tags.tool("query_orders"));
        assertEquals("query_orders", tags.tool(" Query_Orders "));
        assertEquals("other", tags.tool("mcp_private_refund_999"));

        assertEquals("openai-completions", tags.api("OpenAI_Completions"));
        assertEquals("openai-responses", tags.api("responses"));
        assertEquals("anthropic-messages", tags.api("anthropic-messages"));
        assertEquals("google-gemini", tags.api("google-gemini"));
        assertEquals("google-gemini", tags.api("gemini"));
        assertEquals("mock", tags.api("MOCK"));
        assertEquals("other", tags.api("https://evil.example/v1"));

        assertEquals("success", tags.outcome("completed"));
        assertEquals("success", tags.outcome("SUCCESS"));
        assertEquals("error", tags.outcome("failed"));
        assertEquals("cancelled", tags.outcome("canceled"));
        assertEquals("denied", tags.outcome("rejected"));
        assertEquals("expired", tags.outcome("expired"));
        assertEquals("other", tags.outcome("prompt: secret sk-123"));
        assertEquals("other", tags.outcome(null));

        assertEquals("input", tags.kind("input"));
        assertEquals("output", tags.kind("outputTokens"));
        assertEquals("reasoning", tags.kind("reasoning"));
        assertEquals("cache_read", tags.kind("cacheRead"));
        assertEquals("cache_write", tags.kind("cache-write"));
        assertEquals("total", tags.kind("total_tokens"));
        assertEquals("other", tags.kind("tenant-123"));

        assertEquals("native_json_schema", tags.strategy("NATIVE_JSON_SCHEMA"));
        assertEquals("tool_fallback", tags.strategy("tool-fallback"));
        assertEquals("auto", tags.strategy("AUTO"));
        assertEquals("other", tags.strategy("strict-schema"));

        assertEquals("schema_violation", tags.reason("schema_violation"));
        assertEquals("schema_violation", tags.reason("missing required field"));
        assertEquals("json_syntax", tags.reason("json_syntax"));
        assertEquals("decode_error", tags.reason("decode_error"));
        assertEquals("empty", tags.reason("empty"));
        assertEquals("other", tags.reason("secret value sk-live-12345"));

        assertEquals("applied", tags.compactionStatus(CompactionStatus.APPLIED));
        assertEquals("skipped", tags.compactionStatus(CompactionStatus.SKIPPED));
        assertEquals("failed", tags.compactionStatus(CompactionStatus.FAILED));
        assertEquals("cancelled", tags.compactionStatus(CompactionStatus.CANCELLED));
        assertEquals("unknown", tags.compactionStatus(null));

        assertEquals("no_token_gain", tags.compactionSkipReason("NO_TOKEN_GAIN"));
        assertEquals("other", tags.compactionSkipReason("arbitrary-secret"));

        assertEquals("chat", tags.operationName("CHAT"));
        assertEquals("execute_tool", tags.operationName("execute-tool"));
        assertEquals("other", tags.operationName("arbitrary"));

        assertEquals("stop", tags.finishReason("end_turn"));
        assertEquals("tool_calls", tags.finishReason("tool_use"));
        assertEquals("length", tags.finishReason("max_tokens"));
        assertEquals("aborted", tags.finishReason("aborted"));
        assertEquals("other", tags.finishReason("vendor-specific-999"));

        assertEquals("retry", tags.draftResetReason("model retry after stream glitch"));
        assertEquals("timeout", tags.draftResetReason("provider timeout"));
        assertEquals("model_fallback", tags.draftResetReason("model_fallback"));
        assertEquals("other", tags.draftResetReason("arbitrary secret"));

        assertEquals("self_correct", tags.loopGuardAction("SELF_CORRECT"));
        assertEquals("terminate", tags.loopGuardAction("TERMINATE"));
        assertEquals("other", tags.loopGuardAction("custom-999"));

        assertEquals("approval", tags.suspensionKind(SuspensionKind.APPROVAL));
        assertEquals("user_input", tags.suspensionKind(SuspensionKind.USER_INPUT));
        assertEquals("child_wait", tags.suspensionKind(SuspensionKind.CHILD_WAIT));
        assertEquals("other", tags.suspensionKind(null));

        assertEquals("approve", tags.decision(SuspensionKind.APPROVAL, ItemState.ANSWERED));
        assertEquals("answered", tags.decision(SuspensionKind.USER_INPUT, ItemState.ANSWERED));
        assertEquals("deny", tags.decision(SuspensionKind.APPROVAL, ItemState.DENIED));
        assertEquals("expired", tags.decision(SuspensionKind.CHILD_WAIT, ItemState.EXPIRED));
        assertEquals("cancelled", tags.decision(SuspensionKind.USER_INPUT, ItemState.CANCELLED));

        SuspensionItem approvedItem = resolvedApprovalItem(
                "item-1", 0, "query_orders", ItemState.ANSWERED, true, CREATED.plusMillis(1));
        assertEquals("approve", tags.decision(approvedItem));
        assertEquals("other", tags.decision((SuspensionItem) null));

        assertEquals("confirm_succeeded", tags.disposition(OutcomeDisposition.CONFIRM_SUCCEEDED));
        assertEquals("confirm_failed", tags.disposition(OutcomeDisposition.CONFIRM_FAILED));
        assertEquals("authorize_retry", tags.disposition(OutcomeDisposition.AUTHORIZE_RETRY));
        assertEquals("terminate_run", tags.disposition(OutcomeDisposition.TERMINATE_RUN));
        assertEquals("other", tags.disposition(null));

        assertEquals("usd", tags.currency("USD"));
        assertEquals("eur", tags.currency(" eur "));
        assertEquals("unknown", tags.currency(null));
        assertEquals("other", tags.currency("DOLLARS"));
        assertEquals("other", tags.currency("123"));
    }

    /** Verifies default tool allowlist maps every tool name to other. */
    @Test
    void defaultOptionsCollapseAllToolsToOther() {
        LowCardinalityTags tags = LowCardinalityTags.defaults();
        assertEquals("other", tags.tool("query_orders"));
        assertEquals("other", tags.tool("calculate"));
        assertEquals("openai", tags.provider("OpenAI"));
        assertEquals("anthropic", tags.provider("anthropic"));
        assertEquals("mock", tags.provider("MOCK"));
    }

    /** Feeds 10,000 unique identities and unlisted MCP tool names and checks meter count stability. */
    @Test
    void tenThousandDistinctIdentitiesKeepMeterCardinalityConstant() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(true)
                .tracingEnabled(false)
                .allowedToolNames("query_orders")
                .build();
        ObservabilityMiddleware middleware = new ObservabilityMiddleware(
                registry, null, options, () -> 0L, Clock.systemUTC());

        int warmMeterCount = 0;
        int totalIterations = 10_000;
        for (int i = 0; i < totalIterations; i++) {
            String sessionId = "session-" + i;
            String runId = "run-" + i;
            RunKey key = runKey(sessionId, runId);
            String toolCallId = "call-" + i;
            String unlistedMcpTool = "mcp_private_tool_" + i;
            ModelRef model = ModelRef.openAi("model-" + i);
            EventSubscriber<AgentEvent> subscriber = middleware.observeRun(key).orElseThrow();
            feed(
                    subscriber,
                    new AgentEvent.RunStarted(key, "profile-" + i),
                    new AgentEvent.TurnStarted(key, 1, model),
                    new AgentEvent.ModelCallStarted(key, 1, "att-" + i, model, "turn"),
                    new AgentEvent.DraftReset(key, "att-" + i, "att-retry-" + i, "retry-" + i),
                    new AgentEvent.ModelCallEnded(
                            key,
                            1,
                            "att-retry-" + i,
                            model,
                            "turn",
                            new Usage(1, 1, 0, 0, 0, 2),
                            Duration.ZERO,
                            "stop",
                            null),
                    new AgentEvent.ToolExecutionStart(
                            key, toolCallId, unlistedMcpTool, "exec-" + i, 0, JsonObject.empty()),
                    new AgentEvent.ToolExecutionEnd(
                            key, toolCallId, unlistedMcpTool, "exec-" + i, ToolResult.text("ok")),
                    new AgentEvent.ToolOutcomeUnknown(
                            key, "batch-" + i, 0, toolCallId, unlistedMcpTool, "exec-" + i, "secret-" + i),
                    new AgentEvent.ToolOutcomeResolved(
                            key,
                            "batch-" + i,
                            0,
                            toolCallId,
                            OutcomeDisposition.CONFIRM_SUCCEEDED,
                            "actor-" + i,
                            "secret-" + i),
                    new AgentEvent.SuspensionOpened(
                            key,
                            openBatch(
                                    key,
                                    "batch-" + i,
                                    List.of(pendingApprovalItem(
                                            "approval-" + i,
                                            0,
                                            "mcp_private_approval_" + i,
                                            EXPIRES)),
                                    CREATED)),
                    new AgentEvent.SuspensionItemResolved(
                            key,
                            "batch-" + i,
                            resolvedApprovalItem(
                                    "approval-" + i,
                                    0,
                                    "mcp_private_approval_" + i,
                                    ItemState.ANSWERED,
                                    true,
                                    CREATED.plusMillis(100)),
                            2L),
                    new AgentEvent.BudgetUpdated(
                            key, accountingWithCost("0.01", false), unlimitedBudget()),
                    new AgentEvent.LoopGuardTriggered(key, 1, "SELF_CORRECT", "secret-" + i),
                    new AgentEvent.ContextCompactionEnded(
                            key,
                            CompactionTrigger.THRESHOLD,
                            CompactionOutcome.skipped(
                                    CompactionOutcome.SkipReason.NO_TOKEN_GAIN,
                                    Usage.ZERO,
                                    Duration.ofMillis(5))),
                    new AgentEvent.OutputCorrectionRequested(
                            key, 1, 1, 2, "contract-" + i, "secret-" + i),
                    new AgentEvent.SubRunEnded(
                            key,
                            runKey("child-session-" + i, "child-run-" + i),
                            RunState.COMPLETED,
                            "err-" + i),
                    new AgentEvent.TurnEnd(key, 1, assistantMessage(), List.of()),
                    new AgentEvent.RunCompleted(key, completedResult(key)));
            if (i == 9) {
                warmMeterCount = registry.getMeters().size();
            }
        }

        int finalMeterCount = registry.getMeters().size();
        assertEquals(warmMeterCount, finalMeterCount);
        assertTrue(finalMeterCount < 50, "meter count was " + finalMeterCount);
        assertEquals(0L, middleware.activeRuns());
        assertEquals(0L, middleware.waitingRuns());

        for (Meter meter : registry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                String key = tag.getKey();
                String value = tag.getValue();
                assertTrue(
                        ALLOWED_TAG_KEYS.contains(key),
                        "unexpected tag key " + key + " on " + meter.getId());
                assertFalse(value.contains("session-"), "session id leaked into " + meter.getId());
                assertFalse(value.contains("run-"), "run id leaked into " + meter.getId());
                assertFalse(value.contains("call-"), "tool call id leaked into " + meter.getId());
                assertFalse(value.contains("contract-"), "contract id leaked into " + meter.getId());
                assertFalse(value.contains("actor-"), "actor id leaked into " + meter.getId());
                assertFalse(value.contains("exec-"), "execution key leaked into " + meter.getId());
                assertFalse(
                        value.contains("mcp_private_"),
                        "unlisted tool name leaked into " + meter.getId());
                assertFalse(
                        value.contains("approval-"),
                        "approval id leaked into " + meter.getId());
                assertFalse(value.contains("secret-"), "reason leaked into " + meter.getId());
                assertFalse(value.contains("evil"), "provider value leaked into " + meter.getId());
            }
        }
    }
}
