/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.subrun.DelegateSubtaskTool;
import io.github.kongweiguang.ja.agent.application.subrun.GetSubtaskResultTool;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Verifies built-in async delegation returns immediately and result polling retrieves the completed
 * child summary strictly within parent scope.
 *
 * @author kongweiguang
 */
class DelegateSubtaskToolTest {
    private static final JacksonJsonCodec JSON = new JacksonJsonCodec();

    /** delegate_subtask does not wait for child completion and get_subtask_result reads its final summary. */
    @Test
    void delegateSubtaskReturnsImmediatelyAndGetSubtaskResultReadsCompletedSummary() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-tool", "user-tool", "parent-tool");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-delegate",
                        DelegateSubtaskTool.TOOL_NAME,
                        JsonObject.builder()
                                .put("task", "child-summary-task")
                                .put("background", "delegate-bg")
                                .put("inheritContext", false)
                                .build())
                .enqueueText("parent-finished");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueText("child-summary-answer");
        SessionRoutingProvider provider = new SessionRoutingProvider(
                parentKey.sessionId(), parentScripts, childScripts);
        CountDownLatch childReached = new CountDownLatch(1);
        CountDownLatch allowChildRequest = new CountDownLatch(1);
        AtomicBoolean heldChild = new AtomicBoolean();
        AgentMiddleware gate = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                if (!context.sessionId().equals(parentKey.sessionId())
                        && heldChild.compareAndSet(false, true)) {
                    childReached.countDown();
                    awaitLatch(allowChildRequest);
                }
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .enableSubtaskTool(true)
                .middleware(gate)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .build()) {
            assertTrue(runtime.tools().find(DelegateSubtaskTool.TOOL_NAME).isPresent());
            assertTrue(runtime.tools().find(GetSubtaskResultTool.TOOL_NAME).isPresent());
            AgentSession parentSession = runtime.openSession(parentKey);
            AgentRun parentRun = parentSession.prompt("parent-input");
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            assertEquals(RunState.COMPLETED, parentResult.state());
            assertEquals("parent-finished", parentResult.finalMessage().text());
            assertTrue(childReached.await(10, TimeUnit.SECONDS), "child should be blocked while parent completes");

            ToolResultMessage delegateResult = AgentTestSupport.toolResults(parentSession).stream()
                    .filter(result -> result.toolName().equals(DelegateSubtaskTool.TOOL_NAME))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("delegate_subtask tool result missing"));
            assertFalse(delegateResult.isError());
            JsonObject immediate = JSON.parseObject(AgentTestSupport.text(delegateResult));
            String childSessionId = immediate.getString("childSessionId");
            String childRunId = immediate.getString("childRunId");
            assertNotNull(childSessionId);
            assertTrue(childSessionId.startsWith("sub-"));
            assertNotNull(childRunId);
            assertNotNull(immediate.getString("state"));
            SessionKey childKey =
                    new SessionKey(parentKey.tenantId(), parentKey.userId(), childSessionId);
            StoredRun running = runtime.sessionStore()
                    .findRun(childKey, childRunId)
                    .orElseThrow(() -> new AssertionError("child run record missing after spawn"));
            assertFalse(running.state().isTerminal(), "parent completed while child still running");

            allowChildRequest.countDown();
            awaitCondition(
                    () -> runtime.sessionStore()
                            .findRun(childKey, childRunId)
                            .map(run -> run.state() == RunState.COMPLETED && run.finalEntryId() != null)
                            .orElse(false),
                    10,
                    "child completion");

            AgentTool getTool = runtime.tools().get(GetSubtaskResultTool.TOOL_NAME);
            ToolCallContext context = new ToolCallContext(
                    parentKey,
                    parentResult.runId(),
                    "turn-2",
                    "call-get",
                    GetSubtaskResultTool.TOOL_NAME);
            JsonObject lookupArgs = JsonObject.builder()
                    .put("childSessionId", childSessionId)
                    .put("childRunId", childRunId)
                    .build();
            ToolResult lookupResult = getTool.execute(
                            context, lookupArgs, CancellationToken.none(), ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertFalse(lookupResult.isError(), lookupResult::text);
            JsonObject payload = JSON.parseObject(lookupResult.text());
            assertEquals(childSessionId, payload.getString("childSessionId"));
            assertEquals(childRunId, payload.getString("childRunId"));
            assertEquals("COMPLETED", payload.getString("state"));
            assertEquals("child-summary-answer", payload.getString("summary"));
            assertEquals(Integer.valueOf(1), payload.getInt("turns"));
            assertTrue(payload.containsKey("errorMessage"));
            assertNull(payload.getString("errorMessage"));
        } finally {
            allowChildRequest.countDown();
        }
    }

    /** Schema and direct execution reject model-controlled identity/policy fields and invalid sizes. */
    @Test
    void delegateAndResultToolsRejectModelControlledFieldsAndInvalidArguments() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("parent-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).build()) {
            SessionKey parentKey = new SessionKey("tenant-tool", "user-tool", "parent-invalid");
            AgentSession parentSession = runtime.openSession(parentKey);
            AgentResult parentResult = AgentTestSupport.await(parentSession.prompt("parent-input"));
            ToolCallContext context = new ToolCallContext(
                    parentKey,
                    parentResult.runId(),
                    "turn-1",
                    "call-1",
                    DelegateSubtaskTool.TOOL_NAME);

            DelegateSubtaskTool delegate = new DelegateSubtaskTool(runtime);
            assertEquals(DelegateSubtaskTool.TOOL_NAME, delegate.definition().name());
            JsonObject parameters = delegate.definition().parameters();
            assertEquals("object", parameters.getString("type"));
            assertEquals(Boolean.FALSE, parameters.getBoolean("additionalProperties"));
            JsonObject properties = parameters.getObject("properties");
            assertEquals(Set.of("task", "background", "inheritContext"), properties.fields().keySet());
            assertEquals(Integer.valueOf(1), properties.getObject("task").getInt("minLength"));
            assertEquals(Integer.valueOf(20000), properties.getObject("task").getInt("maxLength"));
            assertEquals(Integer.valueOf(8000), properties.getObject("background").getInt("maxLength"));
            assertEquals("boolean", properties.getObject("inheritContext").getString("type"));
            JsonArray required = parameters.getArray("required");
            assertEquals(1, required.size());
            assertEquals("task", ((JsonString) required.get(0)).value());

            long sessionsBefore = runtime.listSessions("tenant-tool", "user-tool", 100, 0).size();
            for (String forbidden : List.of(
                    "tenantId",
                    "userId",
                    "sessionId",
                    "parentRunId",
                    "depth",
                    "maxDepth",
                    "credentials",
                    "approvalPolicy")) {
                JsonObject arguments = JsonObject.builder()
                        .put("task", "valid-task")
                        .put(forbidden, "model-controlled")
                        .build();
                ToolResult rejected = execute(delegate, context, arguments);
                assertTrue(rejected.isError(), "field should be rejected: " + forbidden);
                assertTrue(rejected.text().contains("unsupported field"));
            }
            assertTrue(execute(
                            delegate,
                            context,
                            JsonObject.builder().put("task", "x".repeat(20_001)).build())
                    .isError());
            assertTrue(execute(
                            delegate,
                            context,
                            JsonObject.builder()
                                    .put("task", "valid-task")
                                    .put("background", "b".repeat(8_001))
                                    .build())
                    .isError());
            assertTrue(execute(
                            delegate,
                            context,
                            JsonObject.builder().put("inheritContext", true).build())
                    .isError());
            assertTrue(execute(
                            delegate,
                            context,
                            JsonObject.builder()
                                    .put("task", "valid-task")
                                    .put("inheritContext", "yes")
                                    .build())
                    .isError());
            assertEquals(
                    sessionsBefore,
                    runtime.listSessions("tenant-tool", "user-tool", 100, 0).size());

            GetSubtaskResultTool getTool = new GetSubtaskResultTool(runtime);
            assertEquals(GetSubtaskResultTool.TOOL_NAME, getTool.definition().name());
            JsonObject resultSchema = getTool.definition().parameters();
            assertEquals(Boolean.FALSE, resultSchema.getBoolean("additionalProperties"));
            assertEquals(2, resultSchema.getArray("required").size());
            assertTrue(execute(
                            getTool,
                            context,
                            JsonObject.builder()
                                    .put("childSessionId", "child")
                                    .put("childRunId", "run")
                                    .put("tenantId", "evil")
                                    .build())
                    .isError());
            assertTrue(execute(
                            getTool,
                            context,
                            JsonObject.builder().put("childSessionId", "child").build())
                    .isError());
            assertTrue(execute(
                            getTool,
                            context,
                            JsonObject.builder()
                                    .put("childSessionId", "missing")
                                    .put("childRunId", "missing")
                                    .build())
                    .isError());
        }
    }

    /** Executes a tool directly with a bounded wait and returns the terminal ToolResult. */
    private static ToolResult execute(AgentTool tool, ToolCallContext context, JsonObject arguments)
            throws Exception {
        return tool.execute(context, arguments, CancellationToken.none(), ToolUpdateSink.noop())
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS);
    }

    /** Waits for one latch with a bounded test timeout. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for latch");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for latch", error);
        }
    }

    /** Polls a condition with a bounded timeout for asynchronous run transitions. */
    private static void awaitCondition(
            java.util.function.BooleanSupplier condition, long seconds, String description) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for " + description, error);
            }
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    /** Routes parent requests to one scripted provider and all child sessions to another. */
    private static final class SessionRoutingProvider implements ModelProvider {
        private final String parentSessionId;
        private final ScriptedMockProvider parentScripts;
        private final ScriptedMockProvider childScripts;

        private SessionRoutingProvider(
                String parentSessionId,
                ScriptedMockProvider parentScripts,
                ScriptedMockProvider childScripts) {
            this.parentSessionId = parentSessionId;
            this.parentScripts = parentScripts;
            this.childScripts = childScripts;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            Object sessionId = request.metadata().get("sessionId");
            return parentSessionId.equals(sessionId)
                    ? parentScripts.stream(request, cancellation)
                    : childScripts.stream(request, cancellation);
        }
    }
}
