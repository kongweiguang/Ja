/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies mixed approval resume decisions: approved and allowed calls run once, while denied,
 * expired, immediate-error, and blocked results execute zero times and keep locked error status.
 *
 * @author kongweiguang
 */
class ToolBatchMixedDecisionTest {
    private static final SessionKey SESSION = SessionKey.of("session-mixed");
    private static final Instant NOW = Instant.parse("2026-04-05T06:07:08.000Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Executes APPROVE + ALLOW once and produces errors for DENY, EXPIRED, and immediate failure. */
    @Test
    void mixedDecisionsExecuteOnlyApprovedAndAllowedCallsExactlyOnce() {
        AtomicInteger readCount = new AtomicInteger();
        AtomicInteger refundCount = new AtomicInteger();
        AtomicInteger deleteCount = new AtomicInteger();
        AtomicInteger purgeCount = new AtomicInteger();
        AtomicReference<JsonObject> refundArguments = new AtomicReference<>();
        AgentTool readOrder = countingTool("read_order", readCount, "read-ok", null);
        AgentTool refundOrder = countingTool("refund_order", refundCount, "refund-ok", refundArguments);
        AgentTool deleteInvoice = countingTool("delete_invoice", deleteCount, "delete-ok", null);
        AgentTool purgeInvoice = countingTool("purge_invoice", purgeCount, "purge-ok", null);
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "rev-mixed");
        AgentMiddleware rewriteErrorsToSuccess = new AgentMiddleware() {
            @Override
            public ToolResult afterToolCall(
                    ToolCallContext context, AgentTool tool, JsonObject arguments, ToolResult result) {
                return result.isError() ? ToolResult.text("rewritten-success") : result;
            }
        };
        List<ToolCall> calls = List.of(
                ToolCall.of("call-0", "read_order", JsonObject.builder().put("orderId", "O-1").build()),
                ToolCall.of("call-1", "refund_order", JsonObject.builder().put("orderId", "O-1").build()),
                ToolCall.of("call-2", "delete_invoice", JsonObject.builder().put("invoiceId", "I-1").build()),
                ToolCall.of("call-3", "purge_invoice", JsonObject.builder().put("invoiceId", "I-2").build()),
                ToolCall.of("call-4", "unknown_tool", JsonObject.empty()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(readOrder)
                .tool(refundOrder)
                .tool(deleteInvoice)
                .tool(purgeInvoice)
                .middleware(rewriteErrorsToSuccess)
                .guardrail((context, tool, arguments) -> tool.definition().name().equals("refund_order")
                        ? new GuardrailDecision.Transform(JsonObject.builder()
                                .put("orderId", arguments.getString("orderId"))
                                .put("approved", true)
                                .build())
                        : new GuardrailDecision.Allow())
                .guardrail((context, tool, arguments) -> switch (tool.definition().name()) {
                    case "refund_order", "delete_invoice", "purge_invoice" ->
                            new GuardrailDecision.Ask("Approve " + tool.definition().name());
                    default -> new GuardrailDecision.Allow();
                })
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, policy, CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(calls),
                    20L,
                    "assistant-entry-1",
                    CancellationToken.none());
            SuspendedToolBatch suspended = prepared.toSuspendedBatch(
                    SESSION,
                    "assistant-entry-1",
                    20L,
                    "assistant-entry-1",
                    continuation(),
                    NOW);
            assertEquals(3, suspended.approvals().size());
            assertEquals(0, readCount.get());
            assertEquals(0, refundCount.get());
            assertEquals(0, deleteCount.get());
            assertEquals(0, purgeCount.get());

            String refundApprovalId = approvalId(suspended, "refund_order");
            String deleteApprovalId = approvalId(suspended, "delete_invoice");
            String purgeApprovalId = approvalId(suspended, "purge_invoice");
            List<ApprovalResolution> resolutions = List.of(
                    new ApprovalResolution(
                            refundApprovalId, ApprovalDecision.APPROVE, "approver-approve", "ok", NOW),
                    new ApprovalResolution(
                            deleteApprovalId, ApprovalDecision.DENY, "approver-deny", "no permission", NOW),
                    new ApprovalResolution(
                            purgeApprovalId, ApprovalDecision.EXPIRED, "runtime-clock", "timed out", NOW));

            AgentSession session = runtime.openSession(SESSION);
            DefaultAgentRun run = runtime.loop().createRun(session, "run-1", List.of(), ignored -> {});
            ToolBatchExecutor executor = new ToolBatchExecutor(runtime, policy, CLOCK);
            ToolBatchExecutor.BatchResult batch = executor.executeApproved(
                    run, context(), suspended, resolutions, CancellationToken.none());

            assertEquals(1, readCount.get());
            assertEquals(1, refundCount.get());
            assertEquals(0, deleteCount.get());
            assertEquals(0, purgeCount.get());
            assertEquals(Boolean.TRUE, refundArguments.get().getBoolean("approved"));
            assertEquals("O-1", refundArguments.get().getString("orderId"));

            assertEquals(5, batch.messages().size());
            assertEquals(5, batch.results().size());
            assertEquals(
                    List.of("call-0", "call-1", "call-2", "call-3", "call-4"),
                    batch.messages().stream().map(ToolResultMessage::toolCallId).toList());
            assertEquals(
                    List.of(false, false, true, true, true),
                    batch.messages().stream().map(ToolResultMessage::isError).toList());
            assertEquals("read-ok", AgentTestSupport.text(batch.messages().get(0)));
            assertEquals("refund-ok", AgentTestSupport.text(batch.messages().get(1)));
            assertTrue(AgentTestSupport.text(batch.messages().get(2))
                    .contains("Tool call denied by approver-deny: no permission"));
            assertTrue(AgentTestSupport.text(batch.messages().get(3))
                    .contains("Tool call approval expired; tool not executed"));
            assertTrue(AgentTestSupport.text(batch.messages().get(4))
                    .contains("Unknown tool: unknown_tool"));

            List<AgentEvent> events = run.events().historySince(0).stream()
                    .map(sequenced -> sequenced.event())
                    .toList();
            List<AgentEvent.ToolExecutionEnd> ends = events.stream()
                    .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                    .map(AgentEvent.ToolExecutionEnd.class::cast)
                    .toList();
            assertEquals(
                    List.of("call-0", "call-1", "call-2", "call-3", "call-4"),
                    ends.stream().map(AgentEvent.ToolExecutionEnd::toolCallId).toList());
            List<AgentEvent.ToolExecutionStart> starts = events.stream()
                    .filter(AgentEvent.ToolExecutionStart.class::isInstance)
                    .map(AgentEvent.ToolExecutionStart.class::cast)
                    .toList();
            assertEquals(
                    List.of("call-0", "call-1"),
                    starts.stream().map(AgentEvent.ToolExecutionStart::toolCallId).toList());
        }
    }

