---
name: ja-agent
description: Expert Java 21 developer skill for the Ja backend AI Agent runtime framework (`io.github.kongweiguang:ja-*`, v1.0.0). Use when building, reviewing, or debugging Java 21 agents with `Ja`, `AgentRuntime`, `AgentSession`, `AgentRun`, `@JaTool`, `ToolGuardrail`, `AgentMiddleware`, HITL suspension/resume, `OutputContract` structured output, multimodal attachments, sub-runs, JDBC/JSONL Tree Sessions, MCP, `SKILL.md` / JDBC Skills, Workspace / Docker Sandbox, Micrometer observability, `ja-agent-spring-boot-starter`, or `ja-agent-solon-starter`.
license: Apache-2.0
metadata:
  framework: Ja
  language: Java 21+
  version: "1.0.0"
---

<!-- @author kongweiguang -->

# Ja Agent Framework Skill (v1.0.0)

> **Single-file edition.** For progressive-disclosure installs that load topic references on demand, use [`skills/ja-agent/`](skills/ja-agent/SKILL.md) via `npx skills add kongweiguang/Ja`. Full AI-ready documentation: <https://kongweiguang.github.io/ja-docs/llms.txt>.

Use this skill whenever writing, refactoring, or reviewing code built on **Ja** (`io.github.kongweiguang:ja-*`), a minimal, pure Java 21 backend AI Agent runtime inspired by Pi's dual-loop architecture.

---

## CRITICAL RULES — NEVER VIOLATE THESE

### NEVER

1. **NEVER create a new `AgentRuntime` per request.** Build one shared `AgentRuntime` at startup and close it on shutdown; open sessions per request via `runtime.openSession(sessionKey)`.
2. **NEVER hardcode API keys in `ModelRef` or source code.** `ModelRef` holds a `credentialId` (e.g. `"OPENAI_API_KEY"`, `"DEEPSEEK_API_KEY"`), never a secret. Resolve secrets via `CredentialResolver` (default `Credentials.fromEnvironment()`).
3. **NEVER mix vendor AI SDKs or Jackson 3.** Do not add `com.openai:*`, `com.anthropic:*`, or `tools.jackson.core:*`. Maven Enforcer bans them transitively.
4. **NEVER store session or tenant state in `ThreadLocal`.** Core execution runs across JDK 21 virtual threads; pass `SessionKey`, `ToolCallContext`, and `CancellationToken` explicitly.
5. **NEVER abort `AgentRun` on SSE disconnect or timeout.** Closing an SSE emitter only releases that subscriber; call `run.abort(...)` only for explicit business cancellation.
6. **NEVER trust a client-supplied `sessionId` or `tenantId` alone.** Authorize ownership server-side first, then construct `new SessionKey(tenantId, userId, sessionId)`.
7. **NEVER skip `-parameters` when compiling `@JaTool` classes.** `Ja` derives JSON Schema property names from compiled Java parameter names.
8. **NEVER block on `run.result().join()` before answering a suspended HITL batch.** Listen for `AgentEvent.SuspensionOpened` or query `session.openSuspension(runId)` externally first.

### ALWAYS

1. **Compile with Java 21 (`--release 21`) and `-parameters`.** No `--enable-preview` flags are required.
2. **Use `SessionKey(tenantId, userId, sessionId)`** for multi-tenant isolation across Memory, JSONL, and JDBC stores.
3. **Use `RunRequest.builder().operationKey(...)`** on user-facing write endpoints so network retries return the existing run instead of duplicating side effects.
4. **Treat tool arguments as untrusted input.** Enforce tenant authorization, business invariants, and transactions inside `ToolGuardrail` and your service layer.
5. **Use `OutputContracts.forRecord(id, MyRecord.class)`** for Java Record structured output (strict Draft 2020-12 JSON Schema generated automatically).
6. **Use `ModelRef.mock(...)` or `MockModelProvider`** in unit tests for fast, deterministic, credential-free tests.

### API Pitfall Anti-Hallucination Checklist

