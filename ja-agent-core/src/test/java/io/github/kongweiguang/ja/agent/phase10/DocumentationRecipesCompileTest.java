/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputContracts;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.JaParam;
import io.github.kongweiguang.ja.agent.tool.JaTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.Tools;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compile-and-execute gate verifying the canonical README and {@code SKILL.md} recipes against the
 * real Ja 0.3.3 API so documentation can never drift out of compilation.
 *
 * @author kongweiguang
 */
class DocumentationRecipesCompileTest {
    /** Structured output record matching the README/SKILL.md recipe. */
    record IncidentReport(String severity, String summary) {
    }

    /** Sample {@code @JaTool} bean matching the README/SKILL.md recipe. */
    static final class OrderTools {
        @JaTool(name = "query_order", description = "Query order status", readOnly = true)
        public String queryOrder(
                @JaParam(description = "Order identifier") String orderId,
                ToolCallContext ctx) {
            return "tenant=" + ctx.sessionKey().tenantId() + ", order=" + orderId + ", status=PAID";
        }

        @JaTool(name = "refund_order", description = "Refund an order", requiresApproval = true)
        public String refundOrder(
                @JaParam(description = "Order identifier") String orderId) {
            return "refunded " + orderId;
        }
    }

    @Test
    void quickstartAndJsonlIdempotentRequestRecipesWork(@TempDir Path tempDir) throws Exception {
        try (AgentRuntime runtime = Ja.agent().model(ModelRef.mock("quickstart")).build()) {
            AgentRun<String> run = runtime.openSession().prompt("Hello from Ja");
            AgentResult<String> result = run.result().toCompletableFuture().join();
            assertTrue(result.isSuccess());
            assertNotNull(result.finalMessage());
        }

        MockModelProvider provider = new MockModelProvider().enqueueText("Release summary");
        try (AgentRuntime runtime = Ja.agent()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(registryWith(provider))
                .systemPrompt("Concise backend assistant.")
                .store(new JsonlAgentStore(tempDir.resolve("sessions")))
                .build()) {
            SessionKey key = new SessionKey("tenant-acme", "user-42", "session-001");
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("Summarize recent release changes.")
                    .operationKey("req-2026-001")
                    .build());
            AgentResult<String> result = run.result().toCompletableFuture().join();
            assertEquals(RunState.COMPLETED, result.state());
            assertNotNull(result.finalMessage());
        }
    }

    @Test
    void streamingToolsGuardrailAndNonBlockingHitlRecipesWork() throws Exception {
        MockModelProvider provider = new MockModelProvider()
                .enqueueToolCall(
                        "c1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "ORD-1024").build())
                .enqueueText("Refund completed.");
        ToolGuardrail guardrail = (ctx, tool, args) -> {
            if ("refund_order".equals(tool.definition().name())) {
                return new GuardrailDecision.AskApproval("Manual review required", JsonObject.empty());
            }
            return new GuardrailDecision.Allow();
        };
        var pingTool = Tools.define(
                "ping",
                "Health check",
                JsonObject.builder().put("type", "object").build(),
                ToolFlags.builder().readOnly(true).concurrencySafe(true).build(),
                (ctx, args, cancel, updates) -> CompletableFuture.completedFuture(ToolResult.text("pong")));

        try (AgentRuntime runtime = Ja.agent()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(registryWith(provider))
                .toolsFromObject(new OrderTools())
                .tool(pingTool)
                .guardrail(guardrail)
                .approvalPolicy(ApprovalPolicy.defaults())
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("Refund order ORD-1024.");
            CompletableFuture<SuspensionBatch> suspended = new CompletableFuture<>();
            StringBuilder deltas = new StringBuilder();
            try (AutoCloseable sub = run.events().onEvent(sequenced -> {
                switch (sequenced.event()) {
                    case AgentEvent.MessageDelta delta -> {
                        if (delta.delta() instanceof AssistantMessageEvent.TextDelta text) {
                            deltas.append(text.delta());
                        }
                    }
                    case AgentEvent.SuspensionOpened opened -> suspended.complete(opened.batch());
                    default -> {
                    }
                }
            })) {
                SuspensionBatch batch = suspended.get(10, TimeUnit.SECONDS);
                long revision = batch.revision();
                for (SuspensionItem item : batch.items()) {
                    if (item.state() == ItemState.PENDING) {
                        var submitted = session.submitSuspension(
                                run.runId(),
                                batch.batchId(),
                                new SuspensionSubmission(
                                        item.itemId(),
                                        revision,
                                        "approve-" + item.itemId(),
                                        "operator-alice",
                                        new ApprovalAnswer(true, "Approved by finance")));
                        revision = submitted.batch().revision();
                    }
                }
                AgentResult<String> result = run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
                assertEquals(RunState.COMPLETED, result.state());
                assertTrue(deltas.toString().contains("Refund completed."));
            }
        }
    }

    @Test
    void structuredOutputAndSubRunRecipesWork() throws Exception {
        io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures.ScriptedProvider provider =
                new io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures.ScriptedProvider()
                        .enqueueText("{\"severity\":\"HIGH\",\"summary\":\"Timeout spike\"}")
                        .enqueueText("Child summary text");
        OutputContract<IncidentReport> contract =
                OutputContracts.forRecord("incident_report_v1", IncidentReport.class);

        try (AgentRuntime runtime = Ja.agent()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(registryWith(provider))
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<IncidentReport> run = session.promptStructured(
                    UserMessage.text("Analyze timeout incident."), contract);
            AgentResult<IncidentReport> result = run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
            assertNotNull(result.value());
            assertEquals("HIGH", result.value().severity());

            ChildRunHandle<String> child = session.spawnChild(
                    run.runId(), ChildRunRequest.isolated("Summarize root cause"));
            String childSummary = child.result().toCompletableFuture().get(10, TimeUnit.SECONDS).summaryText();
            assertEquals("Child summary text", childSummary);
        }
    }

    private static ProviderRegistry registryWith(ModelProvider provider) {
        HttpTransport unusedTransport = new HttpTransport() {
            @Override
            public HttpResponseSpec execute(HttpRequestSpec request, CancellationToken cancellation) {
                throw new AssertionError("Mock provider should not perform HTTP calls");
            }

            @Override
            public void streamSse(
                    HttpRequestSpec request, SseEventListener listener, CancellationToken cancellation) {
                throw new AssertionError("Mock provider should not perform SSE calls");
            }
        };
        return ProviderRegistry.createDefault(
                        unusedTransport,
                        new JacksonJsonCodec(),
                        Credentials.fromEnvironment(),
                        RetryPolicy.none())
                .register(provider);
    }
}
