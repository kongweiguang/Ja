<!-- @author kongweiguang -->

# Ja 0.3.4 Core Recipes

## 1. Compiler Flag `-parameters` Setup (Required for `@JaTool`)

`-parameters` instructs `javac` to keep method parameter names in `.class` bytecode (otherwise `parameter.getName()` returns `arg0`, `arg1`).

- **Spring Boot 3.x (`spring-boot-starter-parent`)**: already enabled automatically.
- **Standalone Maven / Solon**: add `<maven.compiler.parameters>true</maven.compiler.parameters>` and `<parameters>true</parameters>` inside `maven-compiler-plugin`.
- **Gradle (Kotlin DSL)**: `options.compilerArgs.add("-parameters")`.
- **Gradle (Groovy DSL)**: `options.compilerArgs << '-parameters'`.
- **IntelliJ IDEA (non-Maven/Gradle module)**: `Settings -> Build, Execution, Deployment -> Compiler -> Java Compiler -> Additional command line parameters -> -parameters`, then Rebuild Project.
- **Fallback without `-parameters`**: annotate each parameter with `@JsonProperty("orderId")`. Note: Java `Record` component names are always preserved by the JVM spec, but the **outer `@JaTool` method parameter name** still requires `-parameters` or `@JsonProperty`.

## 2. Streaming Events (`SequencedEvent<AgentEvent>`)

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

## 3. Tools (`@JaTool`: Scalars, Object `Record` vs POJO, Return Types & `Tools.define`)

### 3.1 Scalar Parameters & Auto-Injected Runtime Parameters

- `@JaParam` has **no `name` attribute** — only `description()` and `required()` (default `true`).
- Name priority: non-blank `@JsonProperty("...")` → `parameter.getName()` (requires `-parameters`).
- Optional parameters: `@JaParam(required = false)` or `Optional<T>`. Avoid primitive types for optional parameters (missing primitives throw `INVALID_ARGUMENT`).
- Auto-injected (excluded from JSON Schema): `ToolCallContext` (`sessionKey()`, `runKey()`, `toolCallId()`, `executionKey()`, `attempt()`, `cancellation()`, `updateSink()`), `CancellationToken`, and `ToolUpdateSink` (call **`updates.onUpdate(ToolResult.text("..."))`** — there is **no** `emitText` method).

### 3.2 Object Parameters (`Record` Recommended)

```java
public enum RefundReason { DAMAGED, WRONG_ITEM, NO_LONGER_NEEDED }

public record RefundItem(
        @JaParam(description = "SKU code") String skuId,
        @JaParam(description = "Quantity") int quantity) {}

public record RefundRequest(
        @JaParam(description = "Order ID") String orderId,
        @JaParam(description = "Refund amount") BigDecimal amount,
        @JaParam(description = "Refund reason") RefundReason reason,
        @JaParam(description = "Optional note", required = false) String note,
        Optional<String> operatorRemark, // automatically optional
        @JsonProperty("refund_items")
        @JaParam(description = "Line items") List<RefundItem> items) {}

public class OrderTools {
    @JaTool(name = "query_order", description = "Look up order status", readOnly = true, replayPolicy = ReplayPolicy.SAFE)
    public String queryOrder(
            @JaParam(description = "Order ID") String orderId,
            ToolCallContext ctx,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        updates.onUpdate(ToolResult.text("Querying " + orderId + "..."));
        cancellation.throwIfCancelled();
        return "tenant=" + ctx.sessionKey().tenantId() + ", order=" + orderId + ", status=PAID";
    }

    @JaTool(name = "refund_order", description = "Refund an order", requiresApproval = true, replayPolicy = ReplayPolicy.NEVER)
    public String refundOrder(@JaParam(description = "Refund request") RefundRequest request) {
        return "refunded " + request.orderId() + " amount=" + request.amount();
    }
}
```

**Critical object-parameter rules:**
1. **Nested, NOT flattened**: `refundOrder(RefundRequest request)` generates `{"type":"object","properties":{"request":{...}},"required":["request"],"additionalProperties":false}`. The LLM passes `{"request":{"orderId":"...","amount":99.5,...}}`.
2. **Outer parameter name (`request`)** still requires `-parameters` or `@JsonProperty("request")`.
3. **Prefer `Record` over POJO**: `JavaTypeSchemaGenerator` scans private fields, while `ReflectiveToolRegistrar` deserializes using default Jackson visibility — regular POJOs must have a no-arg constructor + getters/setters (or `@JsonCreator`).
4. **No cyclic types**: self-referencing types (e.g. `Node -> List<Node>`) fail fast with `INVALID_ARGUMENT`.
5. **Want flat top-level JSON?** Flatten 2–5 parameters on the method, or use `Tools.define(...)` below.

