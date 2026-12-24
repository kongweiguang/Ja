<!-- @author kongweiguang -->

# Ja 1.0 Core Recipes

## 1. Streaming Events (`SequencedEvent<AgentEvent>`)

```java
AgentRun<String> run = session.prompt("Check Shanghai weather and give 3 tips.");
try (AutoCloseable sub = run.events().onEvent(sequenced -> {
    switch (sequenced.event()) {
        case AgentEvent.MessageDelta delta -> {
            if (delta.delta() instanceof AssistantMessageEvent.TextDelta text) {
                System.out.print(text.delta());
            } else if (delta.delta() instanceof AssistantMessageEvent.ThinkingDelta thinking) {
                System.out.print(thinking.delta());
            }
        }
        case AgentEvent.ToolExecutionStart start -> System.out.println("\n[start] " + start.toolName());
        case AgentEvent.ToolExecutionEnd end -> System.out.println("[end] " + end.toolName() + " err=" + end.result().isError());
        case AgentEvent.RunFailed failed -> System.err.println("\n[failed] " + failed.error().getMessage());
        default -> {}
    }
})) {
    run.result().toCompletableFuture().join();
}
```

## 2. Tools (`@JaTool`, `Tools.define`, `ToolOrigin`) & Guardrail

```java
public class OrderTools {
    @JaTool(name = "query_order", description = "Look up order status", readOnly = true, replayPolicy = ReplayPolicy.SAFE)
    public String queryOrder(@JaParam(description = "Order ID") String orderId, ToolCallContext ctx) {
        return "tenant=" + ctx.sessionKey().tenantId() + ", order=" + orderId + ", status=PAID";
    }

    @JaTool(name = "refund_order", description = "Refund an order", requiresApproval = true, replayPolicy = ReplayPolicy.NEVER)
    public String refundOrder(@JaParam(description = "Order ID") String orderId, @JaParam(description = "Amount") BigDecimal amount) {
        return "refunded " + orderId + " amount=" + amount;
    }
}

var pingTool = Tools.define(
        "ping", "Health check",
        JsonObject.builder().put("type", "object").build(),
        ToolFlags.builder().readOnly(true).concurrencySafe(true).build(),
        (ctx, args, cancel, updates) -> CompletableFuture.completedFuture(ToolResult.text("pong")));

ToolGuardrail guardrail = (ctx, tool, args) -> {
    if ("refund_order".equals(tool.definition().name())) {
        return new GuardrailDecision.AskApproval("Refund requires review", JsonObject.empty());
    }
    return new GuardrailDecision.Allow();
};
```

- Check tool source with sealed **`ToolOrigin`** (`Local` / `Extension` / `Mcp`) via **`AgentTool.origin()`**.
- `PromptSection` constructor order: **`new PromptSection(name, order, content)`**.

## 3. Typed Structured Output (`OutputContracts.forRecord`)

```java
public record IncidentReport(String severity, String summary) {}

OutputContract<IncidentReport> contract =
        OutputContracts.forRecord("incident_report_v1", IncidentReport.class);
AgentRun<IncidentReport> run = session.promptStructured(
        UserMessage.text("Analyze the timeout incident."), contract);
IncidentReport report = run.result().toCompletableFuture().join().value();
```

Register `contract` on **`AgentRuntime.Builder.outputContract(contract)`** if runs may recover across processes or runtime restarts.

## 4. Multimodal Attachments & Sub-Runs

```java
UserMessage multimodal = new UserMessage(List.of(
        TextContent.of("Compare screenshot and PDF invoice."),
        new ImageContent(imageBase64, "image/png"),
        new DocumentContent(pdfBase64, "application/pdf", "invoice.pdf")));
session.prompt(multimodal);

ChildRunHandle<String> child = session.spawnChild(parentRunId, ChildRunRequest.isolated("Summarize log errors"));
String childSummary = child.result().toCompletableFuture().join().summaryText();
```

## 5. Profiles, Budget/Cost, Transport, Queue & Custom `ModelProvider`

```java
AgentRun<?> profileRun = session.startWithProfileDefaults(ProfileRunRequest.of("default", userMessage));
OkHttpTransportOptions httpOptions = OkHttpTransportOptions.defaults(); // 10s/120s/30s/null/128/64/16/5m
PendingQueuePolicy queuePolicy = PendingQueuePolicy.defaults();         // 64 items, 2 MiB
RunBudget budget = RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build(); // auto-promoted if maxCost set
```

For custom `ModelProvider` implementations, override 3-arg **`stream(CompletionRequest, CancellationToken, ModelEventSink)`** so internal events never drop behind bounded subscriber queues.
