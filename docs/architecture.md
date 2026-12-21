# Ja Architecture

## Position and constraints

Ja is a backend Agent framework written in **pure Java 21** and distributed under **Apache-2.0**. The root Maven reactor contains one parent and exactly six library modules. It has no Rust or Node.js build step and no executable demo module; `ja-agent-demo` is an independent reference application that consumes these libraries from its own repository.

The design follows Pi's minimal philosophy: explicit runtime state, small module boundaries, provider-neutral ports, and optional integrations at the edges.

1. Every module compiles with `--release 21` and retains constructor/method parameter metadata.
2. `ja-ai` keeps Spring, web servers, databases, and vendor-specific AI SDKs out of its domain APIs. Its HTTP/SSE implementation is **OkHttp 4.12.0**, not JDK `HttpClient`.
3. JSON uses **Jackson 2.19.4** behind the `JsonCodec` port. Tool argument validation uses **NetworkNT 1.5.9** (`com.networknt:json-schema-validator`) behind `JsonSchemaValidator`.
4. Runtime rules live in the core domain/application layers. Storage, MCP, Skills, and Spring Boot are replaceable integrations rather than prerequisites for every application.
5. Maven Enforcer rejects Jackson 3 (`tools.jackson.core`) and vendor-specific AI SDK dependencies.

## Module boundaries

| Module | Root package | Depends on | Boundary and responsibility |
| --- | --- | --- | --- |
| `ja-ai` | `io.github.kongweiguang.ja.ai` | Jackson 2, SLF4J, OkHttp | Model/message/JSON/stream domain APIs and SPIs; protocol providers and HTTP/JSON infrastructure. No Spring, database, or vendor SDK dependency. |
| `ja-agent-core` | `io.github.kongweiguang.ja.agent` | `ja-ai`, NetworkNT, SLF4J | Agent domain model, application runtime and loops, tool/middleware ports, and default memory/JSONL infrastructure. No Spring Boot or JDBC dependency. |
| `ja-agent-mcp` | `io.github.kongweiguang.ja.mcp` | `ja-agent-core`, OkHttp | MCP domain client port, Streamable HTTP infrastructure, and `AgentTool`/`AgentExtension` adapters. No application assembly. |
| `ja-agent-store-jdbc` | `io.github.kongweiguang.ja.store.jdbc` | `ja-agent-core`, `ja-ai`, JDBC | Transactional JDBC repository for the versioned session aggregate. H2 is test-scoped; provider logic stays out of this module. |
| `ja-agent-skills` | `io.github.kongweiguang.ja.skills` | `ja-agent-core`, Jackson YAML | Skill domain/sources, lazy catalog, Markdown parsing, and the `SkillsExtension`/`read_skill` adapter. It does not own runtime state. |
| `ja-agent-spring-boot-starter` | `io.github.kongweiguang.ja.spring` | `ja-ai`, `ja-agent-core`, Spring Boot | Conditional auto-configuration, configuration properties, `@JaTool` bean scanning, and optional Spring MVC SSE adaptation. JDBC, Skills, and MCP remain optional. |

The starter's web dependency is optional so non-web applications can use the runtime without Spring MVC. Applications compose optional modules through their public beans and extension ports.

## DDD layering

| Layer | Concrete location | Responsibility |
| --- | --- | --- |
| Domain | `ja-ai` and `ja-agent-core` `domain` packages; integration `domain` packages | Immutable messages and JSON values, `SessionTree`/`SessionEntry`/`SessionSnapshot`, `RunState`, tool and provider ports, and domain errors. Main domain APIs do not import HTTP, Jackson, NetworkNT, Spring, or JDBC implementations. |
| Application | `ja-agent-core` `application`; MCP and Skills `application` packages | `AgentRuntime`, `AgentSession`, `AgentLoop`, `DefaultAgentRun`, and `ToolBatchExecutor` coordinate use cases, serial execution, queues, persistence boundaries, and extension contributions. |
| Infrastructure | `infrastructure` packages and the JDBC store module | `OkHttpTransport`, `JacksonJsonCodec`, `NetworkntJsonSchemaValidator`, reflective tool registration, memory/JSONL stores, MCP transport, and `JdbcSessionStore` implement the inward-facing ports. |
| Interface / composition | top-level `Ja`, starter `autoconfigure` and `web` packages | The facade and Spring composition root expose small application-facing APIs while keeping infrastructure choices outside the domain. |