| Wrong / Hallucinated | Correct Ja 1.0.0 API |
| --- | --- |
| `.sessionStore(store)` | **`.store(store)`** on `AgentRuntime.Builder` |
| `session.prompt(text, operationKey)` | **`session.start(RunRequest.builder().text(text).operationKey(operationKey).build())`** |
| `StructuredAgentRun<T>` / `.structuredResult()` | **`AgentRun<T>`** / **`.result()`** returning `CompletionStage<AgentResult<T>>` |
| `agent.approval.*` / `pendingApprovals()` / `session.resume(...)` | **`agent.suspension.*`** / **`session.openSuspension(runId)`** / **`session.submitSuspension(runId, batchId, SuspensionSubmission)`** |
| `GuardrailDecision.Deny(reason, terminate)` / `.Ask(reason)` | **`new GuardrailDecision.Allow()`** / **`new GuardrailDecision.Deny(reason)`** / **`new GuardrailDecision.Transform(arguments)`** / **`new GuardrailDecision.AskApproval(reason, argumentSummary)`** / **`new GuardrailDecision.AskInput(title, description, schema)`** |
| `sseBridge.bridge(run, 0, timeout)` / 4-arg `bridge(...)` | **`sseBridge.bridge(run, lastEventId, timeout)`** (3 args; `lastEventId` is a nullable `String`) |
| `new FileSystemSkillSource(Path.of("skills"))` | **`new FileSystemSkillSource("fs", Path.of("skills"))`** (sourceId required) |
| `child.result().join().summary()` | **`child.result().toCompletableFuture().join().summaryText()`** |
| `new WorkspaceExtension(provider, policy)` | **`new WorkspaceExtension(provider)`** (reads `provider.policy()`) |
| `OutputStrategyMode.NATIVE_SCHEMA` | **`OutputStrategyMode.NATIVE_JSON_SCHEMA`** (or `AUTO` / `TOOL_FALLBACK`) |
| `@JaParam(name = "city", description = "...")` | **`@JaParam(description = "...")`** — no `name` attribute; uses `-parameters` |
| `new PromptSection(name, content, order)` | **`new PromptSection(name, order, content)`** (`order` comes before `content`) |
| `run.events().onEvent(event -> ...)` expecting `AgentEvent` | Callback receives **`SequencedEvent<AgentEvent>`**; unwrap with **`sequenced.event()`** |
| `new OkHttpTransport()` typed as `AutoCloseable` via `HttpTransport` | `HttpTransport` does NOT extend `AutoCloseable`; keep the `OkHttpTransport` reference to close it |
| `new JaException(code, msg, ...)` | Use static factories such as `JaException.invalidArgument(...)`, `JaException.internalError(...)` |
| Spring `org.springframework.web.servlet...SseEmitter` in Solon | Solon uses **`org.noear.solon.web.sse.SseEmitter`** (optional `solon-web-sse`) |
| Single `POST /chat` returning SSE that starts a run | Split **`POST /runs`** (idempotent by `operationKey`, returns `runId`) from **`GET /runs/{runId}/events`** (dual-cursor `Last-Event-ID`, `deliveryMode: REPLAY \| LIVE`) |
| Overriding 2-arg `ModelProvider.stream(request, cancel)` for custom providers | Override 3-arg **`stream(request, cancel, ModelEventSink)`** so internal model events never drop behind bounded subscriber queues |
| Retrying with a fresh `operationKey` after `C0409` (`RUN_ADMISSION_OUTCOME_UNKNOWN`) | Never switch `operationKey`; reconcile by looking up the original `operationKey` |
| Assuming `requestCancel(...)` means terminal `CANCELLED` | Inspect **`CancelResult`** (`state`, `newlyRequested`, `terminal`) and handle `CANCEL_REQUESTED` separately from `CANCELLED` |
| Relying on `ModelProperties.credentialId` defaulting to a provider key | `credentialId` defaults to `null`; **`ModelRouteResolver`** resolves official origins only and never silently inherits primary credentials across origins/protocols |
| Passing `JdbcDialect` to `JdbcSkillSchema.ddlScript(...)` | `JdbcAgentSchema.ddlScript(JdbcDialect)` vs **`JdbcSkillSchema.ddlScript(Dialect)`** |
| Setting `maxCost` on `RunBudget` without pricing | **`RunBudget.effectiveCostPolicy()`** promotes to **`CostPolicy.REQUIRE_PRICING`** and fails fast when pricing is missing |
| Guessing tool source from name prefixes | Use sealed **`ToolOrigin`** (`Local` / `Extension` / `Mcp`) via **`AgentTool.origin()`** |