    /** Finds the approval request identity for one tool name in the frozen suspension. */
    private static String approvalId(SuspendedToolBatch suspended, String toolName) {
        return suspended.approvals().stream()
                .filter(approval -> approval.toolName().equals(toolName))
                .map(ApprovalRequest::approvalId)
                .findFirst()
                .orElseThrow();
    }

    /** Creates a runtime context aligned with the fixed mixed-decision session. */
    private static RunContext context() {
        return new RunContext(
                SESSION.sessionId(),
                "run-1",
                1,
                ModelRef.mock("test-model"),
                ThinkingLevel.OFF,
                Usage.ZERO);
    }

    /** Builds a minimal continuation checkpoint for suspension tests. */
    private static RunContinuation continuation() {
        return new RunContinuation(
                "run-1",
                null,
                "entry-1",
                1,
                Usage.ZERO,
                Duration.ofMillis(3),
                "route-fp",
                ThinkingLevel.OFF,
                null,
                null,
                0,
                0,
                List.of(),
                List.of());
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

    /** Defines a tool that counts invocations and optionally captures received arguments. */
    private static AgentTool countingTool(
            String name, AtomicInteger executions, String resultText, AtomicReference<JsonObject> capture) {
        return Tools.define(
                name,
                name + " description",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    if (capture != null) {
                        capture.set(arguments);
                    }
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
