# Ja

**Ja** is an **Apache-2.0** Agent framework for backend applications, written in **pure Java 21**. This repository is a library-only Maven reactor with **six modules** and **no Rust or Node.js build chain**. Model providers, runtime state, tools, and integrations are connected through explicit, replaceable ports.

## Modules

| Module | Position in the framework |
| --- | --- |
| `ja-ai` | Provider-neutral model, message, JSON, and event-stream APIs; protocol adapters with `HttpTransport`, **OkHttp 4.12.0**, and **Jackson 2.19.4** infrastructure. |
| `ja-agent-core` | The DDD Agent runtime: Pi-style dual loops, sessions and runs, tools, middleware, compaction, and memory/JSONL stores; **NetworkNT 1.5.9** JSON Schema validation. |
| `ja-agent-mcp` | Streamable HTTP Model Context Protocol client and remote-tool `AgentTool` adapters. |
| `ja-agent-store-jdbc` | JDBC `SessionStore` repository with transactions, tree history, and CAS optimistic locking. |
| `ja-agent-skills` | Skill sources, lazy `SKILL.md` catalogs, and the `read_skill` extension. |
| `ja-agent-spring-boot-starter` | Optional Spring Boot auto-configuration, `@JaTool` bean scanning, and reconnectable Spring MVC SSE through `AgentSseBridge`. |

The parent POM plus these six libraries is the complete reactor. Applications choose the integrations they need; the framework does not impose a web server, database, or provider SDK on every consumer.

## Quickstart

The following **five-line** example uses the credential-free built-in mock provider. Imports are omitted for brevity; the classes are `ModelRef`, `Ja`, `AgentRuntime`, `AgentRun`, and `AgentResult` from the packages used by the source and tests.

```java
try (AgentRuntime runtime = Ja.agent().model(ModelRef.mock("quickstart")).build()) {
    AgentRun run = runtime.openSession().prompt("Hello from Ja");
    AgentResult result = run.result().toCompletableFuture().join();
    System.out.println(result.finalMessage().text());
}
```

Read `result.state()` and `result.finalMessage()` for the outcome. For a real OpenAI route, replace `ModelRef.mock(...)` with `ModelRef.openAi("gpt-4.1-mini")` and set `OPENAI_API_KEY`; `ModelRef.anthropic(...)` is also available. `Ja.quickChat(model, prompt)` is the one-shot convenience API when an isolated runtime is preferable.

## Spring Boot Starter

Add `ja-agent-spring-boot-starter` and Spring MVC to an application. The starter creates the shared `AgentRuntime`, scans Spring beans for `@JaTool` methods, and creates an `AgentSseBridge` when MVC is present.

```java
@Component
public class TimeTools {
    @JaTool(name = "current_time", description = "Get the current UTC time", readOnly = true)
    public String currentTime() {
        return Instant.now().toString();
    }
}
```

A controller can start a run and return its event stream directly. `AgentSseBridge.bridge(AgentRun, long, Duration)` is the public bridge method; the second argument is the last event sequence already received by the client.

```java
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

For reconnection, retain the same `AgentRun` and pass its `afterSequence` to `bridge(...)`. Disconnecting or timing out an SSE response releases only that connection; it does **not** abort the background run.

## Reference application

`ja-agent-demo` is now an **independent reference application repository**, not a module of this repository. It composes these libraries in its own application build, including the executable Spring Boot/SSE example. See that repository for demo-specific running instructions; executable application and frontend code intentionally do not belong to this six-library reactor.

## Build

Requirements are JDK 21 or newer and Maven with access to Maven Central. All modules compile with `--release 21`.

```bash
mvn -B clean verify
mvn -B clean install
```

The build runs the parent and all six modules (seven reactor projects). The parent manages OkHttp `4.12.0`, Jackson `2.19.4`, NetworkNT `1.5.9`, Spring Boot `3.5.14`, JUnit `5.12.2`, SLF4J `2.0.17`, and H2 `2.3.232`. Maven Enforcer rejects Jackson 3 and vendor-specific AI SDKs.

Architecture and implementation documentation (`architecture.md`, `implementation-plan.md`) is maintained in the workspace-level `docs/` directory outside this code repository.

## License

Copyright 2026 kongweiguang / Ja Contributors. Licensed under the **Apache License, Version 2.0**. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