---

## Maven Coordinates (v1.0.0)

Group ID for all modules: `io.github.kongweiguang`.

| Module | Artifact ID | Purpose |
| --- | --- | --- |
| Model & streaming | `ja-ai` | `ModelRef`, `Message`, `AttachmentLimits`, `JsonObject`, `EventStream`, OpenAI Completions / Responses / Anthropic / Gemini / Mock adapters |
| Core runtime | `ja-agent-core` | `Ja`, `AgentRuntime`, `AgentSession`, `AgentRun`, `@JaTool`, `ToolGuardrail`, `AgentMiddleware`, Tree Session, unified Suspension/HITL, `OutputContracts`, Sub-runs, Memory & JSONL stores |
| JDBC persistence | `ja-agent-store-jdbc` | Multi-tenant PostgreSQL 16 / MySQL 8.4 / H2 `JdbcAgentStore` & `JdbcAgentSchema` (`ja_schema_version` + 10 store tables, `ddlScript(JdbcDialect)`) |
| MCP client | `ja-agent-mcp` | Streamable HTTP & stdio `McpExtension` with lazy discovery, `DispatchState`/`OUTCOME_UNKNOWN`, SSRF `McpEndpointPolicy`, ref-counted session LRU+TTL, and `onSnapshotChanged` |
| Skills catalog | `ja-agent-skills` | `SkillsExtension` (single-tenant and `scoped(SkillCatalogResolver)`) with `onSnapshotChanged` refresh hooks, loading `SKILL.md` lazily via `read_skill` |
| JDBC Skills | `ja-agent-skills-jdbc` | Single-table `ja_skill` `JdbcSkillSource`, `JdbcSkillSchema` (`ja_schema_version`, `ddlScript(Dialect)`), and separate admin `JdbcSkillWriter` over JDK `DataSource` |
| Workspace | `ja-agent-workspace` | Pure-JDK `Workspace` SPI, `LocalWorkspaceProvider` (`SANDBOXED`/`ROOTED`, `maxScannedEntries`, commands off by default), and `WorkspaceExtension(provider)` |
| Docker Sandbox | `ja-agent-sandbox-docker` | Zero-heavy-dependency Docker CLI sandbox (`DockerWorkspaceProvider`, `DockerSecurityPolicy`, `network=none` default, `ja.namespace`/`ja.owner` labels, `OUTCOME_UNKNOWN` mapping) |
| Observability | `ja-agent-observability` | `JaObservability.create(...)` returning `ObservabilityMiddleware` (wire both `.middleware(obs)` and `.operationalMetrics(obs.metrics())`) for low-cardinality Micrometer metrics (including lease, recovery, admission, SSE, MCP, and sandbox gauges/timers), `Observation`, and `OtelExecutionTraceBridge` |
| Spring Boot Starter | `ja-agent-spring-boot-starter` | Spring Boot `3.5.14` auto-config (`AgentRuntime`, Memory/JSONL/JDBC `AgentStore`), `ModelRouteResolver`, `@JaTool` scan, `OtelExecutionTraceBridge`, `JaAgentHealthIndicator`, `AgentSseBridge` |
| Solon Starter | `ja-agent-solon-starter` | Solon `4.1.1` SPI plugin auto-config, explicit `Props` binding (Memory/JSONL/JDBC, `temperature`, `http.*`, `sse.max-timeout`, tri-state `autoRecovery`), `ModelRouteResolver`, `@JaTool` scan, `OtelExecutionTraceBridge`, `solon-web-sse` `AgentSseBridge` |
| Testkit | `ja-agent-testkit` | `test`-scope `ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario`, `ManualClock`, `FaultInjectingStore`, `StoreContract` |

Core libraries (`ja-ai`, `ja-agent-core`) have **zero Spring, Solon, or Micrometer dependencies**.

