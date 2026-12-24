<!-- @author kongweiguang -->

# Ja

<p align="left">
  <strong>English</strong> | <a href="README_zh.md">简体中文</a> · <a href="https://github.com/open-ja">OpenJa</a> · <a href="https://open-ja.github.io/ja-docs/en/">📖 Docs</a> · <a href="https://open-ja.github.io/ja-docs/en/guide/cookbook/">Cookbook</a> · <a href="https://open-ja.github.io/ja-docs/en/reference/error-codes/">Error Codes</a>
</p>

[![OpenJa](https://img.shields.io/badge/Community-OpenJa-06D6E8.svg)](https://github.com/open-ja)
[![CI](https://github.com/open-ja/ja/actions/workflows/ci.yml/badge.svg)](https://github.com/open-ja/ja/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.kongweiguang/ja-agent-core.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.kongweiguang/ja-agent-core)
[![Docs](https://img.shields.io/badge/Docs-Starlight-111827.svg)](https://open-ja.github.io/ja-docs/en/)
[![Agent Skill](https://img.shields.io/badge/Skill-npx%20skills%20add-10b981.svg)](#ai-coding-skill-skillsja-agent--skillmd)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-21%2B-blue.svg)](#requirements)
[![Modules](https://img.shields.io/badge/Modules-12-blue.svg)](#modules)
[![Release](https://img.shields.io/github/v/release/open-ja/ja)](https://github.com/open-ja/ja/releases/latest)

**A minimal, pure Java 21 backend AI Agent framework inspired by Pi's dual-loop runtime.**

**Ja** brings Pi's clean architecture — a dual-loop agent runtime, append-only tree sessions,
steering/follow-up queues, and lazy `SKILL.md` loading — to server-side Java 21 services without
Rust, Node.js, or vendor SDK lock-in. Model providers, unified agent storage, tool guardrails,
human-in-the-loop suspensions, structured outputs, sub-runs, MCP servers, Skills catalogs,
Workspaces/Docker sandboxes, and observability compose through explicit, replaceable ports.

Core libraries (`ja-ai`, `ja-agent-core`) have **zero Spring, Solon, or Micrometer dependencies**. Optional
companion modules add PostgreSQL/MySQL/H2 JDBC persistence, Streamable HTTP MCP, lazy `SKILL.md`
and JDBC Skills catalogs, pure-JDK local Workspaces, CLI-backed Docker sandboxes, Micrometer
observability, a Spring Boot 3.5 starter, and a Solon 4.1 starter with reconnectable SSE.

[Why Ja?](#why-ja) · [Architecture](#architecture) · [Modules](#modules) · [Installation](#installation) · [Quick Start](#quick-start) · [Recipes](#recipes) · [AI Coding Skill](#ai-coding-skill-skillsja-agent--skillmd) · [Runtime Invariants](#runtime--concurrency-invariants) · [Building & Testing](#building--testing) · [CI & Release](#continuous-integration--release)

---

## Why Ja?

| Option | Best for |
| --- | --- |
| Raw vendor LLM SDKs | Single-turn HTTP completions without durable sessions, tool batching, approvals, or recovery |
| Python / Node agent runtimes | Multi-runtime stacks comfortable running an extra process and IPC boundary beside Java |
| Heavy all-in-one AI platforms | Opinionated stacks coupling web servers, vector DBs, and provider SDKs into one bundle |
| **`Ja`** | **Pure Java 21 backend services needing a lean, auditable, multi-tenant Agent runtime with durable sessions, HITL suspensions, typed structured output, sub-runs, and zero vendor SDK lock-in** |

## Architecture

```mermaid
flowchart TB
    subgraph App["Application Layer"]
        Direct["Direct Java API (Ja.agent() / AgentRuntime)"]
        Starter["starters/ja-agent-spring-boot-starter (@JaTool · AgentSseBridge · Auto-Config)"]
        SolonStarter["starters/ja-agent-solon-starter (SPI Plugin · @JaTool · Solon SseEmitter Bridge)"]
    end

    subgraph Core["ja-agent-core (Agent Runtime)"]
        Loop["Pi Dual Loop (Tool Batch + SteeringQueue / FollowUpQueue)"]
        Session["Tree Session + CAS (SessionKey tenant/user/session · branch · compact)"]
        HITL["Unified Suspension Port (Preflight · Freeze · Suspend · Resume)"]
        Output["Structured Output (AUTO / NATIVE_JSON_SCHEMA / TOOL_FALLBACK + Self-Correction)"]
        SubRun["Sub-run Delegation (Frozen Context Seed · Concurrency & Depth Limits)"]
        Guard["Middleware Chain · ToolGuardrail · Head+Tail Output Protection"]
    end

    subgraph AI["ja-ai (Provider-Neutral Model & Streaming Layer)"]
        Protocols["OpenAI Completions · OpenAI Responses · Anthropic Messages · Gemini · Mock"]
        Stream["Bounded Backpressure EventStream · Multimodal AttachmentPolicy"]
        Infra["HttpTransport (OkHttp 4.12) · Domain JsonValue (Jackson 2.19)"]
    end

    subgraph Ext["extensions/ (Optional Companion Modules)"]
        JDBC["ja-agent-store-jdbc (PostgreSQL 16 · MySQL 8.4 · H2)"]
        MCP["ja-agent-mcp (Streamable HTTP MCP Client)"]
        Skills["ja-agent-skills (Lazy SKILL.md Catalog + Scoped Isolation)"]
        SkillsJdbc["ja-agent-skills-jdbc (Single-table ja_skill Source & Writer)"]
        Workspace["ja-agent-workspace (Pure-JDK SANDBOXED / ROOTED Workspace)"]
        Docker["ja-agent-sandbox-docker (CLI-backed Docker Sandbox)"]
        Obs["ja-agent-observability (Micrometer Metrics & Observation)"]
    end

    Direct --> Core
    Starter --> Core
    SolonStarter --> Core
    Core --> AI
    Core <--> JDBC
    Core <--> MCP
    Core <--> Skills
    Skills <--> SkillsJdbc
    Core <--> Workspace
    Workspace <--> Docker
    Core <--> Obs
```

### Highlights

- **Pure Java 21, zero vendor SDKs** — built on JDK 21 virtual threads, records, sealed types,
  OkHttp `4.12.0`, Jackson `2.19.4`, and NetworkNT JSON Schema `1.5.9`. Maven Enforcer explicitly
  bans vendor AI SDKs and Jackson 3.
- **First-class streaming protocols** — native SSE adapters for the four wire protocols
  **OpenAI Chat Completions** (`openai-completions`), **OpenAI Responses** (`openai-responses`),
  **Anthropic Messages** (`anthropic-messages`), and **Google Gemini** (`google-gemini`), plus a
  local `mock` protocol, with strict streaming tool-call identity validation. Vendors and gateways
  (DeepSeek, Qwen, Ollama, vLLM, OneAPI/LiteLLM) are not separate protocol types; pass a `baseUrl`
  to the matching protocol factory.
- **Unified durable tool batches & HITL suspensions** — every tool batch commits durable `ToolIntent`
  rows before execution via `RunCommit.PrepareToolBatch`. Mandatory approval requirements cannot be
  bypassed by `AskInput`, suspended runs release execution leases with zero side effects, and
  decisions resume the exact same `AgentRun<T>`.
- **Typed structured outputs** — `OutputContract<T>` validates against Draft 2020-12 JSON Schema
  and decodes to Java records/POJOs via `AUTO`, `NATIVE_JSON_SCHEMA`, or `TOOL_FALLBACK` with bounded
  self-correction.
- **Native multimodal & bounded attachments** — images, PDFs, and text documents validated by MIME,
  magic bytes, and file/turn byte budgets with tenant-scoped binary storage.
- **Multi-tenant Tree Sessions + CAS** — every table, entry, run, suspension, operation key, and
  attachment is partitioned by `SessionKey(tenantId, userId, sessionId)` across Memory, JSONL, and
  JDBC (PostgreSQL 16, MySQL 8.4 `utf8mb4_0900_bin`, and H2).
- **Sub-run collaboration** — spawn isolated child sessions from a frozen context seed with durable
  depth and concurrency admission limits.

## Modules

| Module | Maven coordinate | Purpose |
| --- | --- | --- |
| `ja-ai` | `io.github.kongweiguang:ja-ai:0.3.4` | Provider-neutral model, message, multimodal attachment, domain JSON, and bounded backpressure `EventStream` APIs; OpenAI Completions, OpenAI Responses, Anthropic Messages, Gemini, and Mock adapters over OkHttp `4.12.0` and Jackson `2.19.4`. |
| `ja-agent-core` | `io.github.kongweiguang:ja-agent-core:0.3.4` | Agent runtime: Pi dual-loop execution, `SteeringQueue` / `FollowUpQueue`, Tree Session + CAS, unified suspension/HITL workflow, typed `OutputContract<T>`, sub-run delegation, middleware/guardrails, compaction, and Memory/JSONL stores. Zero Spring/Micrometer deps. |
| `extensions/ja-agent-store-jdbc` | `io.github.kongweiguang:ja-agent-store-jdbc:0.3.4` | Multi-tenant JDBC `AgentStore` adapter (`ja_schema_version` + 10 store tables) with transactions, CAS optimistic locking, run leases, durable cancellation intents, composite cursors, `ddlScript(JdbcDialect)`, binary attachments, and schema verification for PostgreSQL 16, MySQL 8.4, and H2. |
| `extensions/ja-agent-mcp` | `io.github.kongweiguang:ja-agent-mcp:0.3.4` | Streamable HTTP and stdio Model Context Protocol (MCP) client and remote-tool `AgentExtension` with lazy discovery, `DispatchState` / `OUTCOME_UNKNOWN` mapping, SSRF `McpEndpointPolicy`, ref-counted session LRU+TTL, `tools/list_changed` refresh notifications, and redacted config output. |
| `extensions/ja-agent-skills` | `io.github.kongweiguang:ja-agent-skills:0.3.4` | Pluggable `SKILL.md` sources (filesystem, classpath, in-memory) with `SkillScope`, `SkillsExtension.scoped(...)`, `onSnapshotChanged` refresh hooks, lazy directory prompt injection, and on-demand `read_skill` loading. |
| `extensions/ja-agent-skills-jdbc` | `io.github.kongweiguang:ja-agent-skills-jdbc:0.3.4` | Single-table `ja_skill` JDBC `SkillSource` (`JdbcSkillSource`), versioned schema installer/verifier (`JdbcSkillSchema` with `ja_schema_version` and `ddlScript(Dialect)`), and separate admin `JdbcSkillWriter` over JDK `DataSource` (H2, PostgreSQL 16, MySQL 8.4 `utf8mb4_0900_bin`). |
| `extensions/ja-agent-workspace` | `io.github.kongweiguang:ja-agent-workspace:0.3.4` | Pure-JDK `Workspace` SPI, `LocalWorkspaceProvider` (`SANDBOXED`/`ROOTED`, SHA-256 `SessionKey` isolation, bounded `maxScannedEntries`, commands disabled by default), and approval-aware `WorkspaceExtension(provider)`. |
| `extensions/ja-agent-sandbox-docker` | `io.github.kongweiguang:ja-agent-sandbox-docker:0.3.4` | Zero-heavy-dependency CLI-backed Docker sandbox (`DockerWorkspaceProvider`, `DockerSecurityPolicy` with `--cap-drop=ALL`/`no-new-privileges`/`--pids-limit=256`, `network=none` default, `ja.namespace`/`ja.owner` labels, ref-counted reuse, `OUTCOME_UNKNOWN` mapping). |
| `extensions/ja-agent-observability` | `io.github.kongweiguang:ja-agent-observability:0.3.4` | Optional **37** low-cardinality Micrometer metrics (30 event + 7 operational: lease, recovery, admission wait, SSE, MCP, sandbox), **7** `Observation` spans, and `OtelExecutionTraceBridge`. |
| `starters/ja-agent-spring-boot-starter` | `io.github.kongweiguang:ja-agent-spring-boot-starter:0.3.4` | Spring Boot `3.5.14` auto-configuration for `AgentRuntime`, Memory/JSONL/JDBC `AgentStore`, `ModelRouteResolver`, `@JaTool` bean scanning, optional `OtelExecutionTraceBridge`, Spring Actuator `JaAgentHealthIndicator`, and reconnectable `AgentSseBridge`. |
| `starters/ja-agent-solon-starter` | `io.github.kongweiguang:ja-agent-solon-starter:0.3.4` | Solon `4.1.1` SPI plugin auto-configuration, explicit `ja.agent.*` `Props` binding (Memory/JSONL/JDBC, `temperature`, `http.*`, `sse.max-timeout`, tri-state `autoRecovery`), `ModelRouteResolver`, `@JaTool` bean scanning, optional `OtelExecutionTraceBridge`, and reconnectable `solon-web-sse` `AgentSseBridge`. |
| `ja-agent-testkit` | `io.github.kongweiguang:ja-agent-testkit:0.3.4` | Test-scope deterministic DSL (`ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario`, `ManualClock`, `FaultInjectingStore`, `StoreContract`). |

> The parent POM (`io.github.kongweiguang:ja-parent:0.3.4`), standalone `ja-bom`, and these **12** library modules (**14** reactor projects total) form the complete reactor. Add only the modules your service needs.

## Installation

### Maven

Import `ja-bom` to align all Ja module versions without affecting third-party dependency management (Spring, Jackson, etc.):

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.github.kongweiguang</groupId>
      <artifactId>ja-bom</artifactId>
      <version>0.3.4</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
```

```xml
<!-- Standalone core runtime (no Spring required) -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-core</artifactId>
  <version>0.3.4</version>
</dependency>

<!-- Or Spring Boot 3.5 starter (pulls ja-ai + ja-agent-core + auto-configuration) -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-spring-boot-starter</artifactId>
  <version>0.3.4</version>
</dependency>

<!-- Or Solon 4.1 starter (pulls ja-ai + ja-agent-core + SPI plugin auto-configuration) -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-solon-starter</artifactId>
  <version>0.3.4</version>
</dependency>

<!-- Optional companion modules -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-store-jdbc</artifactId>
  <version>0.3.4</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-mcp</artifactId>
  <version>0.3.4</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-skills</artifactId>
  <version>0.3.4</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-skills-jdbc</artifactId>
  <version>0.3.4</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-workspace</artifactId>
  <version>0.3.4</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-sandbox-docker</artifactId>
  <version>0.3.4</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-observability</artifactId>
  <version>0.3.4</version>
</dependency>
```

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation(platform("io.github.kongweiguang:ja-bom:0.3.4"))
    implementation("io.github.kongweiguang:ja-agent-core")
    // Optional modules:
    // implementation("io.github.kongweiguang:ja-agent-spring-boot-starter")
    // implementation("io.github.kongweiguang:ja-agent-solon-starter")
    // implementation("io.github.kongweiguang:ja-agent-store-jdbc")
    // implementation("io.github.kongweiguang:ja-agent-mcp")
    // implementation("io.github.kongweiguang:ja-agent-skills")
    // implementation("io.github.kongweiguang:ja-agent-skills-jdbc")
    // implementation("io.github.kongweiguang:ja-agent-workspace")
    // implementation("io.github.kongweiguang:ja-agent-sandbox-docker")
    // implementation("io.github.kongweiguang:ja-agent-observability")
}
```

### Gradle (Groovy DSL)

```groovy
dependencies {
    implementation platform('io.github.kongweiguang:ja-bom:0.3.4')
    implementation 'io.github.kongweiguang:ja-agent-core'
    // Optional modules:
    // implementation 'io.github.kongweiguang:ja-agent-spring-boot-starter'
    // implementation 'io.github.kongweiguang:ja-agent-solon-starter'
    // implementation 'io.github.kongweiguang:ja-agent-store-jdbc'
    // implementation 'io.github.kongweiguang:ja-agent-mcp'
    // implementation 'io.github.kongweiguang:ja-agent-skills'
    // implementation 'io.github.kongweiguang:ja-agent-skills-jdbc'
    // implementation 'io.github.kongweiguang:ja-agent-workspace'
    // implementation 'io.github.kongweiguang:ja-agent-sandbox-docker'
    // implementation 'io.github.kongweiguang:ja-agent-observability'
}
```

## Requirements

- **JDK 21+** — compiled with `--release 21`; **no `--enable-preview`** flags are required.
- **Managed stack** — OkHttp `4.12.0`, Jackson `2.19.4`, NetworkNT JSON Schema `1.5.9`, SLF4J
  `2.0.17`, Spring Boot `3.5.14` (Spring Boot starter only), Solon `4.1.1` (Solon starter only,
  with optional `solon-web-sse`), and Micrometer (observability module only).
- **SLF4J binding** — for logging, core libraries depend only on `slf4j-api`; supply your preferred logging
  binding (for example `logback-classic`) in the application (`ja-agent-core` also depends on
  `jackson-datatype-jdk8` for `Optional<T>` support).

## Quick Start

### 1. Five-line standalone quickstart

Uses the built-in credential-free mock provider out of the box:

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.model.ModelRef;

try (AgentRuntime runtime = Ja.agent().model(ModelRef.mock("quickstart")).build()) {
    AgentRun<String> run = runtime.openSession().prompt("Hello from Ja");
    AgentResult<String> result = run.result().toCompletableFuture().join();
    if (result.isSuccess() && result.finalMessage() != null) {
        System.out.println(result.finalMessage().text());
    }
}
```

For a real model route, swap `ModelRef.mock("quickstart")` with `ModelRef.openAi("gpt-4.1-mini")`
(using `OPENAI_API_KEY`), `ModelRef.openAiResponses(...)`, `ModelRef.anthropic("claude-sonnet-4-5")`
(using `ANTHROPIC_API_KEY`), or `ModelRef.gemini(...)`. All four protocol factories expose symmetric
overloads `(model)`, `(model, String|URI baseUrl)`, and `(model, String|URI baseUrl, String credentialId)`.
Vendors and gateways reuse the matching protocol by passing their base URL, for example
`ModelRef.openAi("deepseek-chat", baseUrl, "DEEPSEEK_API_KEY").withProvider("deepseek")`.
`.withProvider(String)` changes only the provider label, while `.withEndpoint(URI)` explicitly
rejects embedded userinfo and clears `credentialId` / recomputes compatibility and capabilities
when the normalized origin changes.
`ModelRouteSupport.resolveEndpoint(api, model, baseOrEndpoint)` expands bare origins and versioned
bases deterministically (`/v1/chat/completions` or `/chat/completions`, `/v1/responses` or `/responses`,
`/v1/messages` or `/messages`, and Gemini's `/v1beta/models/{model}:streamGenerateContent?alt=sse`),
keeps complete endpoints idempotent, and fails fast on conflicting suffixes. Official origins get
official credential IDs, `standard()` compatibility, and official capabilities; custom origins get
`null` credential IDs, `conservative()` compatibility, and `conservative()` capabilities across all
four protocols. `Ja.quickChat(model, prompt)` is available for one-shot calls.

#### Model Routing Migration (0.3.3)

| Previous / Deprecated | Ja 0.3.3 Replacement |
| --- | --- |
| Treating vendors/gateways as separate protocol types | Use only the **4 built-in wire protocols** (`openai-completions`, `openai-responses`, `anthropic-messages`, `google-gemini`) plus `mock`; pass `baseUrl` to the matching protocol factory |
| `ModelRef.openAiCompatible(...)` overloads (removed) | `ModelRef.openAi(model, baseUrl[, credentialId])`, optionally chained with `.withProvider(...)`, `.withCapabilities(...)`, and `.withCompatibility(...)` |
| `ja.agent.model.endpoint`, `ja.agent.compaction.summary.model-endpoint`, `ja.agent.compaction.summary.modelEndpoint` (removed; fail fast on startup) | `ja.agent.model.base-url` and `ja.agent.compaction.summary.model-base-url` |
| Embedded userinfo in `ModelRef.withEndpoint(URI)` | Rejected with `INVALID_ARGUMENT`; pass a `credentialId` resolved via `CredentialResolver` |
| Leaving `credentialId` `null` for keyless local Ollama/vLLM endpoints | Explicitly call `.withoutCredential()` in Java (`ModelRef.ANONYMOUS_CREDENTIAL_ID = "ja:anonymous"`), or set `ja.agent.model.anonymous: true` (`ja.agent.compaction.summary.model-anonymous: true`) in Spring Boot / Solon YAML |

### 2. Spring Boot Starter (`@JaTool` + Separate Create & Reconnectable SSE)

Add `ja-agent-spring-boot-starter` and Spring Web MVC. The starter creates a shared `AgentRuntime`
(defaulting to Memory, with JSONL and optional JDBC `AgentStore`), resolves default credentials via
`ModelRouteResolver` (leaving `credential-id` `null` by default), scans Spring beans for `@JaTool`
methods, collects host-declared `AgentStore` / `AgentExtension` / `AgentMiddleware` / `ToolGuardrail`
beans, wires `OtelExecutionTraceBridge` and Actuator `JaAgentHealthIndicator` when present, and
provides `AgentSseBridge`:

```java
import io.github.kongweiguang.ja.agent.tool.JaTool;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class TimeTools {
    @JaTool(name = "current_time", description = "Get the current UTC time", readOnly = true)
    public String currentTime() {
        return Instant.now().toString();
    }
}
```

Keep **run creation** (`POST /runs`, idempotent by `operationKey`) strictly separate from **SSE
subscription & reconnect** (`GET /runs/{runId}/events`, dual-cursor `Last-Event-ID`):

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.spring.web.AgentSseBridge;
import java.time.Duration;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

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

    // 1. Create / start run idempotently (returns runId immediately; never binds run life to HTTP).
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
    // Frames include deliveryMode: REPLAY | LIVE.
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

Disconnecting or timing out an SSE connection releases only that subscription and **never aborts the
background run**. If run creation throws `RUN_ADMISSION_OUTCOME_UNKNOWN` (`C0409`), do **not** retry
with a new `operationKey`; reconcile by looking up the original `operationKey`.

To enable JDBC persistence via configuration, add `ja-agent-store-jdbc` and a `DataSource`, then set:

```yaml
ja:
  agent:
    model:
      api: openai-completions
      name: gpt-4.1-mini # defaults to null: gpt-4.1-mini is zero-config only for official OpenAI without base-url, required otherwise
      # provider defaults to null and is inferred from api
      # base-url: https://api.deepseek.com/v1 # custom origin -> conservative()/conservative() and null credential-id
      temperature: 0.2
      # credential-id defaults to null and resolves via ModelRouteResolver for official origins only
    store:
      type: jdbc
      auto-install-schema: false # verify schema at startup; install DDL explicitly in prod
    # auto-recovery is tri-state: omitted/null defaults to true for JDBC, false otherwise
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
      cost-policy: track-if-available # promoted to REQUIRE_PRICING automatically when max-cost-amount and max-cost-currency are set
```

You can also declare `AgentStore` or `SkillsExtension` as explicit Spring beans to customize setup:

```java
@Bean
public AgentStore agentStore(DataSource dataSource) {
    JdbcAgentSchema.install(dataSource);
    return new JdbcAgentStore(dataSource);
}

@Bean
public SkillsExtension skillsExtension() {
    return new SkillsExtension(new FileSystemSkillSource("fs", Path.of("skills")));
}
```

### 3. Solon Starter (`@JaTool` + Separate Create & Reconnectable SSE)

Add `ja-agent-solon-starter` (and optional `org.noear:solon-web-sse` for SSE endpoints). Solon
discovers `JaAgentSolonPlugin` automatically via `META-INF/solon/`, binds `ja.agent.*` from `Props`
(including `store.type=jdbc`, `model.temperature`, `http.*`, `sse.max-timeout`, and tri-state
`auto-recovery`), scans `@Component` beans for `@JaTool` methods, collects host-declared `AgentStore` /
`AgentExtension` beans, wires `OtelExecutionTraceBridge` when present, and registers `AgentSseBridge`:

```java
import io.github.kongweiguang.ja.agent.tool.JaTool;
import java.time.Instant;
import org.noear.solon.annotation.Component;

@Component
public class TimeTools {
    @JaTool(name = "current_time", description = "Get the current UTC time", readOnly = true)
    public String currentTime() {
        return Instant.now().toString();
    }
}
```

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.solon.web.AgentSseBridge;
import java.time.Duration;
import org.noear.solon.annotation.Body;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Get;
import org.noear.solon.annotation.Header;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.annotation.Param;
import org.noear.solon.annotation.Path;
import org.noear.solon.annotation.Post;
import org.noear.solon.web.sse.SseEmitter;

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

## Recipes

<details>
<summary><strong>Multi-tenant JDBC persistence (PostgreSQL / MySQL / H2)</strong></summary>

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentSchema;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import javax.sql.DataSource;

JdbcAgentSchema.install(dataSource); // idempotent DDL + schema & collation verification
JdbcAgentStore store = new JdbcAgentStore(dataSource);

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.openAi("gpt-4.1-mini"))
        .store(store)
        .build()) {
    SessionKey key = new SessionKey("tenant-acme", "user-42", "session-001");
    var session = runtime.openSession(key);
    AgentRun<String> run = session.prompt("Summarize our latest release.");
    AgentResult<String> result = run.result().toCompletableFuture().join();
    if (result.isSuccess() && result.finalMessage() != null) {
        System.out.println(result.finalMessage().text());
    }
}
```

> **Schema upgrade & startup note:** When upgrading a pre-1.0 `ja_run` table where
> `first_entry_id` was `NOT NULL`, run `ALTER TABLE ja_run ALTER COLUMN first_entry_id DROP NOT NULL`
> (PostgreSQL/H2) or `ALTER TABLE ja_run MODIFY COLUMN first_entry_id VARCHAR(128) NULL` (MySQL)
> before running `JdbcAgentSchema.verify(dataSource)` (entryless accounting-only runs leave
> `first_entry_id` null). Note also that on startup `AgentRuntime` calls
> `reconcileOpenChildWaits()`, which scans `store.listAllSessions(128, offset)` and inspects
> `SUSPENDED` runs even when `autoRecovery` is `false`.

</details>

<details>
<summary><strong>HITL approval suspend &amp; resume (bounded &amp; terminal-aware)</strong></summary>

A suspended `AgentRun` keeps its `result()` future open until human decisions arrive. Poll
`session.openSuspension(run.runId())` inside a bounded, terminal-aware loop checking
`resultFuture.isDone()` and `run.state().isTerminal()` (or trigger the same check from
`AgentEvent.SuspensionOpened` / an HTTP approval endpoint), and match
`item.request() instanceof ApprovalRequest` before submitting `ApprovalAnswer`:

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.openAi("gpt-4.1-mini"))
        .toolsFromObject(myRefundTools)
        .approvalPolicy(ApprovalPolicy.defaults())
        .build()) {
    var session = runtime.openSession();
    AgentRun<String> run = session.prompt("Refund order ORD-1024 for 128.00 due to damaged package.");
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
}
```

</details>

<details>
<summary><strong>Typed structured output (<code>OutputContracts.forRecord</code>)</strong></summary>

```java
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputContracts;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.model.UserMessage;

record IncidentReport(String severity, String summary) {}

OutputContract<IncidentReport> contract =
        OutputContracts.forRecord("incident_report_v1", IncidentReport.class);

AgentRun<IncidentReport> run = session.promptStructured(
        UserMessage.text("Analyze the timeout incident."), contract);
AgentResult<IncidentReport> result = run.result().toCompletableFuture().join();
IncidentReport report = result.value();
```

The run-local `session.promptStructured(msg, contract)` overload supports execution and approval
suspension/resume within the same live `AgentRuntime`. Cross-process recovery or recovery after a
runtime restart requires registering the contract with `AgentRuntime.Builder.outputContract(contract)`
when building the runtime, so recovered runs can resolve it.

</details>

<details>
<summary><strong>Graceful drain, durable cancellation &amp; <code>CostPolicy</code></strong></summary>

```java
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.run.DrainResult;
import io.github.kongweiguang.ja.agent.run.ProfileRunRequest;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import java.time.Duration;

// Core transport defaults: 10s connect / 120s read / 30s write / no call cap / 128 req / 64 host / 16 idle / 5m keep-alive
OkHttpTransportOptions httpOptions = OkHttpTransportOptions.defaults();

// Bounded queues and explicit cost policy (REQUIRE_PRICING is promoted automatically when maxCost is set)
PendingQueuePolicy queuePolicy = PendingQueuePolicy.defaults(); // 64 items, 2 MiB
RunBudget budget = RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build();

// Profile-default typed execution
var profileRun = session.startWithProfileDefaults(ProfileRunRequest.of("default", userMessage));

// Durable cancellation returns CancelResult(runKey, state, newlyRequested, terminal):
// state() stays RUNNING while cancel intent is persisted; StoredRun.effectiveState() projects CANCEL_REQUESTED;
// newlyRequested() reports fresh intent; terminal() reports whether the run reached a terminal state.
CancelResult cancel = store.requestCancel(new CancelRequest(runKey, "cancel-op-1", "operator", "user requested"));

// Two-phase graceful drain transitions RuntimeState: RUNNING -> DRAINING -> CLOSING -> CLOSED
DrainResult drained = runtime.drain(Duration.ofSeconds(15));
```

Custom `ModelProvider` implementations should override the 3-arg
`stream(CompletionRequest, CancellationToken, ModelEventSink)` overload so internal model events
never drop behind a bounded 256-item subscriber buffer. The 2-arg overload defaults to
`ModelEventSink.noop()`.

</details>

<details>
<summary><strong>MCP, lazy <code>SKILL.md</code> / JDBC Skills, Workspace, Docker Sandbox &amp; Observability</strong></summary>

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.mcp.McpExtension;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.observability.JaObservabilityOptions;
import io.github.kongweiguang.ja.agent.observability.ObservabilityMiddleware;
import io.github.kongweiguang.ja.agent.skills.SkillsExtension;
import io.github.kongweiguang.ja.agent.skills.source.FileSystemSkillSource;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceExtension;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.local.LocalWorkspaceProvider;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.net.URI;
import java.nio.file.Path;

var workspaceProvider = LocalWorkspaceProvider.sandboxed(
        Path.of(".ja-workspaces"), WorkspacePolicy.defaults());
ObservabilityMiddleware observability = JaObservability.create(
        meterRegistry, ObservationRegistry.NOOP, JaObservabilityOptions.defaults());

try (McpExtension mcp = new McpExtension(
             new McpServerConfig("docs", URI.create("http://localhost:8090/mcp")));
     AgentRuntime runtime = Ja.agent()
             .model(ModelRef.openAi("gpt-4.1-mini"))
             .extension(mcp)
             .extension(new SkillsExtension(new FileSystemSkillSource("fs", Path.of("skills"))))
             .extension(new WorkspaceExtension(workspaceProvider))
             .middleware(observability)
             .operationalMetrics(observability.metrics())
             .build()) {
    // Ready with MCP tools, lazy SKILL.md catalog + read_skill, sandboxed Workspace, and metrics/gauges.
}
```

</details>

## AI Coding Skill (`skills/ja-agent/` & `SKILL.md`)

Install the official progressive-disclosure Ja `0.3.4` coding skill (verified coordinates, anti-hallucination checklist, and on-demand recipes) into Claude Code, Cursor, Codex, Antigravity, Windsurf, or Cline:

```bash
# Recommended: modular progressive-disclosure skill (skills/ja-agent/)
npx skills add open-ja/ja
```

For single-file usage, copy [`SKILL.md`](SKILL.md) into `.agents/skills/ja-agent/SKILL.md` (or `.claude/skills/ja-agent/SKILL.md`).

## Runtime & Concurrency Invariants

1. **Single-session serial, cross-session parallel** — no `ThreadLocal` core state; `RunContext`,
   `ToolCallContext`, and `CancellationToken` flow explicitly across JDK 21 virtual threads.
2. **Pi dual loop & separated queues** — inner loop handles tool batches and `SteeringQueue`; outer
   loop drains `FollowUpQueue` on natural completion (`ALL` or `ONE_AT_A_TIME`).
3. **Durable tool batches & original order** — preflight (schema validation, `ToolGuardrail`,
   `beforeToolCall`, mandatory approval enforcement, and `TurnSnapshot.executableTools` ceiling)
   commits `RunCommit.PrepareToolBatch` before execution; concurrency-safe batches run in parallel
   on virtual threads while results always commit in original assistant tool-call order.
4. **Never execute truncated calls** — `StopReason.LENGTH` never executes tool calls; structured
   error results are fed back to the model.
5. **Abort protocol closure** — cancellation closes every unexecuted tool call with an aborted
   `ToolResultMessage`, persists open suspension cancellations, and marks ambiguous in-flight
   side-effecting calls as `OUTCOME_UNKNOWN`.
6. **Large output protection** — individual tool results default to a 64 KiB / 2,000-line ceiling
   with UTF-8-safe head + tail truncation (respecting `prunable = false`).
7. **Tree Session + CAS** — entries are append-only; `branch(entryId)` moves only the tip pointer
   without copying history; stale writes and expired fences fail cleanly with
   `SessionConflictException` (`A0409`).
8. **Bounded backpressure, disconnect keepalive & redaction** — every subscriber gets an isolated
   bounded queue (slow subscribers disconnect via `SlowSubscriberException` without blocking
   producers); SSE disconnects never cancel runs; serialized events recursively redact secrets.

## Building & Testing

JDK 21 and the bundled Maven Wrapper are all that is required for full offline verification:

```bash
./mvnw --batch-mode clean verify
```

```powershell
.\mvnw.cmd --batch-mode clean verify
```

`verify` compiles all **14** reactor projects (`--release 21`, `-parameters`), executes all unit
tests, runs **Checkstyle** and **SpotBugs** quality gates, enforces dependency boundaries via
**Maven Enforcer**, and attaches binary, `-sources.jar`, and `-javadoc.jar` artifacts.

### External PostgreSQL / MySQL Integration Tests (DB03 / DB04)

Ordinary `verify` skips `ExternalJdbcDatabaseIT` and `ExternalJdbcSkillIT` when no external JDBC
URL is configured.

> **Warning:** These integration tests drop and recreate `ja_schema_version` plus all 10 store
> tables (and `ja_skill`) before every test method. Always target a **disposable** test database and
> pass `-Dja.jdbc.it.allowReset=true` explicitly.

```bash
./mvnw --batch-mode -pl extensions/ja-agent-store-jdbc,extensions/ja-agent-skills-jdbc -am verify \
  -DskipUTs=true \
  -Dcheckstyle.skip=true \
  -Dspotbugs.skip=true \
  -Dmaven.javadoc.skip=true \
  -Dja.jdbc.it.allowReset=true \
  -Dja.jdbc.it.url=jdbc:postgresql://127.0.0.1:5432/ja_test \
  -Dja.jdbc.it.username=ja \
  -Dja.jdbc.it.password=ja_password \
  -Dja.jdbc.it.dialect=POSTGRESQL
```

For MySQL 8.4, set `-Dja.jdbc.it.dialect=MYSQL` and
`-Dja.jdbc.it.url='jdbc:mysql://127.0.0.1:3306/ja_test?useSSL=false&allowPublicKeyRetrieval=true'`.

## Continuous Integration & Release

- **CI** ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) runs full `verify` (unit tests,
  Checkstyle, SpotBugs, sources, Javadoc) on **Ubuntu, Windows, and macOS** with Temurin JDK 21,
  plus dedicated service-container integration jobs against **PostgreSQL 16 (DB03)** and
  **MySQL 8.4 (DB04)** covering `ExternalJdbcDatabaseIT` (`>= 8`), `ExternalJdbcSkillIT` (`>= 3`),
  and MySQL-only `ExternalMysqlSkillCollationIT` (`>= 1`) with `skipped == 0`.
- **Release** ([`.github/workflows/publish.yml`](.github/workflows/publish.yml)) triggers on `v*`
  tags (or manual `workflow_dispatch` dry-run), gates on PostgreSQL 16 and MySQL 8.4 integration
  tests, verifies tag/POM alignment, stages and signs all modules once via `clean verify` +
  `maven-deploy-plugin:3.1.2:deploy` (`-Possrh`), runs real `gpg --batch --no-tty --verify` and
  deterministic SHA-256 manifest checks across all **50** `.jar`/`.pom` artifacts and **50** `.asc`
  signatures (100 files total), builds `central-bundle.zip` strictly from that staged directory and
  verifies every `.jar`/`.pom`/`.asc` entry in the zip matches the manifest before uploading the
  verified bundle to the Sonatype Central Portal API (polling until `PUBLISHED`, skipped on
  `dry_run`), and creates a GitHub Release.

## Documentation & Reference Application

- **Official documentation**: [https://open-ja.github.io/ja-docs/en/](https://open-ja.github.io/ja-docs/en/) (source: [`open-ja/ja-docs`](https://github.com/open-ja/ja-docs)) — includes [Cookbook](https://open-ja.github.io/ja-docs/en/guide/cookbook/) and [Error Codes](https://open-ja.github.io/ja-docs/en/reference/error-codes/).
- **Reference application**: [`open-ja/ja-agent-demo`](https://github.com/open-ja/ja-agent-demo) is maintained as an **independent reference application** (Spring Boot 3.5 + React 19 + SSE) consuming the published Ja libraries — keeping this repository strictly library-only.
- **OpenJa ecosystem**: Core runtime of **[OpenJa（「驾」· Master Enterprise Java Agents)](https://github.com/open-ja)** — the enterprise Java 21 AI Agent full-stack suite, alongside [`livekit-agents-java`](https://github.com/open-ja/livekit-agents-java) (realtime voice runtime), [`livekit-java`](https://github.com/open-ja/livekit-java) (Rust-FFI LiveKit SDK), and [`llm-protocol-bridge`](https://github.com/open-ja/llm-protocol-bridge) (multi-protocol LLM gateway).
- **Legacy codebase**: The previous desktop/CLI implementation is preserved on the [`old`](https://github.com/open-ja/ja/tree/old) branch.

## License

Copyright 2026 kongweiguang / Ja Contributors. Licensed under the
[Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) and [CHANGELOG](CHANGELOG.md).
