/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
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
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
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
 * Verifies the five-call freeze scenario: the complete batch is frozen with zero tool executions
 * before any approval, and suspension rebinds committed session version and tip onto every request.
 *
 * @author kongweiguang
 */
class ToolBatchApprovalFreezeTest {
    private static final SessionKey SESSION = SessionKey.of("session-freeze");
    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07.000Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    /** Freezes read/ask/read/ask/unknown in original order and creates exactly two approvals. */
    @Test
    void freezesAllFiveCallsAndCreatesTwoApprovalRequestsWithZeroExecutions() {
        AtomicInteger readExecutions = new AtomicInteger();
        AtomicInteger refundExecutions = new AtomicInteger();
        AtomicInteger inventoryExecutions = new AtomicInteger();
        AtomicInteger deleteExecutions = new AtomicInteger();
        AgentTool readOrder = countingTool("read_order", permissiveSchema(), readExecutions, "read-ok");
        AgentTool refundOrder = countingTool("refund_order", permissiveSchema(), refundExecutions, "refund-ok");
        AgentTool queryInventory =
                countingTool("query_inventory", permissiveSchema(), inventoryExecutions, "inventory-ok");
        AgentTool deleteInvoice =
                countingTool("delete_invoice", permissiveSchema(), deleteExecutions, "delete-ok");
        ApprovalPolicy policy = new ApprovalPolicy(
                TIMEOUT, DefaultApprovalArgumentProjector.strictDefault(), "rev-freeze");
        List<ToolCall> calls = List.of(
                ToolCall.of("call-0", "read_order", JsonObject.builder().put("orderId", "O-1").build()),
                ToolCall.of(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-1").put("token", "sk-live-secret").build()),
                ToolCall.of("call-2", "query_inventory", JsonObject.builder().put("sku", "SKU-9").build()),
                ToolCall.of(
                        "call-3",
                        "delete_invoice",
                        JsonObject.builder().put("invoiceId", "INV-7").build()),
                ToolCall.of("call-4", "unknown_tool", JsonObject.empty()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(readOrder)
                .tool(refundOrder)
                .tool(queryInventory)
                .tool(deleteInvoice)
                .guardrail((context, tool, arguments) -> switch (tool.definition().name()) {
                    case "refund_order" -> new GuardrailDecision.Ask("Refund requires approval");
                    case "delete_invoice" -> new GuardrailDecision.Ask("Delete requires approval");
                    default -> new GuardrailDecision.Allow();
                })
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, policy, CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(calls),
                    42L,
                    "assistant-entry-42",
                    CancellationToken.none());

            assertTrue(prepared.requiresApproval());
            assertEquals("rev-freeze", prepared.policyRevision());
            assertEquals(5, prepared.calls().size());
            assertEquals(
                    List.of(
                            FrozenCallDisposition.ALLOW,
                            FrozenCallDisposition.REQUIRE_APPROVAL,
                            FrozenCallDisposition.ALLOW,
                            FrozenCallDisposition.REQUIRE_APPROVAL,
                            FrozenCallDisposition.IMMEDIATE_ERROR),
                    prepared.calls().stream().map(FrozenToolCall::disposition).toList());
            for (int index = 0; index < calls.size(); index++) {
                FrozenToolCall frozen = prepared.calls().get(index);
                assertEquals(index, frozen.callIndex());
                assertEquals(calls.get(index), frozen.originalCall());
            }
            assertEquals(2, prepared.approvals().size());
            ApprovalRequest refundApproval = prepared.approvals().get(0);
            ApprovalRequest deleteApproval = prepared.approvals().get(1);
            assertEquals(1, refundApproval.callIndex());
            assertEquals("refund_order", refundApproval.toolName());
            assertEquals("Refund requires approval", refundApproval.reason());
            assertEquals(3, deleteApproval.callIndex());
            assertEquals("delete_invoice", deleteApproval.toolName());
            assertEquals("Delete requires approval", deleteApproval.reason());
            assertEquals(prepared.batchId(), refundApproval.batchId());
            assertEquals(prepared.batchId(), deleteApproval.batchId());
            assertEquals(42L, refundApproval.expectedSessionVersion());
            assertEquals("assistant-entry-42", refundApproval.expectedTipEntryId());
            assertEquals(NOW, refundApproval.createdAt());
            assertEquals(NOW.plus(TIMEOUT), refundApproval.expiresAt());
            assertEquals(42L, deleteApproval.expectedSessionVersion());
            assertEquals("assistant-entry-42", deleteApproval.expectedTipEntryId());

            FrozenToolCall unknown = prepared.calls().get(4);
            assertTrue(unknown.immediateResult().isError());
            assertTrue(unknown.immediateResult().text().contains("Unknown tool: unknown_tool"));
            assertEquals(0, readExecutions.get());
            assertEquals(0, refundExecutions.get());
            assertEquals(0, inventoryExecutions.get());
            assertEquals(0, deleteExecutions.get());
        }
    }

    /** Rebinds committed session version and tip onto approval copies during suspension creation. */
    @Test
    void toSuspendedBatchRebindsCommittedSessionVersionAndTipOnApprovalCopies() {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refundOrder = countingTool("refund_order", permissiveSchema(), executions, "never");
        ApprovalPolicy policy = new ApprovalPolicy(
                TIMEOUT, DefaultApprovalArgumentProjector.strictDefault(), "rev-freeze");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(refundOrder)
                .guardrail((context, tool, arguments) -> new GuardrailDecision.Ask("Refund requires approval"))
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, policy, CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(List.of(ToolCall.of(
                            "call-0", "refund_order", JsonObject.builder().put("orderId", "O-1").build()))),
                    10L,
                    "pre-commit-tip",
                    CancellationToken.none());
            RunContinuation continuation = new RunContinuation(
                    "run-1",
                    null,
                    "entry-1",
                    1,
                    Usage.ZERO,
                    Duration.ofMillis(5),
                    "route-fp",
                    ThinkingLevel.OFF,
                    null,
                    null,
                    0,
                    0,
                    List.of(),
                    List.of());
            Instant suspendedAt = NOW.plusSeconds(5);

            SuspendedToolBatch suspended = prepared.toSuspendedBatch(
                    SESSION,
                    "assistant-entry-99",
                    99L,
                    "assistant-tip-99",
                    continuation,
                    suspendedAt);

            assertEquals(prepared.batchId(), suspended.batchId());
            assertEquals(SESSION, suspended.sessionKey());
            assertEquals("assistant-entry-99", suspended.assistantEntryId());
            assertEquals(99L, suspended.expectedSessionVersion());
            assertEquals("assistant-tip-99", suspended.expectedTipEntryId());
            assertEquals("rev-freeze", suspended.policyRevision());
            assertEquals(continuation, suspended.continuation());
            assertEquals(prepared.calls(), suspended.calls());
            assertEquals(suspendedAt, suspended.createdAt());
            assertEquals(1, suspended.approvals().size());
            ApprovalRequest original = prepared.approvals().getFirst();
            ApprovalRequest rebound = suspended.approvals().getFirst();
            assertEquals(original.approvalId(), rebound.approvalId());
            assertEquals(original.batchId(), rebound.batchId());
            assertEquals(original.sessionKey(), rebound.sessionKey());
            assertEquals(original.runId(), rebound.runId());
            assertEquals(original.turnIndex(), rebound.turnIndex());
            assertEquals(original.callIndex(), rebound.callIndex());
            assertEquals(original.toolCallId(), rebound.toolCallId());
            assertEquals(original.toolName(), rebound.toolName());
            assertEquals(original.argumentSummary(), rebound.argumentSummary());
            assertEquals(original.reason(), rebound.reason());
            assertEquals(original.createdAt(), rebound.createdAt());
            assertEquals(original.expiresAt(), rebound.expiresAt());
            assertEquals(99L, rebound.expectedSessionVersion());
            assertEquals("assistant-tip-99", rebound.expectedTipEntryId());
            assertEquals(10L, original.expectedSessionVersion());
            assertEquals("pre-commit-tip", original.expectedTipEntryId());
            assertNotNull(rebound.argumentSummary());
            assertEquals(0, executions.get());
        }
    }

    /** Creates a runtime context aligned with the fixed freeze-test session. */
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
    private static AssistantMessage assistant(List<ToolCall> calls) {
        List<ContentBlock> content = new ArrayList<>(calls);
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
            String name, JsonObject schema, AtomicInteger executions, String resultText) {
        return Tools.define(
                name,
                name + " description",
                schema,
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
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
}