Always enable `-parameters` in Maven:

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-compiler-plugin</artifactId>
  <version>3.13.0</version>
  <configuration>
    <release>21</release>
    <parameters>true</parameters>
  </configuration>
</plugin>
```

---

## Mental Model

```text
AgentRuntime  (1 per app, thread-safe, holds frozen config & shared executors)
  └── AgentSession  (1 per SessionKey(tenantId, userId, sessionId), serializes runs)
        └── AgentRun<T>  (1 per prompt, exposes state(), events(), result(), abort())
              └── EventStream<AgentEvent, AgentResult<T>>  (bounded replay + isolated subscribers)
```

---

## Verified Recipes

### 1. Standalone Runtime & Real Providers

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.nio.file.Path;

ModelRef model = ModelRef.openAiCompatible(
        "deepseek", "deepseek-chat", "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY");

try (AgentRuntime runtime = Ja.agent()
        .model(model)
        .systemPrompt("你是一个严谨的后端助手。")
        .store(new JsonlAgentStore(Path.of(".ja-sessions")))
        .build()) {
    SessionKey key = new SessionKey("tenant-acme", "user-42", "session-001");
    var session = runtime.openSession(key);

    // Explicit operationKey prevents duplicate runs on network retries.
    AgentRun<String> run = session.start(RunRequest.<String>builder()
            .text("总结一下最近的发布变更。")
            .operationKey("req-2026-001")
            .build());
    AgentResult<String> result = run.result().toCompletableFuture().join();
    if (result.isSuccess() && result.finalMessage() != null) {
        System.out.println(result.finalMessage().text());
    }
}
```

### 2. Streaming Events (Java 21 Pattern Matching)

```java
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;

AgentRun<String> run = session.prompt("查一下上海的天气并整理成三条建议。");
try (AutoCloseable sub = run.events().onEvent(sequenced -> {
    switch (sequenced.event()) {
        case AgentEvent.MessageDelta delta -> {
            if (delta.delta() instanceof AssistantMessageEvent.TextDelta text) {
                System.out.print(text.delta());
            } else if (delta.delta() instanceof AssistantMessageEvent.ThinkingDelta thinking) {
                System.out.print(thinking.delta());
            }
        }
        case AgentEvent.ToolExecutionStart start ->
                System.out.println("\n[tool start] " + start.toolName());
        case AgentEvent.ToolExecutionEnd end ->
                System.out.println("[tool end] " + end.toolName() + " error=" + end.result().isError());
        case AgentEvent.RunFailed failed ->
                System.err.println("\n[failed] " + failed.error().getMessage());
        default -> {
        }
    }
})) {
    run.result().toCompletableFuture().join();
}
```

### 3. Tools (`@JaTool` & `Tools.define`) & Guardrail

```java
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.tool.JaParam;
import io.github.kongweiguang.ja.agent.tool.JaTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.Tools;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;

public class OrderTools {
    @JaTool(name = "query_order", description = "按订单号查询状态", readOnly = true)
    public String queryOrder(
            @JaParam(description = "订单编号，例如 ORD-1024") String orderId,
            ToolCallContext ctx) { // Injected by Ja; excluded from JSON Schema
        String tenantId = ctx.sessionKey().tenantId();
        return "tenant=" + tenantId + ", order=" + orderId + ", status=PAID";
    }

    @JaTool(name = "refund_order", description = "发起订单退款", requiresApproval = true)
    public String refundOrder(
            @JaParam(description = "订单编号") String orderId,
            @JaParam(description = "退款金额（元）") BigDecimal amount) {
        return "refunded " + orderId + " amount=" + amount;
    }
}

// Programmatic tool (no reflection):
var pingTool = Tools.define(
        "ping",
        "返回服务健康状态",
        JsonObject.builder().put("type", "object").build(),
        ToolFlags.builder().readOnly(true).concurrencySafe(true).build(),
        (ctx, args, cancel, updates) -> CompletableFuture.completedFuture(ToolResult.text("pong")));

// Guardrail evaluated before every tool execution:
ToolGuardrail guardrail = (ctx, tool, args) -> {
    if ("refund_order".equals(tool.definition().name())) {
        return new GuardrailDecision.AskApproval("退款操作需要人工复核", JsonObject.empty());
    }
    return new GuardrailDecision.Allow();
};
```

