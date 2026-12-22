# Changelog

All notable changes to Ja are documented here. This project follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and uses semantic versioning.

<!-- @author kongweiguang -->

## [0.3.1] - 2026-12-22

### Added

- Added the Solon Starter (`ja-agent-solon-starter`) for Solon `4.1.1`: SPI plugin auto-configuration, explicit `ja.agent.*` `Props` binding, `@JaTool` bean scanning with singleton proxy fallback, optional Micrometer observability wiring, and an optional reconnectable `solon-web-sse` `AgentSseBridge`, bringing the published Maven Central library count to eight modules.
- Added `SKILL.md` for AI coding agents (`ja-agent` skill) covering Ja runtime, tool, session, approval, structured output, multimodal, sub-run, Spring Boot, and Solon APIs.

### Fixed

- Fixed the HITL README snippet to use `batch.approvals()` instead of the non-existent `batch.requests()`.
- Scoped Checkstyle `RegexpHeader` to Java files (`fileExtensions="java"`) so `.properties` SPI descriptor files are not checked for Java block comments, and updated the Maven Central release workflow signature gate to `33` signed artifacts.

## [0.3.0] - 2026-12-22

### Added

- Released as a pure Java 21, Apache-2.0 backend Agent runtime with seven initial Maven Central library modules: `ja-ai`, `ja-agent-core`, `ja-agent-mcp`, `ja-agent-store-jdbc`, `ja-agent-skills`, `ja-agent-observability`, and `ja-agent-spring-boot-starter`.
- Added a Pi-style dual-loop runtime with durable Tree Sessions, optimistic CAS updates, isolated sub-run delegation, and resumable human-in-the-loop approval batches.
- Added streaming adapters for OpenAI Completions, OpenAI Responses, and Anthropic Messages, plus typed structured output using `AUTO`, `NATIVE_JSON_SCHEMA`, and `TOOL_FALLBACK` strategies.
- Added native multimodal attachment persistence with byte budgets, Micrometer metrics and observations, Streamable HTTP MCP, and lazy `SKILL.md` catalogs.
- Added the Spring Boot Starter (`ja-agent-spring-boot-starter`) with `@JaTool` scanning, optional observability wiring, and a reconnectable `AgentSseBridge`.
- Added Checkstyle and SpotBugs quality gates, plus real PostgreSQL 16 and MySQL 8.4 integration-test CI for JDBC schema, sessions, approvals, runs, attachments, and CAS contention.

