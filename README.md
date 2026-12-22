<!-- @author kongweiguang -->

# Ja

<p align="left">
  <strong>English</strong> | <a href="README_zh.md">简体中文</a> · <a href="https://kongweiguang.github.io/ja-docs/">📖 Documentation</a>
</p>

[![CI](https://github.com/kongweiguang/Ja/actions/workflows/ci.yml/badge.svg)](https://github.com/kongweiguang/Ja/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.kongweiguang/ja-agent-core.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.kongweiguang/ja-agent-core)
[![Docs](https://img.shields.io/badge/Docs-ja--docs-6366f1.svg)](https://kongweiguang.github.io/ja-docs/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-21%2B-blue.svg)](#requirements)
[![Modules](https://img.shields.io/badge/Modules-12-blue.svg)](#modules)
[![Release](https://img.shields.io/github/v/release/kongweiguang/Ja)](https://github.com/kongweiguang/Ja/releases/latest)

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

[Why Ja?](#why-ja) · [Architecture](#architecture) · [Modules](#modules) · [Installation](#installation) · [Quick Start](#quick-start) · [Recipes](#recipes) · [AI Coding Skill](#ai-coding-skill-skillmd) · [Runtime Invariants](#runtime--concurrency-invariants) · [Building & Testing](#building--testing) · [CI & Release](#continuous-integration--release)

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
- **First-class streaming protocols** — native SSE adapters for **OpenAI Chat Completions**
  (and OpenAI-compatible endpoints such as DeepSeek / local gateways), **OpenAI Responses**,
  **Anthropic Messages**, and **Google Gemini**, with strict streaming tool-call identity validation.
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
| `ja-ai` | `io.github.kongweiguang:ja-ai:1.0.0` | Provider-neutral model, message, multimodal attachment, domain JSON, and bounded backpressure `EventStream` APIs; OpenAI Completions, OpenAI Responses, Anthropic Messages, Gemini, and Mock adapters over OkHttp `4.12.0` and Jackson `2.19.4`. |
| `ja-agent-core` | `io.github.kongweiguang:ja-agent-core:1.0.0` | Agent runtime: Pi dual-loop execution, `SteeringQueue` / `FollowUpQueue`, Tree Session + CAS, unified suspension/HITL workflow, typed `OutputContract<T>`, sub-run delegation, middleware/guardrails, compaction, and Memory/JSONL stores. Zero Spring/Micrometer deps. |
| `extensions/ja-agent-store-jdbc` | `io.github.kongweiguang:ja-agent-store-jdbc:1.0.0` | Multi-tenant JDBC `AgentStore` adapter (10 `ja_*` tables) with transactions, CAS optimistic locking, run leases, binary attachments, and schema verification for PostgreSQL 16, MySQL 8.4, and H2. |
| `extensions/ja-agent-mcp` | `io.github.kongweiguang:ja-agent-mcp:1.0.0` | Streamable HTTP Model Context Protocol (MCP) client and remote-tool `AgentExtension` with lazy discovery and per-server fault isolation. |
| `extensions/ja-agent-skills` | `io.github.kongweiguang:ja-agent-skills:1.0.0` | Pluggable `SKILL.md` sources (filesystem, classpath, in-memory) with `SkillScope`, `SkillsExtension.scoped(...)`, lazy directory prompt injection, and on-demand `read_skill` loading. |
| `extensions/ja-agent-skills-jdbc` | `io.github.kongweiguang:ja-agent-skills-jdbc:1.0.0` | Single-table `ja_skill` JDBC `SkillSource` (`JdbcSkillSource`), schema installer/verifier (`JdbcSkillSchema`), and separate admin `JdbcSkillWriter` over JDK `DataSource` (H2, PostgreSQL 16, MySQL 8.4 `utf8mb4_0900_bin`). |
| `extensions/ja-agent-workspace` | `io.github.kongweiguang:ja-agent-workspace:1.0.0` | Pure-JDK `Workspace` SPI, `LocalWorkspaceProvider` (`SANDBOXED`/`ROOTED`, SHA-256 `SessionKey` isolation, commands disabled by default), and approval-aware `WorkspaceExtension(provider)`. |
| `extensions/ja-agent-sandbox-docker` | `io.github.kongweiguang:ja-agent-sandbox-docker:1.0.0` | Zero-heavy-dependency CLI-backed Docker sandbox (`DockerWorkspaceProvider`, `network=none` default, resource limits, positional-arg POSIX file ops, `OUTCOME_UNKNOWN` mapping). |
| `extensions/ja-agent-observability` | `io.github.kongweiguang:ja-agent-observability:1.0.0` | Optional Micrometer Metrics and `Observation` middleware with low-cardinality tags and active/waiting run gauges. |
| `starters/ja-agent-spring-boot-starter` | `io.github.kongweiguang:ja-agent-spring-boot-starter:1.0.0` | Spring Boot `3.5.14` auto-configuration for `AgentRuntime`, Memory/JSONL `AgentStore`, `@JaTool` bean scanning, SPI bean collection (host-declared `AgentStore`, `AgentExtension`, `AgentMiddleware`, `ToolGuardrail`), and reconnectable `AgentSseBridge`. |
| `starters/ja-agent-solon-starter` | `io.github.kongweiguang:ja-agent-solon-starter:1.0.0` | Solon `4.1.1` SPI plugin auto-configuration, explicit `ja.agent.*` `Props` binding, `@JaTool` bean scanning, SPI bean collection (host-declared `AgentStore`, `AgentExtension`, etc.), and reconnectable `solon-web-sse` `AgentSseBridge`. |
| `ja-agent-testkit` | `io.github.kongweiguang:ja-agent-testkit:1.0.0` | Test-scope deterministic DSL (`ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario`, `ManualClock`, `FaultInjectingStore`, `StoreContract`). |

> The parent POM (`io.github.kongweiguang:ja-parent:1.0.0`), standalone `ja-bom`, and these **12** library modules (**14** reactor projects total) form the complete reactor. Add only the modules your service needs.

## Installation

### Maven

```xml
<!-- Standalone core runtime (no Spring required) -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-core</artifactId>
  <version>1.0.0</version>
</dependency>

<!-- Or Spring Boot 3.5 starter (pulls ja-ai + ja-agent-core + auto-configuration) -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-spring-boot-starter</artifactId>
  <version>1.0.0</version>
</dependency>

<!-- Or Solon 4.1 starter (pulls ja-ai + ja-agent-core + SPI plugin auto-configuration) -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-solon-starter</artifactId>
  <version>1.0.0</version>
</dependency>

<!-- Optional companion modules -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-store-jdbc</artifactId>
  <version>1.0.0</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-mcp</artifactId>
  <version>1.0.0</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-skills</artifactId>
  <version>1.0.0</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-skills-jdbc</artifactId>
  <version>1.0.0</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-workspace</artifactId>
  <version>1.0.0</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-sandbox-docker</artifactId>
  <version>1.0.0</version>
</dependency>
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-observability</artifactId>
  <version>1.0.0</version>
</dependency>
```

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("io.github.kongweiguang:ja-agent-core:1.0.0")
    // Optional modules:
    // implementation("io.github.kongweiguang:ja-agent-spring-boot-starter:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-solon-starter:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-store-jdbc:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-mcp:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-skills:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-skills-jdbc:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-workspace:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-sandbox-docker:1.0.0")
    // implementation("io.github.kongweiguang:ja-agent-observability:1.0.0")
}
```

### Gradle (Groovy DSL)

```groovy
dependencies {
    implementation 'io.github.kongweiguang:ja-agent-core:1.0.0'
    // Optional modules:
    // implementation 'io.github.kongweiguang:ja-agent-spring-boot-starter:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-solon-starter:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-store-jdbc:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-mcp:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-skills:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-skills-jdbc:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-workspace:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-sandbox-docker:1.0.0'
    // implementation 'io.github.kongweiguang:ja-agent-observability:1.0.0'
}
```

## Requirements

- **JDK 21+** — compiled with `--release 21`; **no `--enable-preview`** flags are required.
- **Managed stack** — OkHttp `4.12.0`, Jackson `2.19.4`, NetworkNT JSON Schema `1.5.9`, SLF4J
  `2.0.17`, Spring Boot `3.5.14` (Spring Boot starter only), Solon `4.1.1` (Solon starter only,
  with optional `solon-web-sse`), and Micrometer (observability module only).
- **SLF4J binding** — core libraries depend only on `slf4j-api`; supply your preferred logging
  binding (for example `logback-classic`) in the application.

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
(using `OPENAI_API_KEY`), `ModelRef.anthropic("claude-sonnet-4-5")` (using `ANTHROPIC_API_KEY`), or
an OpenAI-compatible endpoint. `Ja.quickChat(model, prompt)` is available for one-shot calls.

### 2. Spring Boot Starter (`@JaTool` + Reconnectable SSE)

Add `ja-agent-spring-boot-starter` and Spring Web MVC. The starter creates a shared `AgentRuntime`
(defaulting to Memory or JSONL `AgentStore`), scans Spring beans for `@JaTool` methods, collects any
host-declared `AgentStore` / `AgentExtension` / `AgentMiddleware` / `ToolGuardrail` beans, and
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

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.spring.web.AgentSseBridge;
import java.time.Duration;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class ChatController {
    private final AgentRuntime runtime;
    private final AgentSseBridge sseBridge;

    public ChatController(AgentRuntime runtime, AgentSseBridge sseBridge) {
        this.runtime = runtime;
        this.sseBridge = sseBridge;
    }

    @PostMapping(path = "/chat", consumes = MediaType.TEXT_PLAIN_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(
            @RequestBody String prompt,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        AgentRun<String> run = runtime.openSession().prompt(prompt);
        return sseBridge.bridge(run, lastEventId, Duration.ofMinutes(5));
    }
}
```

To reconnect, pass the `RunKey` (or retained `AgentRun<?>`) and the client's `Last-Event-ID` header
to `bridge(run, lastEventId, timeout)`. Disconnecting or timing out an SSE connection releases only
that subscription and **never aborts the background run**.

To plug in JDBC persistence or Skills, simply declare them as Spring beans — the starter picks them
up automatically:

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

### 3. Solon Starter (`@JaTool` + Reconnectable SSE)

Add `ja-agent-solon-starter` (and optional `org.noear:solon-web-sse` for SSE endpoints). Solon
discovers `JaAgentSolonPlugin` automatically via `META-INF/solon/`, binds `ja.agent.*` from `Props`,
scans `@Component` beans for `@JaTool` methods, collects any host-declared `AgentStore` /
`AgentExtension` beans, and registers `AgentSseBridge`:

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
import io.github.kongweiguang.ja.agent.solon.web.AgentSseBridge;
import java.time.Duration;
import org.noear.solon.annotation.Controller;
import org.noear.solon.annotation.Header;
import org.noear.solon.annotation.Inject;
import org.noear.solon.annotation.Mapping;
import org.noear.solon.annotation.Post;
import org.noear.solon.web.sse.SseEmitter;

@Controller
public class ChatController {
    @Inject
    private AgentRuntime runtime;

    @Inject
    private AgentSseBridge sseBridge;

    @Post
    @Mapping("/chat")
    public SseEmitter chat(String prompt, @Header("Last-Event-ID") String lastEventId) {
        AgentRun<String> run = runtime.openSession().prompt(prompt);
        return sseBridge.bridge(run, lastEventId, Duration.ofMinutes(5));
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

</details>

<details>
<summary><strong>HITL approval suspend &amp; resume (non-blocking)</strong></summary>

A suspended `AgentRun` keeps its `result()` future open until human decisions arrive. Listen for
`AgentEvent.RunSuspended` (or poll/handle approval from your HTTP endpoint), submit decisions via
`session.submitSuspension(...)`, then await `run.result()`:

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.concurrent.CompletableFuture;

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.openAi("gpt-4.1-mini"))
        .toolsFromObject(myRefundTools)
        .approvalPolicy(ApprovalPolicy.defaults())
        .build()) {
    var session = runtime.openSession();
    AgentRun<String> run = session.prompt("Refund order ORD-1024 for 128.00 due to damaged package.");
    CompletableFuture<SuspensionBatch> suspended = new CompletableFuture<>();
    try (AutoCloseable sub = run.events().onEvent(sequenced -> {
        if (sequenced.event() instanceof AgentEvent.SuspensionOpened opened) {
            suspended.complete(opened.batch());
        }
    })) {
        SuspensionBatch batch = suspended.join();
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
        AgentResult<String> result = run.result().toCompletableFuture().join();
        if (result.isSuccess() && result.finalMessage() != null) {
            System.out.println(result.finalMessage().text());
        }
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

</details>

<details>
<summary><strong>MCP, lazy <code>SKILL.md</code> / JDBC Skills, Workspace, Docker Sandbox &amp; Observability</strong></summary>

```java
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.mcp.McpExtension;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.skills.SkillsExtension;
import io.github.kongweiguang.ja.agent.skills.source.FileSystemSkillSource;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceExtension;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.local.LocalWorkspaceProvider;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.nio.file.Path;

var workspaceProvider = LocalWorkspaceProvider.sandboxed(
        Path.of(".ja-workspaces"), WorkspacePolicy.defaults());

try (McpExtension mcp = new McpExtension(
             new McpServerConfig("docs", URI.create("http://localhost:8090/mcp")));
     AgentRuntime runtime = Ja.agent()
             .model(ModelRef.openAi("gpt-4.1-mini"))
             .extension(mcp)
             .extension(new SkillsExtension(new FileSystemSkillSource("fs", Path.of("skills"))))
             .extension(new WorkspaceExtension(workspaceProvider))
             .middleware(JaObservability.middleware(meterRegistry))
             .build()) {
    // Ready with MCP tools, lazy SKILL.md catalog + read_skill, sandboxed Workspace, and metrics.
}
```

</details>

## AI Coding Skill (`SKILL.md`)

Ja ships a ready-to-use AI coding skill at [`SKILL.md`](SKILL.md) with verified `1.0.0` coordinates,
API pitfall checks, and copy-pasteable recipes for Claude Code, Cursor, Codex, and Antigravity. Copy
it into your project's `.agents/skills/ja-agent/SKILL.md` (or `.claude/skills/ja-agent/SKILL.md`) to
give coding assistants accurate Ja conventions out of the box.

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

> **Warning:** These integration tests drop and recreate all 10 `ja_*` tables (plus `ja_skill`)
> before every test method. Always target a **disposable** test database and pass
> `-Dja.jdbc.it.allowReset=true` explicitly.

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
  **MySQL 8.4 (DB04)** covering both `ja-agent-store-jdbc` and `ja-agent-skills-jdbc`.
- **Release** ([`.github/workflows/publish.yml`](.github/workflows/publish.yml)) triggers on `v*`
  tags (or manual `workflow_dispatch` dry-run), gates on PostgreSQL 16 and MySQL 8.4 integration
  tests, verifies tag/POM alignment and all **50** PGP `.asc` signatures, publishes to Maven Central
  via `-Possrh`, and creates a GitHub Release.

## Reference Application

`ja-agent-demo` is maintained as an **independent reference application** (Spring Boot 3.5 + React
19 + SSE) consuming the published Ja libraries — keeping this repository strictly library-only.
The legacy desktop/CLI codebase is preserved on the [`old`](https://github.com/kongweiguang/Ja/tree/old)
branch.

## License

Copyright 2026 kongweiguang / Ja Contributors. Licensed under the
[Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) and [CHANGELOG](CHANGELOG.md).