### 4. HITL Approval Suspend & Resume (Bounded & Terminal-Aware)

```java
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

AgentRun<String> run = session.prompt("给订单 ORD-1024 退款 128 元");
CompletableFuture<AgentResult<String>> resultFuture = run.result().toCompletableFuture();
Instant deadline = Instant.now().plus(Duration.ofMinutes(2));

while (!resultFuture.isDone() && !run.state().isTerminal()) {
    if (!Instant.now().isBefore(deadline)) {
        run.abort("Timed out waiting for approval");
        throw new TimeoutException("Run did not finish before deadline: " + run.runId());
    }
    boolean handled = false;
    Optional<SuspensionBatch> open = session.openSuspension(run.runId());
    if (open.isPresent() && open.get().state() == SuspensionState.OPEN) {
        SuspensionBatch batch = open.get();
        long revision = batch.revision();
        for (SuspensionItem item : batch.items()) {
            if (item.state() == ItemState.PENDING && item.request() instanceof ApprovalRequest approval) {
                var submitted = session.submitSuspension(
                        run.runId(),
                        batch.batchId(),
                        new SuspensionSubmission(
                                item.itemId(),
                                revision,
                                "approve-" + item.itemId(),
                                "operator-alice",
                                new ApprovalAnswer(true, "Approved " + approval.toolName())));
                revision = submitted.batch().revision();
                handled = true;
            }
        }
    }
    if (!handled) {
        Thread.sleep(50L);
    }
}

Duration remaining = Duration.between(Instant.now(), deadline);
long timeoutMs = Math.max(1L, remaining.toMillis());
AgentResult<String> result = resultFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
if (result.isSuccess() && result.finalMessage() != null) {
    System.out.println(result.finalMessage().text());
}
```

### 5. Typed Structured Output (`OutputContracts.forRecord`)

```java
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputContracts;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.model.UserMessage;

public record IncidentReport(String severity, String summary) {}

OutputContract<IncidentReport> contract =
        OutputContracts.forRecord("incident_report_v1", IncidentReport.class);

AgentRun<IncidentReport> run = session.promptStructured(
        UserMessage.text("分析这次超时故障，按 severity 和 summary 输出。"), contract);
AgentResult<IncidentReport> result = run.result().toCompletableFuture().join();
IncidentReport report = result.value();
```

`session.promptStructured(msg, contract)` is suitable for in-process execution and approval
suspension/resume while the same `AgentRuntime` is live. Cross-process recovery or recovery after a
runtime restart requires registering the contract on `AgentRuntime.Builder.outputContract(contract)`
when building the runtime.

### 6. Multimodal Attachments & Sub-Runs

```java
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.List;

UserMessage multimodal = new UserMessage(List.of(
        TextContent.of("对比截图和 PDF 账单里的金额是否一致。"),
        new ImageContent(imageBase64, "image/png"),
        new DocumentContent(pdfBase64, "application/pdf", "invoice.pdf")));
session.prompt(multimodal);

// Code-driven isolated sub-run (or enableSubtaskTool(true) for model-driven delegate_subtask):
ChildRunHandle<String> child = session.spawnChild(parentRunId, ChildRunRequest.isolated("总结这份日志的报错根因"));
String childSummary = child.result().toCompletableFuture().join().summaryText();
```

### 7. Spring Boot 3.5 Starter (Separate Create & SSE Reconnect)

Dependency: `io.github.kongweiguang:ja-agent-spring-boot-starter:1.0.0` (+ `spring-boot-starter-web` for SSE).