Dependency direction is inward: domain and application code define the contracts, while infrastructure and interface adapters depend on those contracts. Composition roots such as `AgentRuntime.Builder` and `JaAgentAutoConfiguration` may select default infrastructure; that does not make the domain dependent on a particular implementation.

## Runtime model

- **`AgentRuntime`** is the immutable shared configuration and composition root. Its builder freezes tools, middleware, extensions, stores, and policies, then owns the shared virtual-thread executors and session facades.
- **`AgentSession`** is the isolated conversation/task boundary. It permits one active run, keeps steering and follow-up queues separate, and delegates durable tree state to `SessionStore`.
- **`AgentRun`** is one accepted execution. It exposes `runId()`, `sessionId()`, `state()`, `events()`, `result()`, and `abort(String)`; terminal results retain the actual `RunState` rather than hiding failure only in an exception.
- **`EventStream`** is the ordered observation boundary. `DefaultEventStream` provides sequenced events, bounded retained history, replay, independent subscriber queues, and one terminal result. `AgentSseBridge` adapts that stream to reconnectable Spring MVC SSE without owning or cancelling the run.

```text
Ja.agent() / AgentRuntime.builder()
    -> AgentRuntime.openSession()
    -> AgentSession.prompt(...)
    -> AgentRun (state + EventStream + terminal AgentResult)
    -> SessionStore (versioned Tree Session persistence)
```

## Design-pattern map

| Pattern | Ja mapping |
| --- | --- |
| **Strategy** | `ModelProvider`, `HttpTransport`, `JsonCodec`, `CompactionStrategy`, `TokenEstimator`, `SummaryGenerator`, `JsonSchemaValidator`, `ToolOutputProjector`, and `AgentTool` define replaceable policies. `ProviderRegistry` selects a provider by its `supports(ModelRef)` strategy. |
| **Chain of Responsibility** | `AgentMiddleware` is a stably ordered five-point chain (`transformContext`, `prepareRequest`, `beforeToolCall`, `afterToolCall`, `afterTurn`). `ToolGuardrail` participates in preflight; argument transformations are revalidated before execution. |
| **State** | `RunState` encodes legal transitions from `ACCEPTED` through `RUNNING`/`COMPACTING`/`CANCEL_REQUESTED` to exactly one terminal state. `DefaultAgentRun` publishes transitions with atomic compare-and-set and idempotent completion. |
| **Observer** | `EventStream`, `EventSubscriber`, `AgentEvent`, and `DefaultEventStream` decouple producers from renderers/persistence. SSE subscriptions observe runs without changing run ownership. |
| **Registry** | `ProviderRegistry` (newest matching provider wins), frozen `ToolCatalog`, and `SkillCatalog` provide explicit lookup and deterministic snapshots. `AgentExtension` contributes capabilities without modifying the core registry implementation. |
| **Adapter** | `OkHttpTransport` adapts OkHttp to `HttpTransport`; `JacksonJsonCodec` and `NetworkntJsonSchemaValidator` adapt third-party libraries to domain ports. `ReflectiveToolRegistrar`, `McpToolAdapter`, `JdbcSessionStore`, and `AgentSseBridge` adapt methods, MCP, JDBC, and MVC respectively. |
| **Facade** | `Ja.agent()` and `Ja.quickChat(...)` expose the minimal entry points; `AgentRuntime`, `AgentSession`, and `AgentRun` hide the internal loop and persistence coordination behind stable application-facing handles. |

