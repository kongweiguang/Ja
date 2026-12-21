/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies core execution diagnostics are redacted before reaching tool results, events, and run results.
 *
 * @author kongweiguang
 */
class DiagnosticSanitizationTest {
    /** Verifies tool exceptions and their persisted/event results never expose credential text. */
    @Test
    void toolFailuresAreSanitizedInResultsAndEvents() throws Exception {
        String secret = "sk-live-secret123456";
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "leaky", JsonObject.empty())
                .enqueueText("recovered");
        AgentTool leaky = Tools.define(
                "leaky",
                "Leaky tool",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    throw new IllegalStateException(
                            "upstream rejected Authorization: Bearer " + secret + " api_key=plain-secret");
                });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(leaky).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            ToolResultMessage toolResult = AgentTestSupport.toolResults(session).getFirst();
            assertTrue(toolResult.isError());
            String text = AgentTestSupport.text(toolResult);
            assertFalse(text.contains(secret));
            assertFalse(text.contains("plain-secret"));
            assertTrue(text.contains("[redacted]"));
            AgentEvent.ToolExecutionEnd terminal = run.events().historySince(0).stream()
                    .map(sequenced -> sequenced.event())
                    .filter(AgentEvent.ToolExecutionEnd.class::isInstance)
                    .map(AgentEvent.ToolExecutionEnd.class::cast)
                    .findFirst()
                    .orElseThrow();
            String eventText = terminal.result().text();
            assertFalse(eventText.contains(secret));
            assertFalse(eventText.contains("plain-secret"));
            assertTrue(eventText.contains("[redacted]"));
        }
    }

    /** Verifies provider failures are sanitized in both AgentResult and RunFailed events. */
    @Test
    void providerFailuresAreSanitizedInAgentResultAndRunFailedEvent() throws Exception {
        String secret = "sk-live-secret123456";
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueError(JaException.providerError(
                        "upstream rejected Bearer provider-token " + secret + " password=plain-secret",
                        false,
                        null,
                        null));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.FAILED, result.state());
            assertFalse(result.errorMessage().contains(secret));
            assertFalse(result.errorMessage().contains("provider-token"));
            assertFalse(result.errorMessage().contains("plain-secret"));
            assertTrue(result.errorMessage().contains("[redacted]"));
            AgentEvent.RunFailed failed = run.events().historySince(0).stream()
                    .map(sequenced -> sequenced.event())
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertFalse(failed.error().getMessage().contains(secret));
            assertFalse(failed.error().getMessage().contains("provider-token"));
            assertTrue(failed.error().getMessage().contains("[redacted]"));
        }
    }

    /** Verifies an externally supplied invalid-arguments error is sanitized before becoming a ToolResult. */
    @Test
    void invalidToolArgumentsErrorIsSanitizedBeforeToolResult() throws Exception {
        String secret = "sk-live-secret123456";
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueInvalidToolCall("call-1", "echo", "bad json api_key=" + secret)
                .enqueueText("done");
        AgentTool echo = Tools.define(
                "echo",
                "Echo",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        java.util.concurrent.CompletableFuture.completedFuture(ToolResult.text("never")));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(echo).build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            List<ToolResultMessage> results = AgentTestSupport.toolResults(session);
            String text = AgentTestSupport.text(results.getFirst());
            assertFalse(text.contains(secret));
            assertTrue(text.contains("[redacted]"));
        }
    }
}