```yaml
ja:
  agent:
    model:
      provider: deepseek
      name: deepseek-chat
      api: openai-completions
      endpoint: https://api.deepseek.com/v1/chat/completions
      credential-id: DEEPSEEK_API_KEY # default is null (ModelRouteResolver handles official origins)
      temperature: 0.2
    store:
      type: jdbc # MEMORY (default) | JSONL | JDBC (requires ja-agent-store-jdbc + DataSource)
      auto-install-schema: false # verify schema at startup; install DDL explicitly in prod
    # auto-recovery: omitted/null defaults to true for JDBC, false otherwise
    sse:
      max-timeout: 10m
    http:
      connect-timeout: 10s
      read-timeout: 120s
      write-timeout: 30s
      max-requests: 128
      max-requests-per-host: 64
      max-idle-connections: 16
      keep-alive-duration: 5m
    pending-queue:
      max-items: 64
      max-bytes: 2097152
    budget:
      cost-policy: track-if-available # auto-promoted to REQUIRE_PRICING when max-cost-amount and max-cost-currency are set
```

```java
@RestController
public class RunController {
    private final AgentRuntime runtime;
    private final AgentSseBridge sseBridge;

    public RunController(AgentRuntime runtime, AgentSseBridge sseBridge) {
        this.runtime = runtime;
        this.sseBridge = sseBridge;
    }

    public record CreateRunRequest(String sessionId, String prompt, String operationKey) {}
    public record CreateRunResponse(String sessionId, String runId, String state) {}

    // 1. Create / start run idempotently by operationKey.
    // On C0409 (RUN_ADMISSION_OUTCOME_UNKNOWN), never switch operationKey — query the original key.
    @PostMapping("/runs")
    public ResponseEntity<CreateRunResponse> createRun(@RequestBody CreateRunRequest request) {
        SessionKey sessionKey = new SessionKey("tenant-acme", "user-42", request.sessionId());
        AgentRun<String> run = runtime.openSession(sessionKey).start(RunRequest.<String>builder()
                .text(request.prompt())
                .operationKey(request.operationKey())
                .build());
        return ResponseEntity.accepted()
                .body(new CreateRunResponse(run.sessionId(), run.runId(), run.state().name()));
    }

    // 2. Subscribe or reconnect with dual-cursor Last-Event-ID (journalCursor:streamEpoch:liveSequence).
    // Wire frames carry deliveryMode: REPLAY | LIVE.
    @GetMapping(path = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRun(
            @PathVariable String runId,
            @RequestParam String sessionId,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        RunKey runKey = new RunKey(new SessionKey("tenant-acme", "user-42", sessionId), runId);
        return sseBridge.bridge(runKey, lastEventId, Duration.ofMinutes(5));
    }
}
```

### 8. Solon 4.1 Starter (Separate Create & SSE Reconnect)

Dependency: `io.github.kongweiguang:ja-agent-solon-starter:1.0.0` (+ optional `org.noear:solon-web-sse:4.1.1` for SSE).

```java
@Controller
public class RunController {
    @Inject
    private AgentRuntime runtime;

    @Inject
    private AgentSseBridge sseBridge;

    public record CreateRunRequest(String sessionId, String prompt, String operationKey) {}
    public record CreateRunResponse(String sessionId, String runId, String state) {}

    @Post
    @Mapping("/runs")
    public CreateRunResponse createRun(@Body CreateRunRequest request) {
        SessionKey sessionKey = new SessionKey("tenant-acme", "user-42", request.sessionId());
        AgentRun<String> run = runtime.openSession(sessionKey).start(RunRequest.<String>builder()
                .text(request.prompt())
                .operationKey(request.operationKey())
                .build());
        return new CreateRunResponse(run.sessionId(), run.runId(), run.state().name());
    }

    @Get
    @Mapping("/runs/{runId}/events")
    public SseEmitter streamRun(
            @Path("runId") String runId,
            @Param("sessionId") String sessionId,
            @Header("Last-Event-ID") String lastEventId) {
        RunKey runKey = new RunKey(new SessionKey("tenant-acme", "user-42", sessionId), runId);
        return sseBridge.bridge(runKey, lastEventId, Duration.ofMinutes(5));
    }
}
```

### 9. Production Companion Modules & Hardening APIs

