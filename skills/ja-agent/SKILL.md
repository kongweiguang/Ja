---
name: ja-agent
description: >
  Builds, reviews, and debugs Java 21 backend AI agents using the Ja framework (`io.github.kongweiguang:ja-*`, v0.3.3).
  Use when working with `Ja`, `AgentRuntime`, `AgentSession`, `AgentRun`, `@JaTool`, `ToolGuardrail`, `AgentMiddleware`,
  `ToolOrigin`, HITL `SuspensionBatch`, `OutputContract` structured output, multimodal attachments, sub-runs,
  JDBC/JSONL Tree Sessions, MCP, `SKILL.md`/JDBC Skills, Workspace/Docker Sandbox, Micrometer observability,
  `ja-agent-spring-boot-starter`, or `ja-agent-solon-starter`.
license: Apache-2.0
compatibility: Requires Java 21+ with the -parameters compiler flag. Works with Claude Code, Codex, Cursor, Antigravity, Windsurf, and Cline.
metadata:
  framework: Ja
  language: Java 21+
  version: "0.3.3"
  docs: https://kongweiguang.github.io/ja-docs/
---

<!-- @author kongweiguang -->

# Ja Agent Framework Skill (v0.3.3)

Follow these rules whenever generating, refactoring, or reviewing Java 21 code built on **Ja** (`io.github.kongweiguang:ja-*`). For full documentation, consult <https://kongweiguang.github.io/ja-docs/>.

## Critical Rules

### NEVER
1. **NEVER create a new `AgentRuntime` per request.** Build one shared `AgentRuntime` at startup, call `drain(Duration)` then `close()` on shutdown, and open sessions per request via `runtime.openSession(sessionKey)`.
2. **NEVER hardcode API keys in `ModelRef` or source code.** Pass a `credentialId` (e.g. `"OPENAI_API_KEY"`, `"DEEPSEEK_API_KEY"`) resolved via `CredentialResolver`.
3. **NEVER add vendor AI SDKs or Jackson 3.** Maven Enforcer bans `com.openai:*`, `com.anthropic:*`, and `tools.jackson.core:*` transitively. Ja pins **Jackson 2.19.4** to stay aligned with Spring Boot 3.5, Solon 4.1, and NetworkNT 1.5.9 (isolated behind `JsonCodec` and domain `JsonValue`).
4. **NEVER store session or tenant state in `ThreadLocal`.** Core execution runs on JDK 21 virtual threads; pass `SessionKey`, `ToolCallContext`, and `CancellationToken` explicitly.
5. **NEVER abort `AgentRun` on SSE disconnect or timeout.** Closing an SSE emitter only releases that subscriber.
6. **NEVER trust a client-supplied `tenantId` or `sessionId` alone.** Authorize ownership server-side first, then construct `new SessionKey(tenantId, userId, sessionId)`.
7. **NEVER omit `-parameters` when compiling `@JaTool` classes.** Without it, `parameter.getName()` erases to `arg0`, `arg1` (Spring Boot 3.x parent enables it automatically; standalone Maven, Solon, Gradle, and manual IDEA modules must enable it or annotate `@JsonProperty("...")`).
8. **NEVER switch `operationKey` after `C0409` (`RUN_ADMISSION_OUTCOME_UNKNOWN`).** Reconcile by querying the original `operationKey`.
9. **NEVER assume `store.requestCancel(...)` means terminal `CANCELLED`.** Check `CancelResult(runKey, state, newlyRequested, terminal)`: `state()` is the durable lifecycle state (remains `RUNNING` while cancel intent is persisted), `StoredRun.effectiveState()` projects `CANCEL_REQUESTED`, `newlyRequested()` reports whether intent was freshly recorded, and `terminal()` reports whether the run reached a terminal state.
10. **NEVER block on `run.result().join()` before answering a suspended HITL batch.**

### ALWAYS
1. Compile with `--release 21` and `-parameters` (no `--enable-preview`).
2. Import `io.github.kongweiguang:ja-bom:0.3.3` for aligned module versions (and include an SLF4J binding such as `logback-classic` in the application).
3. Pass `RunRequest.builder().operationKey(...)` on user-facing write endpoints.
4. Split `POST /runs` (idempotent create, returns `runId`) from `GET /runs/{runId}/events` (reconnectable SSE with `Last-Event-ID`).
5. Prefer **Java `Record`** for `@JaTool` object parameters and `OutputContracts.forRecord(id, MyRecord.class)` for structured output (register on `AgentRuntime.Builder.outputContract(...)` if cross-process recovery is needed).
6. Use `ModelRef.mock(...)`, `MockModelProvider`, or `ja-agent-testkit` for deterministic, credential-free tests.

## API Pitfall Anti-Hallucination Checklist

