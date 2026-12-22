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
Rust, Node.js, or vendor SDK lock-in. Model providers, session storage, tool guardrails, approvals,
structured outputs, sub-runs, MCP servers, and observability compose through explicit, replaceable
DDD ports.

Core libraries (`ja-ai`, `ja-agent-core`) have **zero Spring, Solon, or Micrometer dependencies**. Optional
companion modules add PostgreSQL/MySQL/H2 JDBC persistence, Streamable HTTP MCP, lazy `SKILL.md`
catalogs, Micrometer observability, a Spring Boot 3.5 starter, and a Solon 4.1 starter with reconnectable SSE.

[Why Ja?](#why-ja) · [Architecture](#architecture) · [Modules](#modules) · [Installation](#installation) · [Quick Start](#quick-start) · [Recipes](#recipes) · [AI Coding Skill](#ai-coding-skill-skillmd) · [Runtime Invariants](#runtime--concurrency-invariants) · [Building & Testing](#building--testing) · [CI & Release](#continuous-integration--release)

---

## Why Ja?

| Option | Best for |
| --- | --- |
| Raw vendor LLM SDKs | Single-turn HTTP completions without durable sessions, tool batching, approvals, or recovery |
| Python / Node agent runtimes | Multi-runtime stacks comfortable running an extra process and IPC boundary beside Java |
| Heavy all-in-one AI platforms | Opinionated stacks coupling web servers, vector DBs, and provider SDKs into one bundle |
| **`Ja`** | **Pure Java 21 backend services needing a lean, auditable, multi-tenant Agent runtime with durable sessions, HITL approvals, typed structured output, sub-runs, and zero vendor SDK lock-in** |

## Architecture

```mermaid
flowchart TB
    subgraph App["Application Layer"]
        Direct["Direct Java API (Ja.agent() / AgentRuntime)"]
        Starter["ja-agent-spring-boot-starter (@JaTool · AgentSseBridge · Auto-Config)"]
        SolonStarter["ja-agent-solon-starter (SPI Plugin · @JaTool · Solon SseEmitter Bridge)"]
    end

    subgraph Core["ja-agent-core (DDD Agent Runtime)"]
        Loop["Pi Dual Loop (Tool Batch + SteeringQueue / FollowUpQueue)"]
        Session["Tree Session + CAS (SessionKey tenant/user/session · branch · compact)"]
        HITL["HITL Approval Port (Two-Phase Preflight · Freeze · Suspend · Resume)"]
        Output["Structured Output (AUTO / NATIVE_SCHEMA / TOOL_FALLBACK + Self-Correction)"]
        SubRun["Sub-run Delegation (Frozen Context Seed · Concurrency & Depth Limits)"]
        Guard["Middleware Chain · ToolGuardrail · Head+Tail Output Protection"]
    end

    subgraph AI["ja-ai (Provider-Neutral Model & Streaming Layer)"]
        Protocols["OpenAI Completions · OpenAI Responses · Anthropic Messages · Mock"]
        Stream["Bounded Backpressure EventStream · Multimodal AttachmentPolicy"]
        Infra["HttpTransport (OkHttp 4.12) · Domain JsonValue (Jackson 2.19)"]
    end

    subgraph Ext["Optional Companion Modules"]
        JDBC["ja-agent-store-jdbc (PostgreSQL 16 · MySQL 8.4 · H2)"]
        MCP["ja-agent-mcp (Streamable HTTP MCP Client)"]
        Skills["ja-agent-skills (Lazy SKILL.md Catalog + read_skill)"]
        Obs["ja-agent-observability (Micrometer Metrics & Observation)"]
    end

    Direct --> Core
    Starter --> Core
    SolonStarter --> Core
    Core --> AI
    Core <--> JDBC
    Core <--> MCP
    Core <--> Skills
    Core <--> Obs
```

### Highlights

- **Pure Java 21, zero vendor SDKs** — built on JDK 21 virtual threads, records, sealed types,
  OkHttp `4.12.0`, Jackson `2.19.4`, and NetworkNT JSON Schema `1.5.9`. Maven Enforcer explicitly
  bans vendor AI SDKs and Jackson 3.
- **Three first-class streaming protocols** — native SSE adapters for **OpenAI Chat Completions**
  (and OpenAI-compatible endpoints such as DeepSeek / local gateways), **OpenAI Responses**, and
  **Anthropic Messages**, with strict streaming tool-call identity validation and malformed-call
  replay recovery.
- **Human-in-the-Loop (HITL) approvals** — preflight guardrails evaluate before approval batch
  creation; approved/rejected batches freeze arguments, suspend the run durably with zero side
  effects, and resume the exact same run on decision.
- **Typed structured outputs** — `OutputContract<T>` validates against Draft 2020-12 JSON Schema
  and decodes to Java records/POJOs via `AUTO`, `NATIVE_SCHEMA`, or `TOOL_FALLBACK` with bounded
  self-correction.
- **Native multimodal & bounded attachments** — images, PDFs, and text documents validated by MIME,
  magic bytes, and file/turn byte budgets with tenant-scoped binary storage.
- **Multi-tenant Tree Sessions + CAS** — every table, entry, run, approval, operation key, and
  attachment is partitioned by `SessionKey(tenantId, userId, sessionId)` across Memory, JSONL, and
  JDBC (PostgreSQL 16, MySQL 8.4 `utf8mb4_0900_bin`, and H2).
- **Sub-run collaboration** — spawn isolated child sessions from a frozen context seed with durable
  depth and concurrency admission limits.

## Modules

| Module | Maven coordinate | Purpose |
| --- | --- | --- |
| `ja-ai` | `io.github.kongweiguang:ja-ai:1.0.0` | Provider-neutral model, message, multimodal attachment, domain JSON, and bounded backpressure `EventStream` APIs; OpenAI Completions, OpenAI Responses, and Anthropic Messages adapters over OkHttp `4.12.0` and Jackson `2.19.4`. |
| `ja-agent-core` | `io.github.kongweiguang:ja-agent-core:1.0.0` | DDD Agent runtime: Pi dual-loop execution, `SteeringQueue` / `FollowUpQueue`, Tree Session + CAS, HITL approval suspend/resume, typed `OutputContract<T>`, sub-run delegation, middleware/guardrails, compaction, and Memory/JSONL stores. Zero Spring/Micrometer deps. |
| `ja-agent-store-jdbc` | `io.github.kongweiguang:ja-agent-store-jdbc:1.0.0` | Multi-tenant JDBC `SessionStore` & `ApprovalStore` adapter with transactions, CAS optimistic locking, run leases, binary attachments, and schema verification for PostgreSQL 16, MySQL 8.4, and H2. |
| `ja-agent-mcp` | `io.github.kongweiguang:ja-agent-mcp:1.0.0` | Streamable HTTP Model Context Protocol (MCP) client and remote-tool `AgentExtension` with lazy discovery and per-server fault isolation. |
| `ja-agent-skills` | `io.github.kongweiguang:ja-agent-skills:1.0.0` | Pluggable `SKILL.md` sources (filesystem, classpath, in-memory) with `SkillScope`, `SkillsExtension.scoped(...)`, lazy directory prompt injection, and on-demand `read_skill` loading. |
| `ja-agent-skills-jdbc` | `io.github.kongweiguang:ja-agent-skills-jdbc:1.0.0` | Single-table `ja_skill` JDBC `SkillSource` (`JdbcSkillSource`), schema installer (`JdbcSkillSchema`), and separate admin `JdbcSkillWriter` over JDK `DataSource` (H2, PostgreSQL, MySQL). |
| `ja-agent-workspace` | `io.github.kongweiguang:ja-agent-workspace:1.0.0` | Pure-JDK `Workspace` SPI, `LocalWorkspaceProvider` (`SANDBOXED`/`ROOTED`, SHA-256 `SessionKey` isolation, commands disabled by default), and approval-aware `WorkspaceExtension`. |
| `ja-agent-sandbox-docker` | `io.github.kongweiguang:ja-agent-sandbox-docker:1.0.0` | Zero-heavy-dependency CLI-backed Docker sandbox (`DockerWorkspaceProvider`, `network=none` default, resource limits, positional-arg POSIX file ops, `OUTCOME_UNKNOWN` mapping). |
| `ja-agent-observability` | `io.github.kongweiguang:ja-agent-observability:1.0.0` | Optional Micrometer Metrics and `Observation` middleware with low-cardinality tags and active/waiting run gauges. |
| `ja-agent-spring-boot-starter` | `io.github.kongweiguang:ja-agent-spring-boot-starter:1.0.0` | Spring Boot `3.5.14` auto-configuration, `@JaTool` bean scanning, optional JDBC/Skills/Observability wiring, and reconnectable `AgentSseBridge` with recursive secret redaction. |
| `ja-agent-solon-starter` | `io.github.kongweiguang:ja-agent-solon-starter:1.0.0` | Solon `4.1.1` SPI plugin auto-configuration, explicit `ja.agent.*` `Props` binding, `@JaTool` bean scanning, optional observability wiring, and reconnectable `solon-web-sse` `AgentSseBridge` with recursive secret redaction. |
| `ja-agent-testkit` | `io.github.kongweiguang:ja-agent-testkit:1.0.0` | Test-scope deterministic DSL (`ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario`, `ManualClock`, `FaultInjectingStore`, `StoreContract`). |

> The parent POM (`io.github.kongweiguang:ja-parent:1.0.0`), standalone `ja-bom`, and these **12** libraries (7 under `extensions/`, 2 under `starters/`) form the reactor.
> complete reactor. Add only the modules your service needs.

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
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.model.ModelRef;

try (AgentRuntime runtime = Ja.agent().model(ModelRef.mock("quickstart")).build()) {
    AgentRun run = runtime.openSession().prompt("Hello from Ja");
    AgentResult result = run.result().toCompletableFuture().join();
    System.out.println(result.finalMessage().text());
}
```

For a real model route, swap `ModelRef.mock("quickstart")` with `ModelRef.openAi("gpt-4.1-mini")`
(using `OPENAI_API_KEY`), `ModelRef.anthropic("claude-sonnet-4-5")` (using `ANTHROPIC_API_KEY`), or
an OpenAI-compatible endpoint. `Ja.quickChat(model, prompt)` is available for one-shot calls.

### 2. Spring Boot Starter (`@JaTool` + Reconnectable SSE)

Add `ja-agent-spring-boot-starter` and Spring Web MVC. The starter creates a shared `AgentRuntime`,
scans Spring beans for `@JaTool` methods, and provides `AgentSseBridge`:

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
    public SseEmitter chat(@RequestBody String prompt) {
        AgentRun run = runtime.openSession().prompt(prompt);
        return sseBridge.bridge(run, 0, Duration.ofMinutes(5));
    }
}
```

To reconnect, retain the `AgentRun` and pass the client's last received `afterSequence` to
`bridge(run, afterSequence, timeout)`. Disconnecting or timing out an SSE connection releases only
that emitter and **never aborts the background run**.

### 3. Solon Starter (`@JaTool` + Reconnectable SSE)

Add `ja-agent-solon-starter` (and optional `org.noear:solon-web-sse` for SSE endpoints). Solon
discovers `JaAgentSolonPlugin` automatically via `META-INF/solon/`, binds `ja.agent.*` from `Props`,
scans `@Component` beans for `@JaTool` methods, and registers `AgentSseBridge`:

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
    public SseEmitter chat(String prompt) {
        AgentRun run = runtime.openSession().prompt(prompt);
        return sseBridge.bridge(run, 0L, Duration.ofMinutes(5));
    }
}
```

## Recipes

<details>
<summary><strong>Multi-tenant JDBC persistence (PostgreSQL / MySQL / H2)</strong></summary>

```java
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentSchema;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore;
import javax.sql.DataSource;