```java
// JDBC AgentStore (ja_schema_version + 10 store tables; PG16 / MySQL 8.4 utf8mb4_0900_bin / H2)
// Pre-1.0 ja_run.first_entry_id migration (for nullable entryless accounting runs):
//   PostgreSQL/H2: ALTER TABLE ja_run ALTER COLUMN first_entry_id DROP NOT NULL
//   MySQL:         ALTER TABLE ja_run MODIFY COLUMN first_entry_id VARCHAR(128) NULL
// On startup AgentRuntime calls reconcileOpenChildWaits() (scanning listAllSessions/SUSPENDED runs even if autoRecovery=false).
JdbcAgentSchema.install(dataSource);
String agentDdl = JdbcAgentSchema.ddlScript(JdbcDialect.POSTGRESQL);
JdbcAgentStore store = new JdbcAgentStore(dataSource);

// Durable cancellation & lease renewal (RenewResult: RENEWED | CANCEL_REQUESTED | FENCE_LOST)
CancelResult cancel = store.requestCancel(new CancelRequest(runKey, "cancel-op-1", "operator", "user cancel"));

// Profile-default typed run & graceful two-phase drain (RUNNING -> DRAINING -> CLOSING -> CLOSED)
AgentRun<?> profileRun = session.startWithProfileDefaults(ProfileRunRequest.of("default", userMessage));
DrainResult drained = runtime.drain(Duration.ofSeconds(15));

// Transport, queue, and cost policy defaults
OkHttpTransportOptions httpOptions = OkHttpTransportOptions.defaults(); // 10s/120s/30s/null/128/64/16/5m
PendingQueuePolicy queuePolicy = PendingQueuePolicy.defaults(); // 64 items, 2 MiB
RunBudget budget = RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build();

// MCP (Streamable HTTP; redirects disabled by default; optional McpEndpointPolicy SSRF guard)
McpExtension mcp = new McpExtension(new McpServerConfig("docs", URI.create("https://mcp.example.com/mcp")));

// Skills (lazy SKILL.md directory + read_skill tool + refresh hook)
SkillsExtension skills = new SkillsExtension(new FileSystemSkillSource("fs", Path.of("skills")));

// JDBC Skills (ja_schema_version + single table ja_skill)
JdbcSkillSchema.install(dataSource);
String skillDdl = JdbcSkillSchema.ddlScript(JdbcSkillSchema.Dialect.POSTGRESQL);
JdbcSkillSource skillSource = new JdbcSkillSource(dataSource, new SkillScope("tenant-acme", "default"));
JdbcSkillWriter skillWriter = new JdbcSkillWriter(dataSource, new SkillScope("tenant-acme", "default"));

// Pure-JDK Local Workspace (maxScannedEntries=10_000 default, commands disabled by default)
var workspace = LocalWorkspaceProvider.sandboxed(Path.of(".ja-workspaces"), WorkspacePolicy.defaults());
WorkspaceExtension workspaceExt = new WorkspaceExtension(workspace);

// Docker Sandbox (DockerSecurityPolicy defaults: --cap-drop=ALL, no-new-privileges, --pids-limit=256, network=none)
var docker = new DockerWorkspaceProvider(DockerSandboxOptions.builder("alpine:3.20").build());
WorkspaceExtension dockerExt = new WorkspaceExtension(docker);

// Micrometer Observability (wire BOTH middleware and operationalMetrics for live runtime gauges)
ObservabilityMiddleware observability = JaObservability.create(
        meterRegistry, ObservationRegistry.NOOP, JaObservabilityOptions.defaults());
// On AgentRuntime.Builder:
//   .middleware(observability)
//   .operationalMetrics(observability.metrics())
```

### 10. Deterministic Unit Testing

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;

MockModelProvider provider = new MockModelProvider()
        .enqueueToolCall("c1", "query_order", JsonObject.builder().put("orderId", "ORD-1024").build())
        .enqueueText("Order ORD-1024 is paid.");

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.mock("test-model"))
        .providerRegistry(ProviderRegistry.createDefault(
                transport, new JacksonJsonCodec(), Credentials.fromEnvironment(), RetryPolicy.none())
                .register(provider))
        .toolsFromObject(new OrderTools())
        .build()) {
    var result = runtime.openSession().prompt("查订单 ORD-1024").result().toCompletableFuture().join();
    assertThat(result.state()).isEqualTo(RunState.COMPLETED);
}
```