These mappings implement **DIP** (domain depends on abstractions) and **OCP** (new providers, tools, stores, and transports can be added through ports/registries instead of changing the loop).

## HTTP, JSON, and Schema transport

`ja-ai` domain code calls `HttpTransport.execute(...)` and `HttpTransport.streamSse(...)`; it does not expose OkHttp types. `OkHttpTransport` is the default **OkHttp 4.12.0** adapter, with bounded timeouts, status/error mapping, SSE handling, and cancellation. The MCP Streamable HTTP infrastructure also implements `HttpTransport` and composes the shared OkHttp transport where appropriate.

`JacksonJsonCodec` keeps Jackson 2 nodes private behind the provider-neutral `JsonValue` model. `NetworkntJsonSchemaValidator` similarly confines NetworkNT and Jackson nodes to infrastructure while validating tool arguments against their schemas. Replacing any of these adapters does not require changing `AgentLoop` or the domain model.

## Key runtime invariants

### Pi dual loop

`AgentLoop` has an **inner model/tool/steering loop** and an **outer follow-up loop**. The inner loop runs compaction, context projection, middleware, model streaming, tool batches, and after-turn decisions until a natural stop. Only then does the outer loop drain `FollowUpQueue`; `SteeringQueue` is drained inside the inner loop. The two queues are never mixed, and an idle session is not awakened merely by enqueueing a message.

### Two-phase tool batch and original-order backfill

`ToolBatchExecutor` first performs **preflight for the whole batch**: tool lookup, argument-error checks, JSON Schema validation, guardrails, and middleware. It then executes eligible calls sequentially or in parallel according to the global and per-tool execution modes. Finalization, `ToolResultMessage` creation, events, and persistence backfill results in the **original assistant tool-call order**, including immediate validation/guardrail errors; parallel completion order cannot reorder the conversation.

### Truncated calls are never executed

An assistant response with `StopReason.LENGTH` goes through `failTruncated`: every visible tool call receives an explicit non-executed error result explaining that arguments may be incomplete. `ABORTED` and `ERROR` responses likewise close visible calls without invoking them. Partial assistant stream snapshots are not persisted as complete history, preventing half-written tool calls from entering the next model context.

### Abort closes the run and every visible call

`abort(String)` requests cooperative cancellation through `CANCEL_REQUESTED` and the shared `CancellationToken`. The loop closes every visible tool call, including calls not yet executed, before publishing one terminal result/event. An already-running tool receives cooperative cancellation; its side effect or final outcome may be unknown and is never falsely reported as rolled back. Terminal states are idempotent, and no new run can overlap the active session run.

### Large output keeps head + tail

`DefaultToolOutputProjector` protects model context with a default **64 KiB / 2,000-line** boundary. For prunable tools it retains disjoint **head and tail** regions, places a truncation summary inside the byte budget, respects UTF-8 code-point boundaries, and adds structured truncation details. Non-prunable results are left untouched.

### Tree Session + CAS optimistic locking

`SessionTree` is an append-only aggregate projection: entries have stable identities and parent links, `tipEntryId` selects the active root-to-tip path, and switching tips preserves inactive branches. `SessionStore.appendEntries(...)` checks both `expectedVersion` and `expectedTipEntryId`; `switchTip(...)` and metadata updates check the expected version. Stale writes raise `SessionConflictException` instead of overwriting another writer. Memory, JSONL, and JDBC adapters implement the same CAS-style optimistic-lock and tree-integrity contract.

## Build and verification

Run from the repository root with JDK 21:

```bash
mvn -B clean verify
mvn -B clean install
```

The expected reactor is **7/7 projects**: `ja-parent` plus `ja-ai`, `ja-agent-core`, `ja-agent-mcp`, `ja-agent-store-jdbc`, `ja-agent-skills`, and `ja-agent-spring-boot-starter`. There is no `ja-agent-demo` module or demo packaging step in this repository.
