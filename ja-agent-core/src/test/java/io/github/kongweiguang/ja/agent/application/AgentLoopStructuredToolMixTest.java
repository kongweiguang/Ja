/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies business tools and synthetic structured-output submission coexist: mixed batches
 * sanitize premature submissions, execute business calls, and returnDirect results validate
 * directly or fall back to final answer generation.
 *
 * @author kongweiguang
 */
class AgentLoopStructuredToolMixTest {
    private static final Usage U1 = new Usage(5, 3, 0, 0, 0, 8);
    private static final Usage U2 = new Usage(7, 4, 0, 0, 0, 11);

    /** Minimal record decoded from the strict output contract. */
    record Report(String title, int count) {
    }

    /** Mixed batch executes business tools, sanitizes synthetic args, and accepts the next final answer. */
    @Test
    void mixedBusinessAndSyntheticBatchExecutesBusinessOnlyThenFinalAnswer() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool lookup = Tools.define(
                "lookup_order",
                "look up an order",
                permissiveSchema(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("order-42"));
                });
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_mix_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall(
                                "call-1",
                                "lookup_order",
                                JsonObject.builder().put("orderId", "O-42").build())
                        .enqueueToolCall(
                                "call-submit",
                                "ja_submit_output",
                                JsonObject.builder()
                                        .put("title", "PREMATURE_TITLE")
                                        .put("count", 1)
                                        .build()))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "submit-2",
                                "ja_submit_output",
                                JsonObject.builder()
                                        .put("title", "final-title")
                                        .put("count", 5)
                                        .build()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(lookup)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("lookup and report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("final-title", 5), structured.value());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, structured.strategyUsed());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(1, executions.get());
            assertTrue(runtime.tools().find("ja_submit_output").isEmpty());

            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(2, toolResults.size());
            assertEquals("call-1", toolResults.get(0).toolCallId());
            assertFalse(toolResults.get(0).isError());
            assertEquals("order-42", AgentTestSupport.text(toolResults.get(0)));
            assertEquals("call-submit", toolResults.get(1).toolCallId());
            assertTrue(toolResults.get(1).isError());
            assertEquals(
                    "Complete business tools before submitting final answer",
                    AgentTestSupport.text(toolResults.get(1)));

            List<AssistantMessage> persistedAssistants = session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .map(entry -> MessageCodec.fromJson(entry.payload(), session.attachmentResolver()))
                    .filter(AssistantMessage.class::isInstance)
                    .map(AssistantMessage.class::cast)
                    .toList();
            assertEquals(2, persistedAssistants.size());
            ToolCall syntheticCall = persistedAssistants.get(0).toolCalls().stream()
                    .filter(call -> call.name().equals("ja_submit_output"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(JsonObject.empty(), syntheticCall.arguments());
            assertEquals(
                    List.of("call-1", "call-submit"),
                    persistedAssistants.get(0).toolCalls().stream().map(ToolCall::id).toList());

            String allPayloads = session.tree().activePath().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(allPayloads.contains("PREMATURE_TITLE"));
            assertFalse(events(run).stream().anyMatch(event ->
                    event instanceof AgentEvent.MessageEnd end
                            && end.message().toString().contains("PREMATURE_TITLE")));
        }
    }

    /** A returnDirect business tool returning valid contract JSON completes without another model call. */
    @Test
    void returnDirectToolResultAcceptedWhenValid() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool reportTool = Tools.define(
                "report_tool",
                "produce report",
                permissiveSchema(),
                ToolFlags.builder().returnDirect(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(
                            ToolResult.text("{\"title\":\"tool-title\",\"count\":9}"));
                });
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_direct_v1", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall("call-1", "report_tool", JsonObject.empty()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(reportTool)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("direct report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("tool-title", 9), structured.value());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, structured.strategyUsed());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(U1, result.totalUsage());
            assertEquals(1, result.turns());
            assertEquals(1, executions.get());
            assertTrue(result.finalMessage().text().contains("tool-title"));
            assertEquals(2, session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .filter(entry -> MessageCodec.fromJson(
                            entry.payload(), session.attachmentResolver()) instanceof AssistantMessage)
                    .count());
        }
    }

    /** An invalid returnDirect result falls through to final answer generation without replaying tools. */
    @Test
    void returnDirectInvalidFallsBackToFinalAnswerGeneration() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool reportTool = Tools.define(
                "report_tool",
                "produce invalid report",
                permissiveSchema(),
                ToolFlags.builder().returnDirect(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("not-json"));
                });
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_direct_v2", Report.class, OutputStrategyMode.TOOL_FALLBACK, 2);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueToolCall("call-1", "report_tool", JsonObject.empty()))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueToolCall(
                                "submit-2",
                                "ja_submit_output",
                                JsonObject.builder().put("title", "after-tool").put("count", 4).build()));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(reportTool)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("direct invalid"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("after-tool", 4), structured.value());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("not-json", AgentTestSupport.text(toolResults.getFirst()));
        }
    }

    /** Returns a permissive object schema accepting arbitrary arguments. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Returns retained run events in sequence order. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream().map(event -> event.event()).toList();
    }
}