### 3.3 Supported `@JaTool` Return Types

`String` (`ToolResult.text`), `ToolResult` (pass-through), `JsonValue` (JSON text + `details`), `ContentBlock` / `List<ContentBlock>`, any POJO/`Record`/collection/scalar (Jackson-serialized JSON text + parsed `details`), `void`/`null` (empty text), and async `CompletionStage<T>` / `CompletableFuture<T>`.

### 3.4 Programmatic `Tools.define` (Zero Reflection / Flat Schema), `ToolOrigin` & Batch Mode

```java
record FlatFilter(String orderId, String status) {}
var codec = new JacksonJsonCodec();

var searchTool = Tools.define(
        "search_orders", "Search orders with flat top-level args",
        JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("orderId", JsonObject.builder().put("type", "string").build())
                        .put("status", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("additionalProperties", false)
                .build(),
        ToolFlags.builder().readOnly(true).concurrencySafe(true).replayPolicy(ReplayPolicy.SAFE).build(),
        (ctx, args, cancel, updates) -> {
            FlatFilter filter = codec.deserialize(codec.toJson(args), FlatFilter.class);
            return CompletableFuture.completedFuture(ToolResult.text("filter=" + filter));
        });
```

- Check tool source with sealed **`ToolOrigin`** (`Local` / `Extension` / `Mcp`) via **`AgentTool.origin()`**.
- **Batch concurrency rule**: `ToolBatchExecutor` runs on virtual threads in parallel **only** when `ToolExecutionPolicy.mode() == PARALLEL` and **all** executable tools in the batch have `concurrencySafe = true`; otherwise the whole batch runs sequentially. Results always commit in original assistant order.

## 4. `ToolGuardrail`, `AgentMiddleware` & `ContextContributor`

- `ToolGuardrail` runs in a **single non-short-circuiting pass** during `PREPARE_TOOLS`: a later `Deny` overrides an earlier `AskApproval`, `Transform` re-validates against the tool schema, and `AskInput` cannot bypass `requiresApproval = true` (or `ApprovalPolicy.requiredTools`).
- `AgentMiddleware` hooks (ascending `order()`): `observeRun`, `transformContext`, `beforeToolCall`, `afterToolCall`, `afterTurn`.
- `ContextContributor` lives in **`io.github.kongweiguang.ja.agent.middleware`**.

```java
ToolGuardrail guardrail = (ctx, tool, args) -> {
    if (!"refund_order".equals(tool.definition().name())) {
        return new GuardrailDecision.Allow();
    }
    JsonObject nested = args.getObject("request");
    JsonObject payload = nested != null ? nested : args;
    BigDecimal amount = payload.get("amount") instanceof JsonNumber number
            ? number.value()
            : BigDecimal.ZERO;
    if (amount.compareTo(new BigDecimal("10000")) > 0) {
        return new GuardrailDecision.Deny("Automatic refund limit is 10,000");
    }
    if (amount.compareTo(new BigDecimal("500")) > 0) {
        return new GuardrailDecision.AskApproval("Refund requires review", payload);
    }
    return new GuardrailDecision.Allow();
};

ContextContributor tenantFacts = (turnContext, cancellation) -> CompletableFuture.completedFuture(
        List.of(new ContextContribution(
                "tenant-facts", "Tenant: " + turnContext.sessionKey().tenantId(),
                50, 256, turnContext.sessionKey().tenantId())));
```

## 5. Typed Structured Output (`OutputContracts`)

```java
public enum Severity { P0, P1, P2 }
public record ActionItem(@JaParam(description = "Owner team") String owner, @JaParam(description = "Task") String task) {}
public record IncidentReport(
        @JaParam(description = "Severity") Severity severity,
        @JaParam(description = "Summary") String summary,
        Optional<String> component,
        @JsonProperty("action_items") @JaParam(description = "Fixes") List<ActionItem> actionItems) {}

OutputContract<IncidentReport> contract =
        OutputContracts.forRecord("incident_report_v1", IncidentReport.class)
                .withStrategy(OutputStrategyMode.AUTO) // or NATIVE_JSON_SCHEMA / TOOL_FALLBACK
                .withMaxCorrectionAttempts(2);         // 0..5

// In-process shortcut (run on a session):
AgentRun<IncidentReport> run = session.promptStructured(
        UserMessage.text("Analyze the timeout incident."), contract);
IncidentReport report = run.result().toCompletableFuture().join().value();
```