| Wrong / Hallucinated / `0.3.0–0.3.2` | Correct Ja 0.3.3 API |
| --- | --- |
| `.sessionStore(store)` | **`.store(store)`** on `AgentRuntime.Builder` |
| `session.prompt(text, operationKey)` | **`session.start(RunRequest.builder().text(text).operationKey(opKey).build())`** |
| `StructuredAgentRun<T>` / `.structuredResult()` | **`AgentRun<T>`** / **`.result()`** (`CompletionStage<AgentResult<T>>`) |
| `agent.approval.*` / `pendingApprovals()` / `session.resume(...)` | **`agent.suspension.*`** / **`session.openSuspension(runId)`** / **`session.submitSuspension(runId, batchId, SuspensionSubmission)`** |
| `GuardrailDecision.Deny(reason, terminate)` / `.Ask(reason)` | **`Allow()`** / **`Deny(reason)`** / **`Transform(args)`** / **`AskApproval(reason, summary)`** / **`AskInput(title, desc, schema)`** |
| `sseBridge.bridge(run, 0, timeout)` / 4-arg `bridge(...)` | **`sseBridge.bridge(runKey, lastEventId, timeout)`** (3 args; nullable `String`) |
| `new FileSystemSkillSource(Path.of("skills"))` | **`new FileSystemSkillSource("fs", Path.of("skills"))`** |
| `new WorkspaceExtension(provider, policy)` | **`new WorkspaceExtension(provider)`** |
| `new PromptSection(name, content, order)` | **`new PromptSection(name, order, content)`** |
| `@JaParam(name = "city", description = "...")` | **`@JaParam(description = "...")`** (use `@JsonProperty("...")` to override name) |
| `updates.emitText("...")` | **`updates.onUpdate(ToolResult.text("..."))`** (`ToolUpdateSink` only has `onUpdate(ToolResult)`) |
| Expecting single-object `@JaTool` param to flatten to root JSON | **Nested under param name** (`{"request": {...}}`); use flat params or `Tools.define(...)` for flat root JSON |
| Private-field-only POJO without setters/`@JsonCreator` in `@JaTool` | **Prefer Java `Record`**, or give POJO a no-arg constructor + getters/setters |
| `disableModelInvocation: true` in `SKILL.md` YAML frontmatter | **`disable-model-invocation: true`** (strict kebab-case boolean) |
| `ContextContributor` in `ja.agent.context` | **`io.github.kongweiguang.ja.agent.middleware.ContextContributor`** |
| `child.result().join().summary()` | **`child.result().toCompletableFuture().join().summaryText()`** |
| `OutputStrategyMode.NATIVE_SCHEMA` | **`OutputStrategyMode.NATIVE_JSON_SCHEMA`** |
| `run.events().onEvent(e -> ...)` expecting `AgentEvent` | Unwrap **`SequencedEvent<AgentEvent>`** via **`sequenced.event()`** |
| `QueueDrainMode` in `ja.agent.internal` | **`io.github.kongweiguang.ja.agent.run.QueueDrainMode`** |
| Overriding 2-arg `ModelProvider.stream(req, cancel)` | Override 3-arg **`stream(req, cancel, ModelEventSink)`** |
| `JdbcSkillSchema.ddlScript(JdbcDialect)` | `JdbcAgentSchema.ddlScript(JdbcDialect)` vs **`JdbcSkillSchema.ddlScript(Dialect)`** |
| Guessing tool source from name prefix | Use sealed **`ToolOrigin`** (`Local` / `Extension` / `Mcp`) via **`AgentTool.origin()`** |
| Wiring only `.middleware(obs)` for live gauges | Wire **both** `.middleware(obs)` **and** `.operationalMetrics(obs.metrics())` |
| Expecting `ModelProperties.credentialId` to default to a key | Defaults to `null`; **`ModelRouteResolver`** resolves official origins only |
| Leaving `credentialId` null for a keyless local Ollama/vLLM route | Call **`.withoutCredential()`** in Java, or set **`ja.agent.model.anonymous: true`** (`ja.agent.compaction.summary.model-anonymous: true`) in starter YAML |
| Passing embedded userinfo in `ModelRef.withEndpoint(URI)` | Rejected with `INVALID_ARGUMENT`; pass a `credentialId` instead |

## Maven Coordinates (v0.3.3)

Group ID: `io.github.kongweiguang`. Core modules (`ja-ai`, `ja-agent-core`) have zero Spring, Solon, or Micrometer dependencies.

