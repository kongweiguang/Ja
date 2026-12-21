/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.subrun.GetSubtaskResultTool;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies cross-tenant and cross-parent child result lookups are strictly rejected.
 *
 * @author kongweiguang
 */
class SubRunTenantIsolationTest {
    /** Lookup succeeds only for the exact parent partition, session, and parent run. */
    @Test
    void findChildResultRejectsCrossTenantCrossUserAndCrossParentLookups() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("parent-a-done")
                .enqueueText("child-answer")
                .enqueueText("parent-b-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).build()) {
            SessionKey parentKey = new SessionKey("tenant-a", "user-a", "parent-a");
            AgentSession parent = runtime.openSession(parentKey);
            AgentResult parentResult = AgentTestSupport.await(parent.prompt("parent-a-input"));

            ChildRunHandle child = parent.spawnChild(
                    parentResult.runId(), ChildRunRequest.isolated("child-task"));
            ChildRunResult childResult =
                    child.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.state());
            assertEquals("child-answer", childResult.finalMessage().text());
            String childSessionId = child.sessionKey().sessionId();
            String childRunId = child.run().runId();

            SubRunExecutor executor = runtime.subRunExecutor();
            Optional<ChildRunResult> own = new DefaultSubRunExecutor(runtime).findChildResult(
                    parentKey, parentResult.runId(), childSessionId, childRunId);
            assertTrue(own.isPresent());
            assertEquals(RunState.COMPLETED, own.get().state());
            assertEquals("child-answer", own.get().finalMessage().text());
            assertEquals(1, own.get().turns());
            assertNull(own.get().errorMessage());
            assertFalse(own.get().duration().isNegative());
            Optional<ChildRunResult> ownViaInterface = executor.findChildResult(
                    parentKey, parentResult.runId(), child.sessionKey(), childRunId);
            assertTrue(ownViaInterface.isPresent());
            assertEquals(childResult.childRunId(), ownViaInterface.get().childRunId());

            SessionKey crossTenant = new SessionKey("tenant-b", "user-a", "parent-a");
            assertTrue(executor.findChildResult(
                            crossTenant, parentResult.runId(), childSessionId, childRunId)
                    .isEmpty());
            assertTrue(executor.findChildResult(
                            crossTenant, parentResult.runId(), child.sessionKey(), childRunId)
                    .isEmpty());
            SessionKey crossUser = new SessionKey("tenant-a", "user-b", "parent-a");
            assertTrue(executor.findChildResult(
                            crossUser, parentResult.runId(), childSessionId, childRunId)
                    .isEmpty());
            assertTrue(executor.findChildResult(
                            parentKey, "different-parent-run", childSessionId, childRunId)
                    .isEmpty());

            SessionKey otherKey = new SessionKey("tenant-a", "user-a", "parent-b");
            AgentSession otherParent = runtime.openSession(otherKey);
            AgentResult otherResult = AgentTestSupport.await(otherParent.prompt("parent-b-input"));
            assertTrue(executor.findChildResult(
                            otherKey, otherResult.runId(), childSessionId, childRunId)
                    .isEmpty());

            GetSubtaskResultTool tool = new GetSubtaskResultTool(runtime);
            JsonObject arguments = JsonObject.builder()
                    .put("childSessionId", childSessionId)
                    .put("childRunId", childRunId)
                    .build();
            ToolCallContext crossTenantContext = new ToolCallContext(
                    crossTenant, parentResult.runId(), "turn-1", "call-1", GetSubtaskResultTool.TOOL_NAME);
            ToolResult crossTenantResult = tool.execute(
                            crossTenantContext, arguments, CancellationToken.none(), ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertTrue(crossTenantResult.isError());

            ToolCallContext otherParentContext = new ToolCallContext(
                    otherKey, otherResult.runId(), "turn-1", "call-2", GetSubtaskResultTool.TOOL_NAME);
            ToolResult otherParentResult = tool.execute(
                            otherParentContext, arguments, CancellationToken.none(), ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertTrue(otherParentResult.isError());

            ToolCallContext ownContext = new ToolCallContext(
                    parentKey, parentResult.runId(), "turn-1", "call-3", GetSubtaskResultTool.TOOL_NAME);
            ToolResult ownResult = tool.execute(
                            ownContext, arguments, CancellationToken.none(), ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);
            assertTrue(!ownResult.isError());
            assertNotNull(ownResult.text());
            assertTrue(ownResult.text().contains("child-answer"));
        }
    }

    /** Ensures cross-tenant context with null/missing partition fields stays rejected. */
    @Test
    void findChildResultReturnsEmptyForUnknownChildIdentity() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("parent-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).build()) {
            SessionKey parentKey = new SessionKey("tenant-a", "user-a", "parent-unknown");
            AgentSession parent = runtime.openSession(parentKey);
            AgentResult parentResult = AgentTestSupport.await(parent.prompt("parent-input"));
            SubRunExecutor executor = runtime.subRunExecutor();
            assertTrue(executor.findChildResult(
                            parentKey, parentResult.runId(), "missing-child", "missing-run")
                    .isEmpty());
            assertTrue(executor.findChildResult(
                            parentKey, parentResult.runId(), " ", "missing-run")
                    .isEmpty());
            assertTrue(executor.findChildResult(
                            parentKey, " ", "missing-child", "missing-run")
                    .isEmpty());
        }
    }
}
