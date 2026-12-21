/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies side-effect-free preflight ordering, transforms, guardrails, and safe approval summaries.
 *
 * @author kongweiguang
 */
class ToolBatchPreflightTest {
    private static final SessionKey SESSION = SessionKey.of("session-preflight");
    private static final Instant NOW = Instant.parse("2026-02-03T04:05:06.000Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Verifies an allowed call is frozen with validated arguments and zero tool invocations. */
    @Test
    void allowFreezesEffectiveArgumentsWithoutExecutingTool() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool echo = countingTool(
                "echo", "Echo tool", permissiveSchema(), ToolFlags.defaults(), executions, "ok");
        ToolCall call = ToolCall.of("call-1", "echo", JsonObject.builder().put("msg", "hello").build());
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(echo)
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION, context(), assistant(call), 7L, "tip-7", CancellationToken.none());

            assertFalse(prepared.requiresApproval());
            assertTrue(prepared.approvals().isEmpty());
            assertEquals("v1", prepared.policyRevision());
            assertNotNull(prepared.batchId());
            assertEquals(1, prepared.calls().size());
            FrozenToolCall frozen = prepared.calls().getFirst();
            assertEquals(0, frozen.callIndex());
            assertEquals(call, frozen.originalCall());
            assertEquals(
                    JsonObject.builder().put("msg", "hello").build(), frozen.effectiveArguments());
            assertEquals(FrozenCallDisposition.ALLOW, frozen.disposition());
            assertNull(frozen.approvalId());
            assertNull(frozen.immediateResult());
            assertNotNull(frozen.toolDefinitionFingerprint());
            assertTrue(frozen.toolDefinitionFingerprint().matches("[0-9a-f]{64}"));
            assertEquals("false:PARALLEL", frozen.toolRevision());
            assertEquals(0, executions.get());
        }
    }

    /** Verifies an explicit deny freezes a terminating error without invoking the tool. */
    @Test
    void denyBecomesTerminatingImmediateError() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool danger = countingTool(
                "danger", "Danger tool", permissiveSchema(), ToolFlags.defaults(), executions, "never");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(danger)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Deny("blocked by test", true))
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of("call-1", "danger", JsonObject.empty())),
                    1L,
                    "tip-1",
                    CancellationToken.none());

            assertTrue(prepared.approvals().isEmpty());
            FrozenToolCall frozen = prepared.calls().getFirst();
            assertEquals(FrozenCallDisposition.IMMEDIATE_ERROR, frozen.disposition());
            assertNotNull(frozen.immediateResult());
            assertTrue(frozen.immediateResult().isError());
            assertTrue(frozen.immediateResult().terminate());
            assertEquals("blocked by test", frozen.immediateResult().text());
            assertEquals(0, executions.get());
        }
    }

    /** Verifies a valid transform replaces effective arguments before the call is frozen. */
    @Test
    void validTransformFreezesUpdatedArguments() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool number = countingTool(
                "number", "Number tool", integerSchema(), ToolFlags.defaults(), executions, "ok");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(number)
                .guardrail((context, tool, arguments) ->
                        new GuardrailDecision.Transform(JsonObject.builder().put("value", 2).build()))
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of(
                            "call-1", "number", JsonObject.builder().put("value", 1).build())),
                    2L,
                    "tip-2",
                    CancellationToken.none());

            FrozenToolCall frozen = prepared.calls().getFirst();
            assertEquals(FrozenCallDisposition.ALLOW, frozen.disposition());
            assertEquals(2, frozen.effectiveArguments().getInt("value"));
            assertEquals(0, executions.get());
        }
    }

    /** Verifies a transform violating the Schema immediately fails preflight without execution. */
    @Test
    void invalidTransformBecomesImmediateError() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool number = countingTool(
                "number", "Number tool", integerSchema(), ToolFlags.defaults(), executions, "never");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(number)
                .guardrail((context, tool, arguments) ->
                        new GuardrailDecision.Transform(JsonObject.builder().put("value", "wrong").build()))
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of(
                            "call-1", "number", JsonObject.builder().put("value", 1).build())),
                    2L,
                    "tip-2",
                    CancellationToken.none());

            FrozenToolCall frozen = prepared.calls().getFirst();
            assertEquals(FrozenCallDisposition.IMMEDIATE_ERROR, frozen.disposition());
            assertNotNull(frozen.immediateResult());
            assertTrue(frozen.immediateResult().isError());
            assertTrue(frozen.immediateResult().text().contains("Transformed tool arguments failed Schema validation"));
            assertEquals(0, executions.get());
        }
    }

    /** Verifies Ask creates a projected approval request with frozen timing and execute-later args. */
    @Test
    void askCreatesProjectedApprovalRequestWithoutRunningTool() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = countingTool(
                "refund_order", "Refund order", permissiveSchema(), ToolFlags.defaults(), executions, "never");
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(2), DefaultApprovalArgumentProjector.strictDefault(), "rev-7");
        JsonObject rawArguments = JsonObject.builder()
                .put("orderId", "O-12345")
                .put("token", "sk-live-secret")
                .put("password", "pw")
                .put("amount", 42)
                .build();
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(refund)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Ask("Refund exceeds limit"))
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, policy, CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of("call-1", "refund_order", rawArguments)),
                    11L,
                    "tip-11",
                    CancellationToken.none());

            assertTrue(prepared.requiresApproval());
            assertEquals("rev-7", prepared.policyRevision());
            assertEquals(1, prepared.approvals().size());
            ApprovalRequest approval = prepared.approvals().getFirst();
            FrozenToolCall frozen = prepared.calls().getFirst();

            assertTrue(approval.approvalId().startsWith("apr-"));
            assertEquals(prepared.batchId(), approval.batchId());
            assertEquals(SESSION, approval.sessionKey());
            assertEquals("run-1", approval.runId());
            assertEquals(1, approval.turnIndex());
            assertEquals(0, approval.callIndex());
            assertEquals("call-1", approval.toolCallId());
            assertEquals("refund_order", approval.toolName());
            assertEquals("Refund exceeds limit", approval.reason());
            assertEquals(11L, approval.expectedSessionVersion());
            assertEquals("tip-11", approval.expectedTipEntryId());
            assertEquals(NOW, approval.createdAt());
            assertEquals(NOW.plus(Duration.ofHours(2)), approval.expiresAt());

            JsonObject summary = approval.argumentSummary();
            assertEquals(DefaultApprovalArgumentProjector.REDACTED, summary.getString("token"));
            assertEquals(DefaultApprovalArgumentProjector.REDACTED, summary.getString("password"));
            JsonObject orderId = assertInstanceOf(JsonObject.class, summary.get("orderId"));
            assertEquals("string", orderId.getString("type"));
            assertEquals(7, orderId.getInt("length"));
            assertFalse(summary.toString().contains("O-12345"));
            assertFalse(summary.toString().contains("sk-live-secret"));

            assertEquals(FrozenCallDisposition.REQUIRE_APPROVAL, frozen.disposition());
            assertEquals(approval.approvalId(), frozen.approvalId());
            assertEquals(rawArguments, frozen.effectiveArguments());
            assertEquals(0, executions.get());
        }
    }

    /** Verifies ToolFlags.requiresApproval marks the call with the canonical default reason. */
    @Test
    void toolFlagRequiresApprovalUsesDefaultReason() {
        AtomicInteger executions = new AtomicInteger();
        ToolFlags flags = ToolFlags.builder().requiresApproval(true).build();
        AgentTool refund = countingTool(
                "refund_order", "Refund order", permissiveSchema(), flags, executions, "never");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(refund)
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of("call-1", "refund_order", JsonObject.empty())),
                    3L,
                    "tip-3",
                    CancellationToken.none());

            assertTrue(prepared.requiresApproval());
            ApprovalRequest approval = prepared.approvals().getFirst();
            assertEquals("Tool 'refund_order' requires explicit approval", approval.reason());
            assertEquals(FrozenCallDisposition.REQUIRE_APPROVAL, prepared.calls().getFirst().disposition());
            assertEquals(0, executions.get());
        }
    }

    /** Verifies Ask does not short-circuit later policies and the first reason is preserved. */
    @Test
    void askDoesNotShortCircuitLaterTransformAndPreservesFirstReason() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool number = countingTool(
                "number", "Number tool", integerSchema(), ToolFlags.defaults(), executions, "never");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(number)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Ask("please confirm"))
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Ask("second reason"))
                .middleware(new AgentMiddleware() {
                    @Override
                    public GuardrailDecision beforeToolCall(
                            io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext context, AgentTool tool, JsonObject arguments) {
                        return new GuardrailDecision.Transform(JsonObject.builder().put("value", 9).build());
                    }
                })
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of(
                            "call-1", "number", JsonObject.builder().put("value", 1).build())),
                    4L,
                    "tip-4",
                    CancellationToken.none());

            assertTrue(prepared.requiresApproval());
            assertEquals("please confirm", prepared.approvals().getFirst().reason());
            assertEquals(9, prepared.calls().getFirst().effectiveArguments().getInt("value"));
            assertEquals(FrozenCallDisposition.REQUIRE_APPROVAL, prepared.calls().getFirst().disposition());
            assertEquals(0, executions.get());
        }
    }

    /** Verifies a later Deny still overrides an earlier Ask when the full preflight chain runs. */
    @Test
    void denyOverridesAsk() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool echo = countingTool(
                "echo", "Echo tool", permissiveSchema(), ToolFlags.defaults(), executions, "never");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(echo)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Ask("ask first"))
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Deny("denied later", false))
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(ToolCall.of("call-1", "echo", JsonObject.empty())),
                    5L,
                    "tip-5",
                    CancellationToken.none());

            assertFalse(prepared.requiresApproval());
            assertTrue(prepared.approvals().isEmpty());
            FrozenToolCall frozen = prepared.calls().getFirst();
            assertEquals(FrozenCallDisposition.IMMEDIATE_ERROR, frozen.disposition());
            assertNotNull(frozen.immediateResult());
            assertTrue(frozen.immediateResult().isError());
            assertEquals("denied later", frozen.immediateResult().text());
            assertEquals(0, executions.get());
        }
    }

    /** Verifies unknown tools and malformed argument payloads become safe immediate errors. */
    @Test
    void unknownToolAndMalformedArgumentsBecomeImmediateErrors() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool echo = countingTool(
                "echo", "Echo tool", permissiveSchema(), ToolFlags.defaults(), executions, "never");
        ToolCall unknown = ToolCall.of("call-1", "missing_tool", JsonObject.empty());
        ToolCall malformed = ToolCall.invalid("call-2", "echo", "bad json token=sk-secret-value");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(echo)
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, ApprovalPolicy.defaults(), CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION, context(), assistant(unknown, malformed), 6L, "tip-6", CancellationToken.none());

            assertEquals(2, prepared.calls().size());
            FrozenToolCall first = prepared.calls().get(0);
            FrozenToolCall second = prepared.calls().get(1);
            assertEquals(FrozenCallDisposition.IMMEDIATE_ERROR, first.disposition());
            assertTrue(first.immediateResult().isError());
            assertTrue(first.immediateResult().text().contains("Unknown tool: missing_tool"));
            assertEquals(FrozenCallDisposition.IMMEDIATE_ERROR, second.disposition());
            assertTrue(second.immediateResult().isError());
            assertTrue(second.immediateResult().text().contains("Invalid tool arguments"));
            assertFalse(second.immediateResult().text().contains("sk-secret-value"));
            assertEquals(0, executions.get());
        }
    }

    /** Creates a runtime context aligned with the fixed test session. */
    private static RunContext context() {
        return new RunContext(
                SESSION.sessionId(),
                "run-1",
                1,
                ModelRef.mock("test-model"),
                ThinkingLevel.OFF,
                Usage.ZERO);
    }

    /** Builds a TOOL_USE assistant message containing the supplied calls in order. */
    private static AssistantMessage assistant(ToolCall... calls) {
        List<ContentBlock> content = new ArrayList<>();
        for (ToolCall call : calls) {
            content.add(call);
        }
        return new AssistantMessage(
                content,
                "mock",
                "mock",
                "test-model",
                "resp-1",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                Instant.parse("2026-01-01T00:00:00Z"),
                Duration.ofMillis(10));
    }

    /** Defines a tool that increments its counter when invoked. */
    private static AgentTool countingTool(
            String name,
            String description,
            JsonObject schema,
            ToolFlags flags,
            AtomicInteger executions,
            String resultText) {
        return Tools.define(name, description, schema, flags, (context, arguments, cancellation, updates) -> {
            executions.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text(resultText));
        });
    }

    /** Returns a permissive object schema accepting arbitrary arguments. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Returns a closed schema requiring one integer value field. */
    private static JsonObject integerSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("value", JsonObject.builder().put("type", "integer").build())
                        .build())
                .put("required", JsonArray.of(JsonValue.of("value")))
                .put("additionalProperties", false)
                .build();
    }
}
