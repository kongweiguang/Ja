# Changelog

All notable changes to Ja are documented here. This project follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and uses semantic versioning.

<!-- @author kongweiguang -->

## [0.3.2] - 2026-12-22

### Added

- Added progressive 3-tier context compaction: `ObservationPruner` for deterministic Tier-1 request-local tool-output masking, `CompactionPlanner` for token-driven atomic-group cutting with Split-Turn support across single-turn tool loops, upgraded `SummaryTranscriptRenderer`, structured incremental & bounded chunked `ModelSummaryGenerator` (with `ja.cacheRetention=none`, strict response validation, usage reporting, and immediate cancellation propagation), and proportional tail-preserving `DeterministicSummaryGenerator`.
- Added unified `ContextManager` with normalized provider `UsageAnchor` (`Usage.promptTokensForApi`) and bounded self-calibration, plus `ContextPolicy`, `ContextUsage`, `CompactionRequest`, `CompactionResult`, `SummaryInput`, and `SummaryOutput` domain contracts.
- Added `ContextOverflowClassifier` and `JaErrorCode.CONTEXT_LENGTH_EXCEEDED` (`C0212`), `REQUEST_TOO_LARGE` (`A0413`), and `CONTEXT_BUDGET_EXCEEDED` (`A0703`) across HTTP and SSE error paths for OpenAI Completions, OpenAI Responses, and Anthropic Messages, enabling single bounded reactive overflow compaction retry in `AgentLoop`.
- Added zero-migration optional `CompactionDetails` on `CompactionPayload`, non-privileged `<previous-context-summary>` `UserMessage` projection in `ContextProjection`, and `ContextUsageUpdated`, `ContextCompactionStarted`, and `ContextCompactionFailed` events.
- Added Micrometer compaction metrics (`ja.agent.compactions.total`, `tokens.saved`, `duration`, `summary.tokens`, `context.utilization`) and spans in `ja-agent-observability`, plus full `ja.agent.compaction.*` configuration, `SummaryMode` (`DETERMINISTIC`/`MODEL`/`AUTO`), optional bean injection, and SSE serialization parity in both `ja-agent-spring-boot-starter` and `ja-agent-solon-starter`.

### Fixed

- Decoupled `outputReserveTokens` from `CompletionRequest.maxTokens` (forwarding only explicit `model.maxTokens`), fixing Anthropic `MEDIUM`/`HIGH` thinking-budget rejections.
- Scoped `preflightHistoricalAttachments` to `ContextProjection.effectiveHistory(tree)`, preventing compacted-away attachments from blocking later turns or model switches.
- Fixed repeated-compaction turn blindness and cross-boundary tool-pair safety by planning over `effectiveHistory` rather than scanning only after the physical `COMPACTION` entry.
- Moved manual compaction summarization outside session locks with cooperative cancellation on `session.close()` and strict original-snapshot CAS commit fencing.
- Eliminated unconditional `COMPACTING` state flicker and the `abort()` transition race via atomic `DefaultAgentRun.compareAndSetState`.
- Fixed attachment metadata token estimation during compaction without loading binary payloads.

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

