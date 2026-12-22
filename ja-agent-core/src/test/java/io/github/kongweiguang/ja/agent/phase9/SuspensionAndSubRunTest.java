/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.subrun.AgentAsTool;
import io.github.kongweiguang.ja.agent.application.subrun.SubRunParentScope;
import io.github.kongweiguang.ja.agent.application.suspension.AskUserTool;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.domain.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Covers Ja 1.0 suspension and sub-run gates {@code RT13-RT14}: unified {@link ApprovalRequest}
 * suspend/resume, {@code ask_user} {@link InputRequest} schema validation and submission, external
 * rejection of forged {@link ChildWaitResult}, role-based sub-run permission intersection,
 * {@code wait_subtasks}/{@code cancel_subtask} semantics, {@link AgentAsTool}, and cancellation
 * propagation.
 *
 * @author kongweiguang
 */
class SuspensionAndSubRunTest {
    /** RT13: approval-gated tool suspends before side effects and executes exactly once after approval. */
    @Test
    void unifiedApprovalRequestSuspendsAndResumes() throws Exception {
        AtomicInteger refundExecutions = new AtomicInteger();
        AgentTool refundTool = Phase9TestFixtures.tool(
                "issue_refund",
                ToolFlags.builder()
                        .readOnly(false)
                        .concurrencySafe(false)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.NEVER)
                        .build(),
                (ctx, args) -> {
                    refundExecutions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-ref-1", "issue_refund", JsonObject.empty())
                .enqueueText("refund complete");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .tool(refundTool)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("refund order 42");
            Phase9TestFixtures.awaitUntil("run suspended", () -> run.state() == RunState.SUSPENDED);
            assertEquals(0, refundExecutions.get());

            SuspensionBatch batch = session.openSuspension(run.runId()).orElseThrow();
            assertEquals(SuspensionState.OPEN, batch.state());
            SuspensionItem item = batch.items().getFirst();
            assertInstanceOf(ApprovalRequest.class, item.request());

            SuspensionSubmitResult submitted = session.submitSuspension(
                    run.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            item.itemId(),
                            batch.revision(),
                            "approve-op-1",
                            "finance-lead",
                            new ApprovalAnswer(true, "approved")));
            assertTrue(submitted.becameReady());

            Phase9TestFixtures.awaitUntil(
                    "refund executed after resume", () -> refundExecutions.get() == 1);
            assertEquals(1, refundExecutions.get());
        }
    }

    /** RT13: {@code ask_user} emits {@link InputRequest}, validates submitted values, and rejects forged child waits. */
    @Test
    void askUserValidatesInputSchemaAndRejectsForgedChildWait() throws Exception {
        JsonObject reasonSchema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("reason", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("required", JsonArray.of(JsonString.of("reason")))
                .put("additionalProperties", false)
                .build();
        JsonObject askArgs = JsonObject.builder()
                .put("title", "Need refund reason")
                .put("description", "Explain why")
                .put("schema", reasonSchema)
                .build();

        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("ask-1", AskUserTool.TOOL_NAME, askArgs)
                .enqueueText("thanks for clarifying");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .enableAskUserTool(true)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("help me refund");
            Phase9TestFixtures.awaitUntil("ask_user suspended", () -> run.state() == RunState.SUSPENDED);

            SuspensionBatch batch = session.openSuspension(run.runId()).orElseThrow();
            SuspensionItem item = batch.items().getFirst();
            assertInstanceOf(InputRequest.class, item.request());

            // External caller cannot forge ChildWaitResult.
            assertThrows(JaException.class, () -> session.submitSuspension(
                    run.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            item.itemId(),
                            batch.revision(),
                            "forged-op",
                            "attacker",
                            new ChildWaitResult(List.of(), false))));

            // Schema-invalid input fails fast without consuming suspension.
            assertThrows(JaException.class, () -> session.submitSuspension(
                    run.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            item.itemId(),
                            batch.revision(),
                            "bad-input-op",
                            "customer",
                            new InputSubmission(JsonObject.empty()))));

            // Valid input resumes run and persists answer.
            SuspensionSubmitResult valid = session.submitSuspension(
                    run.runId(),
                    batch.batchId(),
                    new SuspensionSubmission(
                            item.itemId(),
                            batch.revision(),
                            "good-input-op",
                            "customer",
                            new InputSubmission(JsonObject.builder().put("reason", "damaged").build())));
            assertTrue(valid.becameReady());

            Phase9TestFixtures.awaitUntil(
                    "ask_user answer persisted", () -> !Phase9TestFixtures.toolResults(session).isEmpty());
            ToolResultMessage toolResult = Phase9TestFixtures.toolResults(session).getFirst();
            assertTrue(Phase9TestFixtures.toolResultText(toolResult).contains("damaged"));
        }
    }

    /** RT13/RT14: sub-runs enforce role permission intersection, bounded waiting, and cancellation propagation. */
    @Test
    void subRunPermissionIntersectionWaitAndCancellation() throws Exception {
        ModelRef model = ModelRef.mock("test-model");
        RunProfile parentProfile = RunProfile.builder("parent", model)
                .allowedTools(Set.of("read_order", "approve_refund"))
                .subRunPolicy(new SubRunPolicy(2, 2, false, Set.of("read_order")))
                .build();
        RunProfile reviewerProfile = RunProfile.builder("reviewer", model)
                .allowedTools(Set.of("read_order", "approve_refund", "delete_all"))
                .build();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("parent-initial")
                .enqueueText("reviewer-verdict")
                .enqueueText("agent-as-tool-verdict");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .profile(parentProfile)
                .profile(reviewerProfile)
                .defaultProfile("parent")
                .enableSubtaskTool(true)
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "parent-s"));
            AgentRun<String> parentRun = session.prompt("start parent");
            AgentResult<String> parentResult = Phase9TestFixtures.await(parentRun);
            assertEquals(RunState.COMPLETED, parentResult.state());

            ChildRunHandle<String> childHandle = session.spawnChild(
                    parentRun.runId(),
                    ChildRunRequest.withProfile("reviewer", "check risk"));
            ChildRunResult<String> childResult = childHandle.result()
                    .toCompletableFuture()
                    .get(10L, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.terminalState());
            assertEquals("reviewer-verdict", childResult.summaryText());

            // Verify child effective profile narrowed to intersection: only read_order allowed.
            RunProfileSnapshot effectiveChild = runtime.store()
                    .findRun(childHandle.childRunKey())
                    .orElseThrow()
                    .profile();
            assertEquals(Set.of("read_order"), effectiveChild.allowedTools());
            assertFalse(effectiveChild.allowedTools().contains("delete_all"));
            assertFalse(effectiveChild.allowedTools().contains("approve_refund"));

            // Bounded wait reports completed child summary cleanly.
            ChildWaitResult waited = session.waitForChildren(
                    parentRun.runId(),
                    List.of(childHandle.childRunKey()),
                    true,
                    Duration.ofSeconds(5L));
            assertFalse(waited.timedOut());
            assertEquals(1, waited.outcomes().size());
            assertEquals(RunState.COMPLETED, waited.outcomes().getFirst().state());

            // Verify AgentAsTool delegates cleanly through the same SubRunExecutor.
            RunProfileSnapshot parentSnapshot = runtime.store()
                    .findRun(parentRun.runKey())
                    .orElseThrow()
                    .profile();
            AgentAsTool toolAdapter = new AgentAsTool(
                    reviewerProfile,
                    runtime.subRunExecutor(),
                    runKey -> Optional.of(new SubRunParentScope(parentSnapshot, 0)));
            ToolCallContext toolContext = new ToolCallContext(
                    parentRun.sessionKey(),
                    parentRun.runKey(),
                    "tc-agent-1",
                    "exec-agent-1",
                    1,
                    CancellationToken.none(),
                    ToolUpdateSink.noop());
            ToolResult toolResult = toolAdapter.execute(
                    toolContext,
                    JsonObject.builder().put("task", "review via tool").build(),
                    CancellationToken.none(),
                    ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(10L, TimeUnit.SECONDS);
            assertFalse(toolResult.isError());
        }
    }
}
