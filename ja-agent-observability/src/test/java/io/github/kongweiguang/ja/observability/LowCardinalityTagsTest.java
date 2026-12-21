/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.assistantMessage;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.batch;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.completedResult;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.pendingView;
import static io.github.kongweiguang.ja.observability.ObservabilityTestFixtures.resolvedView;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies every tag normalizer against adversarial inputs and proves that 10,000 distinct
 * identities and unlisted MCP tool names do not increase the Micrometer meter cardinality.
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
            "decision");

    /** Verifies fixed-vocabulary normalization and allowlist collapsing for every tag dimension. */
    @Test
    void normalizesAllTagDimensionsToBoundedValues() {
        io.github.kongweiguang.ja.observability.infrastructure.LowCardinalityTags tags =
                new io.github.kongweiguang.ja.observability.infrastructure.LowCardinalityTags(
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

        assertEquals("approve", tags.decision("APPROVE"));
        assertEquals("approve", tags.decision("approved"));
        assertEquals("deny", tags.decision("denied"));
        assertEquals("expired", tags.decision("expired"));
        assertEquals("cancelled", tags.decision("canceled"));
        assertEquals("other", tags.decision("arbitrary"));

        ApprovalView cancelled = new ApprovalView(
                pendingView("approval-cancelled", "batch-1", "query_orders", CREATED).request(),
                ApprovalStatus.CANCELLED,
                null);
        assertEquals("cancelled", tags.decision(cancelled));
        assertEquals(
                "approve",
                tags.decision(resolvedView(
                        "approval-approve",
                        "batch-1",
                        "query_orders",
                        CREATED,
                        ApprovalDecision.APPROVE,
                        CREATED.plusMillis(1))));
        assertEquals("other", tags.decision((ApprovalView) null));
    }

    /** Verifies default tool allowlist maps every tool name to other. */
    @Test
    void defaultOptionsCollapseAllToolsToOther() {
        io.github.kongweiguang.ja.observability.infrastructure.LowCardinalityTags tags =
                io.github.kongweiguang.ja.observability.infrastructure.LowCardinalityTags.defaults();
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
                registry,
                null,
                options,
                () -> 0L,
                java.time.Clock.systemUTC());

        int warmMeterCount = 0;
        int totalIterations = 10_000;
        for (int i = 0; i < totalIterations; i++) {
            String sessionId = "session-" + i;
            String runId = "run-" + i;
            String toolCallId = "call-" + i;
            String unlistedMcpTool = "mcp_private_tool_" + i;
            EventSubscriber<AgentEvent> subscriber = middleware
                    .observeRun(SessionKey.of(sessionId), runId)
                    .orElseThrow();
            feed(
                    subscriber,
                    new AgentEvent.RunStarted(sessionId, runId),
                    new AgentEvent.TurnStarted(sessionId, runId, 1),
                    new AgentEvent.ModelCallStarted(
                            sessionId, runId, 1, 1, "openai", "openai-completions", "model-" + i),
                    new AgentEvent.ModelCallEnded(
                            sessionId,
                            runId,
                            1,
                            1,
                            new Usage(1, 1, 0, 0, 0, 2),
                            Duration.ZERO,
                            "completed"),
                    new AgentEvent.ToolExecutionStart(
                            sessionId, runId, toolCallId, unlistedMcpTool, JsonObject.empty()),
                    new AgentEvent.ToolExecutionEnd(
                            sessionId, runId, toolCallId, unlistedMcpTool, ToolResult.text("ok")),
                    new AgentEvent.ApprovalRequested(
                            sessionId,
                            runId,
                            batch(
                                    "batch-" + i,
                                    List.of(pendingView(
                                            "approval-" + i,
                                            "batch-" + i,
                                            "mcp_private_approval_" + i,
                                            CREATED)),
                                    CREATED)),
                    new AgentEvent.ApprovalResolved(
                            sessionId,
                            runId,
                            resolvedView(
                                    "approval-" + i,
                                    "batch-" + i,
                                    "mcp_private_approval_" + i,
                                    CREATED,
                                    ApprovalDecision.APPROVE,
                                    CREATED.plusMillis(100)),
                            1L),
                    new AgentEvent.OutputCorrectionRequested(
                            sessionId, runId, 1, 1, "native_json_schema", "secret-" + i),
                    new AgentEvent.SubRunEnded(
                            sessionId, runId, "child-session-" + i, "child-run-" + i, "completed"),
                    new AgentEvent.TurnEnd(
                            sessionId, runId, 1, assistantMessage(), List.of()),
                    new AgentEvent.RunCompleted(sessionId, runId, completedResult()));
            if (i == 9) {
                warmMeterCount = registry.getMeters().size();
            }
        }

        int finalMeterCount = registry.getMeters().size();
        assertEquals(warmMeterCount, finalMeterCount);
        assertTrue(finalMeterCount < 40, "meter count was " + finalMeterCount);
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
                assertFalse(
                        value.contains("mcp_private_"),
                        "unlisted tool name leaked into " + meter.getId());
                assertFalse(
                        value.contains("approval-"),
                        "approval id leaked into " + meter.getId());
                assertFalse(value.contains("secret-"), "reason leaked into " + meter.getId());
                assertFalse(
                        value.contains("evil"),
                        "provider value leaked into " + meter.getId());
            }
        }
    }
}