| Artifact ID | Purpose |
| --- | --- |
| `ja-bom` | Bill of Materials aligning all Ja modules (does not override Spring/Jackson BOMs) |
| `ja-ai` | `ModelRef`, `Message`, `AttachmentLimits`, `OkHttpTransportOptions`, `ModelEventSink`, `JsonCodec`, 5 streaming adapters |
| `ja-agent-core` | `Ja`, `AgentRuntime`, `AgentSession`, `AgentRun`, `@JaTool`, `ToolGuardrail`, Tree Session, HITL, `OutputContracts`, Sub-runs |
| `ja-agent-store-jdbc` | `ja_schema_version` + 10 tables (`JdbcAgentStore`, `JdbcAgentSchema.ddlScript(JdbcDialect)`) |
| `ja-agent-mcp` | Streamable HTTP / stdio MCP (`McpExtension`, `McpEndpointPolicy`, `DispatchState`, `onSnapshotChanged`) |
| `ja-agent-skills` | Lazy `SKILL.md` catalog (`SkillsExtension`, `scoped(...)`, `onSnapshotChanged`) |
| `ja-agent-skills-jdbc` | `ja_schema_version` + `ja_skill` (`JdbcSkillSource`, `JdbcSkillWriter`, `JdbcSkillSchema.ddlScript(Dialect)`) |
| `ja-agent-workspace` | Pure-JDK `Workspace` SPI (`LocalWorkspaceProvider`, `maxScannedEntries = 10_000`, `WorkspaceExtension`) |
| `ja-agent-sandbox-docker` | Docker CLI sandbox (`DockerWorkspaceProvider`, `DockerSecurityPolicy`, `network=none`, `OUTCOME_UNKNOWN`) |
| `ja-agent-observability` | `JaObservability.create(...)` (37 Micrometer metrics + 7 Observations + `OtelExecutionTraceBridge`) |
| `ja-agent-spring-boot-starter` | Spring Boot `3.5.14` auto-config, JDBC store, `ModelRouteResolver`, `JaAgentHealthIndicator`, `AgentSseBridge` |
| `ja-agent-solon-starter` | Solon `4.1.1` SPI plugin, explicit `Props`, `ModelRouteResolver`, `solon-web-sse` `AgentSseBridge` |
| `ja-agent-testkit` | `test`-scope `ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario`, `ManualClock`, `FaultInjectingStore`, `StoreContract` |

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

## Mental Model

```text
AgentRuntime  (1 per app · shared · drainable: RUNNING -> DRAINING -> CLOSING -> CLOSED)
  └── AgentSession  (1 per SessionKey(tenantId, userId, sessionId) · serializes runs)
        └── AgentRun<T>  (state(), events(), result(), abort())
              └── EventStream<AgentEvent, AgentResult<T>>  (bounded replay + isolated subscribers)
```

## Fastest Standalone Starter

```java
ModelRef model = ModelRef.openAi("deepseek-chat", "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY")
        .withProvider("deepseek");
// Keyless local Ollama/vLLM: ModelRef.openAi("qwen3", "http://localhost:11434/v1").withoutCredential()

try (AgentRuntime runtime = Ja.agent()
        .model(model)
        .systemPrompt("Be concise and accurate.")
        .store(new JsonlAgentStore(Path.of(".ja-sessions")))
        .build()) {
    var session = runtime.openSession(new SessionKey("tenant-acme", "user-42", "session-001"));
    AgentRun<String> run = session.start(RunRequest.<String>builder()
            .text("Summarize recent release changes.")
            .operationKey("req-2026-001")
            .build());
    AgentResult<String> result = run.result().toCompletableFuture().join();
    if (result.isSuccess() && result.finalMessage() != null) {
        System.out.println(result.finalMessage().text());
    }
}
```

## Reference Routing (Read On Demand)

| When you need... | Read this file |
| --- | --- |
| `-parameters` setup, `@JaTool` object params (`Record` vs POJO), return types, `ToolUpdateSink.onUpdate`, `Tools.define`, `ToolOrigin`, `ToolGuardrail`, `AgentMiddleware`, `ContextContributor`, `OutputContracts`, `ModelRef`, `Tree Session`, multimodal, sub-runs, profiles/budgets | [`references/core-recipes.md`](references/core-recipes.md) |
| Unified `SuspensionBatch` (HITL approval / `ask_user` `InputSubmission` / `CHILD_WAIT`), `ApprovalPolicy`, bounded resume loop, `OUTCOME_UNKNOWN`, `CancelResult`, `RenewResult`, `C0409`, `drain()` | [`references/hitl-and-durability.md`](references/hitl-and-durability.md) |
| Spring Boot 3.5 / Solon 4.1 YAML config, Jackson 2 / Enforcer rules, split `POST /runs` + `GET /runs/{runId}/events` controllers, `Last-Event-ID`, `deliveryMode: REPLAY \| LIVE`, `stream.gap` | [`references/starters-and-sse.md`](references/starters-and-sse.md) |
| `SKILL.md` authoring spec & YAML limits, `SkillsExtension.scoped`, `JdbcSkillSource`/`Writer`, `JdbcAgentStore` DDL/upgrade notes, `McpExtension`, `LocalWorkspaceProvider`, `DockerWorkspaceProvider`, `JaObservability` (37 metrics), `ja-agent-testkit` | [`references/extensions-and-testing.md`](references/extensions-and-testing.md) |
| Complete `JaErrorCode` (`A0100`..`C0409`) HTTP status, retryability, and recovery table | [`references/error-codes.md`](references/error-codes.md) |