JdbcAgentSchema.install(dataSource); // idempotent DDL + schema verification
JdbcAgentStore store = new JdbcAgentStore(dataSource);

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.openAi("gpt-4.1-mini"))
        .sessionStore(store)
        .build()) {
    SessionKey key = new SessionKey("tenant-acme", "user-42", "session-001");
    var session = runtime.openSession(key);
    var run = session.prompt("Summarize our latest release.");
    System.out.println(run.result().toCompletableFuture().join().finalMessage().text());
}
```

</details>

<details>
<summary><strong>HITL approval suspend &amp; resume</strong></summary>

Tools marked with approval requirements suspend the run cleanly before execution, persist the
frozen batch, and resume the exact same `AgentRun` after human approval or rejection:

```java
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.ai.model.ModelRef;

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.openAi("gpt-4.1-mini"))
        .toolsFromObject(myRefundTools)
        .approvalPolicy(ApprovalPolicy.defaults())
        .build()) {
    var session = runtime.openSession();
    var run = session.prompt("Refund order ORD-1024 for 128.00 due to damaged package.");
    run.result().toCompletableFuture().join();

    session.pendingApprovals().ifPresent(batch -> {
        // Inspect batch.approvals(), collect human decision, then resume the exact same run:
        var view = batch.approvals().getFirst();
        ApprovalSubmission submission = new ApprovalSubmission(
                view.request().approvalId(),
                batch.expectedSessionVersion(),
                ApprovalDecision.APPROVE,
                "Approved by operator");
        var resumed = session.resume(submission, "operator-alice");
        System.out.println(resumed.result().toCompletableFuture().join().finalMessage().text());
    });
}
```

</details>

<details>
<summary><strong>Typed structured output (<code>OutputContract&lt;T&gt;</code>)</strong></summary>

```java
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputStrategyMode;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.UserMessage;