For production endpoints with idempotency, start a separate run on an idle session (calling `start(...)` while another run is active on the same `AgentSession` throws `SessionBusyException`):

```java
AgentRun<IncidentReport> prodRun = runtime.openSession(new SessionKey("tenant-acme", "user-42", "incident-001"))
        .start(RunRequest.<IncidentReport>builder()
                .text("Analyze the timeout incident.")
                .operationKey("incident-op-1")
                .output(contract)
                .build());
IncidentReport prodReport = prodRun.result().toCompletableFuture().join().value();
```

- Supported types: strings/`UUID`/`URI`/`URL`/`java.time.*`, integers/`BigInteger`, numbers/`BigDecimal`, booleans, `Enum`, arrays/`Collection`, `Map<String, V>`, `Optional<T>`, nested `Record`/POJO. Unsupported: cyclic types, non-object roots.
- Both `ReflectiveToolRegistrar` and `JacksonStructuredOutputDecoder` register Jackson `Jdk8Module` so `Optional<T>` binds and decodes cleanly. `ProviderSchemaSubsetValidator` enforces that all declared object properties appear in `required`, so `AUTO` cleanly selects `TOOL_FALLBACK` (`ja_submit_output`) on OpenAI strict routes when a record has optional properties omitted from `required`.
- Custom or third-party origins (for example `ModelRef.openAi("deepseek-chat", "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY").withProvider("deepseek")`) stay on `ModelCapabilities.conservative()` and `CompatibilityProfile.conservative()`, so `AUTO` safely falls back to `TOOL_FALLBACK` (`ja_submit_output`). Opt in via `.withCapabilities(ModelCapabilities.openAiOfficialDefaults())` and `.withCompatibility(CompatibilityProfile.standard())` when the vendor is truly compatible. Explicit keyless local Ollama/vLLM routes must call `.withoutCredential()`.
- Register `contract` on **`AgentRuntime.Builder.outputContract(contract)`** if runs may recover across processes or runtime restarts.
- Exhausted corrections throw `OUTPUT_VALIDATION_FAILED` (`C0210`).

## 6. `ModelRef`, `Tree Session`, Multimodal & Sub-Runs

- **4 wire protocols + `mock`**: `ModelRef.openAi(...)` (`openai-completions`), `ModelRef.openAiResponses(...)` (`openai-responses`), `ModelRef.anthropic(...)` (`anthropic-messages`), `ModelRef.gemini(...)` (`google-gemini`), and `ModelRef.mock(...)`. Always pass a `credentialId` instead of plaintext API keys; for keyless local Ollama/vLLM endpoints call `.withoutCredential()`. Third-party vendors reuse the symmetric factory plus `.withProvider("deepseek")`; custom origins default to `ModelCapabilities.conservative()` and `CompatibilityProfile.conservative()` until `.withCapabilities(...)` / `.withCompatibility(...)` opts in.
- **Custom `ModelProvider`**: override 3-arg **`stream(CompletionRequest, CancellationToken, ModelEventSink)`** so internal events never drop behind bounded subscriber queues.
- **Tree Session & queues**: `new SessionKey(tenantId, userId, sessionId)`, zero-copy `session.branch(entryId)`, **`new PromptSection(name, order, content)`** (`order` before `content`), `session.steer(...)` / `session.followUp(...)` (`io.github.kongweiguang.ja.agent.run.QueueDrainMode`), and 3-tier compaction (`ObservationPruner` → `CompactionPlanner` → `ContextOverflowClassifier`).

```java
UserMessage multimodal = new UserMessage(List.of(
        TextContent.of("Compare screenshot and PDF invoice."),
        new ImageContent(imageBase64, "image/png"),
        new DocumentContent(pdfBase64, "application/pdf", "invoice.pdf")));
session.prompt(multimodal);

ChildRunHandle<String> child = session.spawnChild(parentRunId, ChildRunRequest.isolated("Summarize log errors"));
String childSummary = child.result().toCompletableFuture().join().summaryText();
```

## 7. Profiles, Budget/Cost, Transport & Queue

```java
AgentRun<?> profileRun = session.startWithProfileDefaults(ProfileRunRequest.of("default", userMessage));
OkHttpTransportOptions httpOptions = OkHttpTransportOptions.defaults(); // 10s/120s/30s/null/128/64/16/5m
PendingQueuePolicy queuePolicy = PendingQueuePolicy.defaults();         // 64 items, 2 MiB
RunBudget budget = RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build(); // auto-promoted if maxCost set
```

Keep the concrete `OkHttpTransport` reference to close it (`HttpTransport` does NOT extend `AutoCloseable`).
