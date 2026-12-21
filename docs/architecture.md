# Ja 1.0 Architecture

## Position and constraints

Ja is a backend Agent runtime framework written in pure Java 21 and distributed under Apache-2.0. Its design takes inspiration from Pi's minimal philosophy: keep the runtime explicit, make state transitions visible, prefer JDK capabilities, and isolate optional integrations behind small modules.

The baseline has four hard rules:

1. Compile all modules with `--release 21` and retain constructor/method parameter metadata.
2. Keep `ja-ai` independent of Spring, web servers, databases, and vendor SDKs; HTTP uses JDK 21 `java.net.http.HttpClient`.
3. Use Jackson 2.x consistently. Jackson 3 (`tools.jackson.core`) and vendor-specific AI SDKs are rejected by Maven Enforcer.
4. Keep runtime code in the core and integrations at the edges; the demo only composes modules.

Phase 1 establishes these boundaries and the executable build. Runtime behavior is implemented against this model rather than inferred from the scaffold's package names.

## Module boundaries

| Module | Root package | Depends on | Must not contain |
| --- | --- | --- | --- |
| `ja-ai` | `io.github.kongweiguang.ja.ai` | Jackson 2, SLF4J, JDK HTTP | Spring, Netty, OkHttp, databases, vendor SDKs |
| `ja-agent-core` | `io.github.kongweiguang.ja.agent` | `ja-ai`, json-schema-validator, SLF4J | Spring Boot and storage-specific code |
| `ja-agent-mcp` | `io.github.kongweiguang.ja.mcp` | `ja-agent-core` | Application assembly |
| `ja-agent-store-jdbc` | `io.github.kongweiguang.ja.store.jdbc` | `ja-agent-core` | Model provider logic |
| `ja-agent-skills` | `io.github.kongweiguang.ja.skills` | `ja-agent-core`, Jackson YAML | Runtime state ownership |
| `ja-agent-spring-boot-starter` | `io.github.kongweiguang.ja.spring` | Core and Spring Boot; optional integrations | Mandatory web, store, skills, or MCP usage |
| `ja-agent-demo` | `io.github.kongweiguang.ja.demo` | Starter and selected integrations | Reusable runtime implementation |

Optional starter dependencies let an application choose web, JDBC, skills, and MCP support explicitly. The demo declares those choices directly so its runtime classpath is deterministic.

## Core model

### `AgentRuntime`

`AgentRuntime` is the composition and lifecycle owner. It holds provider-neutral ports for models, tools, skills, MCP, and stores; creates sessions; and owns shared resources. It does not put conversation state in global variables.

### `AgentSession`

`AgentSession` is the isolated state boundary for one conversation or task identity. It owns message history, relevant configuration, and session-scoped resources. Separate sessions must not leak mutable state into one another.

### `AgentRun`

`AgentRun` represents one execution within a session, from accepted input to a terminal outcome. It defines cancellation, failure, and completion semantics. A run may perform multiple model and tool steps, but those steps remain attributable to the same run.

### `EventStream`

`EventStream` is the ordered observation boundary for a run. It publishes events such as model output, tool requests, tool results, errors, and completion. Consumers can render or persist events without owning runtime state. Implementations must define backpressure, cancellation, and failure delivery rather than dropping events silently.

The intended flow is:

```text
AgentRuntime -> creates / resumes AgentSession
AgentSession  -> starts AgentRun
AgentRun      -> emits EventStream events and reaches a terminal state
```

## Build and verification

The root `pom.xml` is the single version authority for internal modules and third-party dependencies. Run the full reactor from the repository root:

```bash
mvn -B test-compile
mvn -B verify
```

CI uses JDK 21 and runs `mvn -B verify`. The demo can be packaged with `mvn -B -pl ja-agent-demo -am package` and launched from its executable jar.