record IncidentReport(String severity, String summary) {}

OutputContract<IncidentReport> contract = new OutputContract<>(
        "incident_report_v1",
        IncidentReport.class,
        incidentSchemaJsonObject,
        OutputStrategyMode.AUTO, // NATIVE_SCHEMA when supported, else TOOL_FALLBACK
        2);

var structuredRun = session.promptStructured(
        UserMessage.text("Analyze the timeout incident."), contract);
IncidentReport report = structuredRun.structuredResult().toCompletableFuture().join().value();
```

</details>

<details>
<summary><strong>MCP servers, lazy <code>SKILL.md</code> catalogs &amp; Micrometer observability</strong></summary>

```java
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.agent.mcp.McpExtension;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.skills.SkillsExtension;
import io.github.kongweiguang.ja.agent.skills.source.FileSystemSkillSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.nio.file.Path;

try (McpExtension mcp = new McpExtension(
             new McpServerConfig("docs", URI.create("http://localhost:8090/mcp")));
     AgentRuntime runtime = Ja.agent()
             .model(ModelRef.openAi("gpt-4.1-mini"))
             .extension(mcp)
             .extension(new SkillsExtension(new FileSystemSkillSource(Path.of("skills"))))
             .middleware(JaObservability.middleware(meterRegistry))
             .build()) {
    // Ready with MCP tools, lazy SKILL.md directory + read_skill, and Micrometer metrics.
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
3. **Two-phase tool batch & original order** — preflight (schema validation, `ToolGuardrail`,
   `beforeToolCall`, approval freeze) runs in model order; concurrency-safe batches run in parallel
   on virtual threads while results always commit in original assistant tool-call order.
4. **Never execute truncated calls** — `StopReason.LENGTH` never executes tool calls; structured
   error results are fed back to the model.
5. **Abort protocol closure** — cancellation closes every unexecuted tool call with an aborted
   `ToolResultMessage`, leaving zero dangling tool invocations.
6. **Large output protection** — individual tool results default to a 64 KiB / 2,000-line ceiling
   with UTF-8-safe head + tail truncation (respecting `prunable = false`).
7. **Tree Session + CAS** — entries are append-only; `branch(entryId)` moves only the tip pointer
   without copying history; stale writes fail cleanly with `SessionConflictException` (`A0409`).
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

`verify` compiles all nine reactor projects (`--release 21`), executes 845+ unit tests, runs
**Checkstyle** and **SpotBugs** quality gates, enforces dependency boundaries via **Maven
Enforcer**, and attaches binary, `-sources.jar`, and `-javadoc.jar` artifacts.

### External PostgreSQL / MySQL Integration Tests (DB03 / DB04)

Ordinary `verify` skips `ExternalJdbcDatabaseIT` when no external JDBC URL is configured.

> **Warning:** `ExternalJdbcDatabaseIT` drops and recreates all seven `ja_*` tables before every
> test method. Always target a **disposable** test database and pass `-Dja.jdbc.it.allowReset=true`
> explicitly.

```bash
./mvnw --batch-mode -pl ja-agent-store-jdbc -am verify \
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
  **MySQL 8.4 (DB04)**.
- **Release** ([`.github/workflows/publish.yml`](.github/workflows/publish.yml)) triggers on `v*`
  tags (or manual `workflow_dispatch` dry-run), gates on PostgreSQL 16 and MySQL 8.4 integration
  tests, verifies tag/POM alignment and all 33 PGP `.asc` signatures, publishes to Maven Central
  via `-Possrh`, and creates a GitHub Release.

## Reference Application

`ja-agent-demo` is maintained as an **independent reference application** (Spring Boot 3.5 + React
19 + SSE) consuming the published Ja libraries — keeping this repository strictly library-only.
The legacy desktop/CLI codebase is preserved on the [`old`](https://github.com/kongweiguang/Ja/tree/old)
branch.

## License

Copyright 2026 kongweiguang / Ja Contributors. Licensed under the
[Apache License, Version 2.0](LICENSE). See [NOTICE](NOTICE) and [CHANGELOG](CHANGELOG.md).
