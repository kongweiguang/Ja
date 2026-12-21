/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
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
 * Verifies approvals are invalidated with zero side effects when the policy revision or a frozen
 * tool definition fingerprint changes between suspension and resume.
 *
 * @author kongweiguang
 */
class ToolBatchPolicyRevisionTest {
    private static final SessionKey SESSION = SessionKey.of("session-policy");
    private static final Instant NOW = Instant.parse("2026-06-07T08:09:10.000Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ApprovalPolicy POLICY_V1 = new ApprovalPolicy(
            Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "v1");
    private static final ApprovalPolicy POLICY_V2 = new ApprovalPolicy(
            Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), "v2");

    /** Rejects every ALLOW and REQUIRE_APPROVAL call when the approval policy revision changed. */
    @Test
    void policyRevisionMismatchBlocksAllCallsWithZeroSideEffects() {
        AtomicInteger readCount = new AtomicInteger();
        AtomicInteger refundCount = new AtomicInteger();
        AgentTool readOrder = countingTool("read_order", "Read order", permissiveSchema(), readCount, "read-ok");
        AgentTool refundOrder = countingTool(
                "refund_order",
                "Refund order",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                refundCount,
                "refund-ok");
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(readOrder)
                .tool(refundOrder)
                .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(runtime, POLICY_V1, CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(List.of(
                            ToolCall.of("call-0", "read_order", JsonObject.empty()),
                            ToolCall.of("call-1", "refund_order", JsonObject.empty()))),
                    5L,
                    "assistant-entry-1",
                    CancellationToken.none());
            SuspendedToolBatch suspended = prepared.toSuspendedBatch(
                    SESSION,
                    "assistant-entry-1",
                    5L,
                    "assistant-entry-1",
                    continuation(),
                    NOW);
            List<ApprovalResolution> resolutions = approveAll(suspended);
            AgentSession session = runtime.openSession(SESSION);
            DefaultAgentRun run = runtime.loop().createRun(session, "run-1", List.of(), ignored -> {});
            ToolBatchExecutor executor = new ToolBatchExecutor(runtime, POLICY_V2, CLOCK);

            ToolBatchExecutor.BatchResult batch = executor.executeApproved(
                    run, context(), suspended, resolutions, CancellationToken.none());

            assertEquals(0, readCount.get());
            assertEquals(0, refundCount.get());
            assertEquals(2, batch.messages().size());
            assertEquals(
                    List.of("call-0", "call-1"),
                    batch.messages().stream().map(ToolResultMessage::toolCallId).toList());
            assertTrue(batch.messages().stream().allMatch(ToolResultMessage::isError));
            assertTrue(batch.messages().stream()
                    .allMatch(message -> AgentTestSupport.text(message)
                            .contains("Approval policy revision changed; re-approval required")));
        }
    }

    /** Rejects approved and allowed calls when a registered tool definition fingerprint changed. */
    @Test
    void toolDefinitionFingerprintChangeBlocksAllCallsWithZeroSideEffects() {
        AtomicInteger originalReadCount = new AtomicInteger();
        AtomicInteger originalRefundCount = new AtomicInteger();
        AgentTool originalRead = countingTool(
                "read_order", "Read order v1", permissiveSchema(), originalReadCount, "read-v1");
        AgentTool originalRefund = countingTool(
                "refund_order",
                "Refund order v1",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                originalRefundCount,
                "refund-v1");
        AtomicInteger changedReadCount = new AtomicInteger();
        AtomicInteger changedRefundCount = new AtomicInteger();
        AgentTool changedRead = countingTool(
                "read_order", "Read order v2 changed", permissiveSchema(), changedReadCount, "read-v2");
        AgentTool changedRefund = countingTool(
                "refund_order",
                "Refund order v2 changed",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                changedRefundCount,
                "refund-v2");
        try (AgentRuntime originalRuntime = AgentTestSupport.runtime(new ScriptedMockProvider())
                        .tool(originalRead)
                        .tool(originalRefund)
                        .build();
                AgentRuntime changedRuntime = AgentTestSupport.runtime(new ScriptedMockProvider())
                        .tool(changedRead)
                        .tool(changedRefund)
                        .build()) {
            ToolBatchPreflight preflight = new ToolBatchPreflight(originalRuntime, POLICY_V1, CLOCK);
            PreparedToolBatch prepared = preflight.prepare(
                    SESSION,
                    context(),
                    assistant(List.of(
                            ToolCall.of("call-0", "read_order", JsonObject.empty()),
                            ToolCall.of("call-1", "refund_order", JsonObject.empty()))),
                    5L,
                    "assistant-entry-1",
                    CancellationToken.none());
            SuspendedToolBatch suspended = prepared.toSuspendedBatch(
                    SESSION,
                    "assistant-entry-1",
                    5L,
                    "assistant-entry-1",
                    continuation(),
                    NOW);
            List<ApprovalResolution> resolutions = approveAll(suspended);
            AgentSession session = changedRuntime.openSession(SESSION);
            DefaultAgentRun run = changedRuntime.loop().createRun(session, "run-1", List.of(), ignored -> {});
            ToolBatchExecutor executor = new ToolBatchExecutor(changedRuntime, POLICY_V1, CLOCK);

            ToolBatchExecutor.BatchResult batch = executor.executeApproved(
                    run, context(), suspended, resolutions, CancellationToken.none());

            assertEquals(0, originalReadCount.get());
            assertEquals(0, originalRefundCount.get());
            assertEquals(0, changedReadCount.get());
            assertEquals(0, changedRefundCount.get());
            assertEquals(2, batch.messages().size());
            assertEquals(
                    List.of("call-0", "call-1"),
                    batch.messages().stream().map(ToolResultMessage::toolCallId).toList());
            assertTrue(batch.messages().stream().allMatch(ToolResultMessage::isError));
            assertTrue(batch.messages().stream()
                    .allMatch(message -> AgentTestSupport.text(message)
                            .contains("Tool definition changed since approval; tool not executed")));
        }
    }

    /** Verifies the fingerprint helper is deterministic and sensitive to schema and flag changes. */
    @Test
    void toolFingerprintIsDeterministicAndChangesWithDefinitionOrFlags() {
        AgentTool baseline = Tools.define(
                "search",
                "Search records",
                schemaWithLimit(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(ToolResult.text("ok")));
        AgentTool same = Tools.define(
                "search",
                "Search records",
                schemaWithLimit(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(ToolResult.text("different")));
        AgentTool changedDescription = Tools.define(
                "search",
                "Search archived records",
                schemaWithLimit(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(ToolResult.text("ok")));
        AgentTool changedFlags = Tools.define(
                "search",
                "Search records",
                schemaWithLimit(),
                ToolFlags.builder().readOnly(true).build(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(ToolResult.text("ok")));

        String fingerprint = ToolBatchPreflight.computeToolFingerprint(baseline);
        assertTrue(fingerprint.matches("[0-9a-f]{64}"));
        assertEquals(fingerprint, ToolBatchPreflight.computeToolFingerprint(same));
        assertNotEquals(fingerprint, ToolBatchPreflight.computeToolFingerprint(changedDescription));
        assertNotEquals(fingerprint, ToolBatchPreflight.computeToolFingerprint(changedFlags));
        assertFalse(fingerprint.isBlank());
    }

    /** Approves every frozen approval request in the suspended batch. */
    private static List<ApprovalResolution> approveAll(SuspendedToolBatch suspended) {
        return suspended.approvals().stream()
                .map(request -> new ApprovalResolution(
                        request.approvalId(), ApprovalDecision.APPROVE, "approver-1", "ok", NOW))
                .toList();
    }

    /** Creates a runtime context aligned with the fixed policy-test session. */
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

    /** Defines a tool with default flags that increments its counter when invoked. */
    private static AgentTool countingTool(
            String name,
            String description,
            JsonObject schema,
            AtomicInteger executions,
            String resultText) {
        return countingTool(name, description, schema, ToolFlags.defaults(), executions, resultText);
    }

    /** Returns a permissive schema with one optional integer limit field. */
    private static JsonObject schemaWithLimit() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("limit", JsonObject.builder().put("type", "integer").build())
                        .build())
                .build();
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
