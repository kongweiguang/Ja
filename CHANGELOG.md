# Changelog

All notable changes to Ja are documented here. This project follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and uses semantic versioning.

<!-- @author kongweiguang -->

## [0.3.0] - Unreleased

### Added

- Planned release as a pure Java 21, Apache-2.0 backend Agent runtime with eight Maven Central library modules: `ja-ai`, `ja-agent-core`, `ja-agent-mcp`, `ja-agent-store-jdbc`, `ja-agent-skills`, `ja-agent-observability`, `ja-agent-spring-boot-starter`, and `ja-agent-solon-starter`.
- Added a Pi-style dual-loop runtime with durable Tree Sessions, optimistic CAS updates, isolated sub-run delegation, and resumable human-in-the-loop approval batches.
- Added streaming adapters for OpenAI Completions, OpenAI Responses, and Anthropic Messages, plus typed structured output using `AUTO`, `NATIVE_SCHEMA`, and `TOOL_FALLBACK` strategies.
- Added native multimodal attachment persistence with byte budgets, Micrometer metrics and observations, Streamable HTTP MCP, and lazy `SKILL.md` catalogs.
- Added the Spring Boot Starter (`ja-agent-spring-boot-starter`) and Solon Starter (`ja-agent-solon-starter`), each with `@JaTool` scanning, optional observability wiring, and a reconnectable `AgentSseBridge`.
- Added Checkstyle and SpotBugs quality gates, plus real PostgreSQL 16 and MySQL 8.4 integration-test CI for JDBC schema, sessions, approvals, runs, attachments, and CAS contention.

