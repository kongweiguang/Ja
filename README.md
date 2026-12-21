# Ja

Ja 1.0 is a lightweight backend Agent runtime framework built with **pure Java 21** and licensed under **Apache-2.0**. It follows Pi's minimal philosophy: small module boundaries, explicit runtime state, provider-neutral integrations, and no vendor SDK lock-in.

This Phase 1 repository is a clean Maven multi-module scaffold. It establishes the build, package, and dependency boundaries for the runtime; it does not yet claim a complete Agent implementation.

## Modules

| Module | Responsibility |
| --- | --- |
| `ja-ai` | Provider-neutral AI HTTP/JSON primitives using JDK `HttpClient` and Jackson 2. |
| `ja-agent-core` | Runtime, session, run, event, tool, and model-port abstractions. |
| `ja-agent-mcp` | Model Context Protocol integration. |
| `ja-agent-store-jdbc` | JDBC persistence for sessions and runs. |
| `ja-agent-skills` | Skill discovery and YAML metadata loading. |
| `ja-agent-spring-boot-starter` | Optional Spring Boot auto-configuration and integration. |
| `ja-agent-demo` | Executable Spring Boot composition of the modules. |

See [docs/architecture.md](docs/architecture.md) for module boundaries and the `AgentRuntime` / `AgentSession` / `AgentRun` / `EventStream` model.

## Requirements

- JDK 21 or newer; all bytecode is compiled with `--release 21`.
- Maven with access to Maven Central.

## Build

```bash
mvn -B test-compile
mvn -B verify
```

The parent POM manages Spring Boot `3.5.14`, Jackson `2.19.4`, JUnit `5.12.2`, SLF4J `2.0.17`, json-schema-validator `1.5.9`, and H2 `2.3.232`. The Enforcer rule rejects Jackson 3 and vendor-specific AI SDKs.

## Run the demo

```bash
mvn -B -pl ja-agent-demo -am package
java -jar ja-agent-demo/target/ja-agent-demo-1.0.0-SNAPSHOT.jar
```

## License

Copyright 2026 kongweiguang / Ja Contributors. Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).
