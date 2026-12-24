<!-- @author kongweiguang -->

# Ja（驾）

<p align="left">
  <a href="README.md">English</a> | <strong>简体中文</strong> · <a href="https://github.com/open-ja">OpenJa</a> · <a href="https://open-ja.github.io/ja-docs/">📖 在线文档</a> · <a href="https://open-ja.github.io/ja-docs/guide/cookbook/">实战 Cookbook</a> · <a href="https://open-ja.github.io/ja-docs/reference/error-codes/">错误码</a>
</p>

[![OpenJa](https://img.shields.io/badge/Community-OpenJa-06D6E8.svg)](https://github.com/open-ja)
[![CI](https://github.com/open-ja/ja/actions/workflows/ci.yml/badge.svg)](https://github.com/open-ja/ja/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.kongweiguang/ja-agent-core.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/io.github.kongweiguang/ja-agent-core)
[![Docs](https://img.shields.io/badge/Docs-Starlight-111827.svg)](https://open-ja.github.io/ja-docs/)
[![Agent Skill](https://img.shields.io/badge/Skill-npx%20skills%20add-10b981.svg)](#ai-编程-skillskillsja-agent-与-skillmd)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![JDK](https://img.shields.io/badge/JDK-21%2B-blue.svg)](#环境要求)
[![Modules](https://img.shields.io/badge/Modules-12-blue.svg)](#模块总览)
[![Release](https://img.shields.io/github/v/release/open-ja/ja)](https://github.com/open-ja/ja/releases/latest)

**极简、纯 Java 21 的后端 AI Agent 运行时框架，汲取 Pi 双层循环与树形会话设计精髓。**

**Ja** 将 Pi 的极简运行时哲学——双层 Agent 循环、只追加树形会话（Tree Session）、Steering / Follow-up 双队列与 `SKILL.md` 懒加载——带入纯 Java 21 服务端生态：**零 Rust、零 Node.js、零厂商 SDK 绑定**。模型协议、统一持久化存储、工具守卫、人工审批挂起（HITL）、强类型结构化输出、子任务委派、MCP 服务、Skills 目录、本地/容器 Workspace 与可观测性均以清晰的可替换端口按需组合。

核心库（`ja-ai`、`ja-agent-core`）**不依赖 Spring、Solon 或 Micrometer**；可选扩展模块提供 PostgreSQL / MySQL / H2 多租户 JDBC 持久化、Streamable HTTP MCP 客户端、懒加载 `SKILL.md` 与单表 JDBC Skills、纯 JDK 本地 Workspace、CLI 驱动的 Docker 沙箱、Micrometer 可观测性，以及支持断线重连 SSE 的 Spring Boot 3.5 与 Solon 4.1 Starter。

[为什么选择 Ja？](#为什么选择-ja) · [整体架构](#整体架构) · [模块总览](#模块总览) · [安装依赖](#安装依赖) · [快速开始](#快速开始) · [进阶示例](#进阶示例) · [AI 编程 Skill](#ai-编程-skillskillsja-agent-与-skillmd) · [核心不变量](#运行时与并发不变量) · [构建与测试](#构建与测试) · [在线文档](https://open-ja.github.io/ja-docs/)

---

## 为什么选择 Ja？

| 方案 | 适用场景 |
| --- | --- |
| 原始厂商 LLM SDK | 简单单轮对话，不包含持久化会话、工具批处理、审批挂起与恢复能力 |
| Python / Node Agent 框架 | 接受在 Java 后端旁额外部署跨语言进程与 IPC 边界的多语言技术栈 |
| 重型一体化 AI 平台 | 将 Web 框架、向量库与厂商 SDK 强绑定在一起的重量级平台 |
| **`Ja`** | **需要轻量化、可审计、多租户隔离、具备 HITL 审批、强类型结构化输出、子任务协作且零厂商 SDK 绑定的纯 Java 21 后端服务** |

## 整体架构

```mermaid
flowchart TB
    subgraph App["应用接入层"]
        Direct["纯 Java API（Ja.agent() / AgentRuntime）"]
        Starter["starters/ja-agent-spring-boot-starter（@JaTool · AgentSseBridge · 自动装配）"]
        SolonStarter["starters/ja-agent-solon-starter（SPI 插件 · @JaTool · Solon SseEmitter 桥）"]
    end

    subgraph Core["ja-agent-core（Agent 核心运行时）"]
        Loop["Pi 双层循环（工具批 + SteeringQueue / FollowUpQueue）"]
        Session["树形会话 + CAS（SessionKey 租户隔离 · branch · compact）"]
        HITL["统一挂起端口（Preflight · 参数冻结 · 挂起与恢复）"]
        Output["强类型结构化输出（AUTO / NATIVE_JSON_SCHEMA / TOOL_FALLBACK + 自纠错）"]
        SubRun["子任务协作（冻结上下文种子 · 深度与并发准入控制）"]
        Guard["中间件责任链 · ToolGuardrail · 大输出头尾裁剪保护"]
    end

    subgraph AI["ja-ai（厂商中立模型与流式层）"]
        Protocols["OpenAI Completions · OpenAI Responses · Anthropic Messages · Gemini · Mock"]
        Stream["有界背压 EventStream · 多模态 AttachmentPolicy"]
        Infra["HttpTransport（OkHttp 4.12）· 领域 JsonValue（Jackson 2.19）"]
    end

    subgraph Ext["extensions/（可选生态扩展模块）"]
        JDBC["ja-agent-store-jdbc（PostgreSQL 16 · MySQL 8.4 · H2）"]
        MCP["ja-agent-mcp（Streamable HTTP MCP 客户端）"]
        Skills["ja-agent-skills（懒加载 SKILL.md 目录 + 多租户隔离）"]
        SkillsJdbc["ja-agent-skills-jdbc（单表 ja_skill Source & Writer）"]
        Workspace["ja-agent-workspace（纯 JDK SANDBOXED / ROOTED 工作区）"]
        Docker["ja-agent-sandbox-docker（CLI 驱动 Docker 沙箱）"]
        Obs["ja-agent-observability（Micrometer 指标与 Observation）"]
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

### 核心特性

- **纯 Java 21，零厂商 SDK 锁定**：基于 JDK 21 虚拟线程、Record、Sealed Interface、OkHttp `4.12.0`、Jackson `2.19.4` 与 NetworkNT JSON Schema `1.5.9`；Maven Enforcer 显式禁止混入厂商 AI SDK 与 Jackson 3。
- **主流流式协议原生适配**：内置四种线协议 **OpenAI Chat Completions**（`openai-completions`）、**OpenAI Responses**（`openai-responses`）、**Anthropic Messages**（`anthropic-messages`）与 **Google Gemini**（`google-gemini`）原生 SSE 适配器，以及本地 `mock` 协议，具备流式工具身份强校验；DeepSeek、Qwen、Ollama、vLLM、OneAPI/LiteLLM 等厂商与网关不单独设协议类型，传入 `baseUrl` 复用对应协议工厂即可。
- **统一持久化工具批与 HITL 挂起恢复**：所有工具批在执行前均通过 `RunCommit.PrepareToolBatch` 原子落盘 `ToolIntent`；强制审批不会被 `AskInput` 绕过；挂起后零副作用释放租约，决策到达后恢复同一 `AgentRun<T>`。
- **强类型结构化输出**：通过 `OutputContract<T>` 结合 Draft 2020-12 JSON Schema 校验并解码为 Java Record/POJO，支持 `AUTO` / `NATIVE_JSON_SCHEMA` / `TOOL_FALLBACK` 及有界自纠错。
- **原生多模态与附件预算**：支持图片、PDF 与文本文档，执行 MIME + 魔数校验、单文件与单轮字节预算，以及按租户隔离的二进制持久化。
- **多租户树形会话 + CAS 乐观锁**：全部数据（会话、节点、运行、挂起、幂等键、附件）均按 `SessionKey(tenantId, userId, sessionId)` 物理隔离，支持 Memory、JSONL 与 JDBC（PostgreSQL 16、MySQL 8.4 `utf8mb4_0900_bin`、H2）。
- **子任务协作（Sub-run）**：从冻结的父上下文种子派生独立子会话，受持久化深度与并发准入限制约束。

## 模块总览

| 模块 | Maven 坐标 | 职责定位 |
| --- | --- | --- |
| `ja-ai` | `io.github.kongweiguang:ja-ai:0.3.4` | 厂商中立的模型、消息、多模态附件、领域 JSON 与有界背压 `EventStream`；基于 OkHttp `4.12.0` 与 Jackson `2.19.4` 的主流流式协议适配器。 |
| `ja-agent-core` | `io.github.kongweiguang:ja-agent-core:0.3.4` | Agent 运行时：Pi 双层循环、`SteeringQueue` / `FollowUpQueue`、树形会话 + CAS、统一挂起/HITL 审批、结构化输出、子任务委派、中间件/守卫、上下文压缩与 Memory/JSONL 存储。零 Spring / Micrometer 依赖。 |
| `extensions/ja-agent-store-jdbc` | `io.github.kongweiguang:ja-agent-store-jdbc:0.3.4` | 多租户 JDBC `AgentStore` 实现（`ja_schema_version` + 10 张存储表），含事务 CAS、运行租约、持久化取消意图、复合游标、`ddlScript(JdbcDialect)`、二进制附件与完整 Schema / 排序规则校验（支持 PostgreSQL 16、MySQL 8.4、H2）。 |
| `extensions/ja-agent-mcp` | `io.github.kongweiguang:ja-agent-mcp:0.3.4` | Streamable HTTP 与 stdio MCP 客户端及远程工具 `AgentExtension`，支持懒发现、`DispatchState` / `OUTCOME_UNKNOWN` 映射、`McpEndpointPolicy` SSRF 校验、带引用计数的 Session LRU+TTL、`tools/list_changed` 刷新联动与配置脱敏。 |
| `extensions/ja-agent-skills` | `io.github.kongweiguang:ja-agent-skills:0.3.4` | 可插拔 `SKILL.md` 源（文件系统 / Classpath / 内存），支持 `SkillScope` 多租户隔离、`SkillsExtension.scoped(...)`、`onSnapshotChanged` 刷新监听、动态目录注入与 `read_skill` 按需读取全文。 |
| `extensions/ja-agent-skills-jdbc` | `io.github.kongweiguang:ja-agent-skills-jdbc:0.3.4` | 单表 `ja_skill` JDBC `SkillSource`（`JdbcSkillSource`）、版本化建表与校验（`JdbcSkillSchema`，含 `ja_schema_version` 与 `ddlScript(Dialect)`）及读写分离的 `JdbcSkillWriter`（支持 H2 / PostgreSQL 16 / MySQL 8.4 `utf8mb4_0900_bin`）。 |
| `extensions/ja-agent-workspace` | `io.github.kongweiguang:ja-agent-workspace:0.3.4` | 纯 JDK `Workspace` SPI、`LocalWorkspaceProvider`（`SANDBOXED`/`ROOTED`、SHA-256 `SessionKey` 隔离、`maxScannedEntries` 有界扫描、默认关闭本地命令）与单一策略来源的 `WorkspaceExtension(provider)`。 |
| `extensions/ja-agent-sandbox-docker` | `io.github.kongweiguang:ja-agent-sandbox-docker:0.3.4` | 零重依赖 Docker CLI 沙箱后端（`DockerSecurityPolicy` 默认 `--cap-drop=ALL`/`no-new-privileges`/`--pids-limit=256`、默认 `network=none`、`ja.namespace`/`ja.owner` 标签、引用计数复用、断连/超时转 `OUTCOME_UNKNOWN`）。 |
| `extensions/ja-agent-observability` | `io.github.kongweiguang:ja-agent-observability:0.3.4` | 可选 **37 项**低基数 Micrometer 指标（30 项事件 + 7 项实时运维：租约续期失败、恢复扫描/积压、准入等待、SSE、MCP 与沙箱）、**7 项** `Observation` 中间件与 `OtelExecutionTraceBridge`。 |
| `starters/ja-agent-spring-boot-starter` | `io.github.kongweiguang:ja-agent-spring-boot-starter:0.3.4` | Spring Boot `3.5.14` 自动装配 `AgentRuntime`、Memory/JSONL/JDBC `AgentStore`、`ModelRouteResolver`、`@JaTool` Bean 扫描、可选 `OtelExecutionTraceBridge`、Actuator `JaAgentHealthIndicator` 以及支持断线重连的 `AgentSseBridge`。 |
| `starters/ja-agent-solon-starter` | `io.github.kongweiguang:ja-agent-solon-starter:0.3.4` | Solon `4.1.1` SPI 插件自动装配、显式 `ja.agent.*` `Props` 绑定（Memory/JSONL/JDBC、`temperature`、`http.*`、`sse.max-timeout`、三态 `autoRecovery`）、`ModelRouteResolver`、`@JaTool` Bean 扫描、可选 `OtelExecutionTraceBridge` 以及 `solon-web-sse` `AgentSseBridge`。 |
| `ja-agent-testkit` | `io.github.kongweiguang:ja-agent-testkit:0.3.4` | `test` scope 确定性测试工具集（`ScriptedModelScenario`、`RecordingTool`、`ApprovalScenario`、`ManualClock`、`FaultInjectingStore`、`StoreContract`）。 |

> 父 POM（`io.github.kongweiguang:ja-parent:0.3.4`）、独立 `ja-bom` 加上以上 **12 个库模块**（共 **14 个 Reactor 工程**）构成完整构建，业务按需引入即可。

## 安装依赖

### Maven

推荐先导入 `ja-bom` 统一管理 Ja 全系列模块版本（不污染 Spring / Jackson 等第三方依赖管理）：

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
<!-- 纯 Java 独立接入核心运行时（无需 Spring） -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-core</artifactId>
  <version>0.3.4</version>
</dependency>

<!-- 或接入 Spring Boot 3.5 Starter（自动引入 ja-ai + ja-agent-core + 自动装配） -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-spring-boot-starter</artifactId>
  <version>0.3.4</version>
</dependency>

<!-- 或接入 Solon 4.1 Starter（自动引入 ja-ai + ja-agent-core + SPI 插件自动装配） -->
<dependency>
  <groupId>io.github.kongweiguang</groupId>
  <artifactId>ja-agent-solon-starter</artifactId>
  <version>0.3.4</version>
</dependency>

<!-- 按需引入的可选生态模块 -->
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

### Gradle（Kotlin DSL）

```kotlin
dependencies {
    implementation(platform("io.github.kongweiguang:ja-bom:0.3.4"))
    implementation("io.github.kongweiguang:ja-agent-core")
    // 可选扩展模块：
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

### Gradle（Groovy DSL）

```groovy
dependencies {
    implementation platform('io.github.kongweiguang:ja-bom:0.3.4')
    implementation 'io.github.kongweiguang:ja-agent-core'
    // 可选扩展模块：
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

## 环境要求

- **JDK 21+**：使用 `--release 21` 编译，**无需开启 `--enable-preview`**。
- **托管依赖基线**：OkHttp `4.12.0`、Jackson `2.19.4`、NetworkNT JSON Schema `1.5.9`、SLF4J `2.0.17`、Spring Boot `3.5.14`（仅 Spring Boot Starter）、Solon `4.1.1`（仅 Solon Starter，`solon-web-sse` 为可选）与 Micrometer（仅可观测性模块）。
- **日志绑定**：日志方面核心库仅依赖 `slf4j-api`，应用按需引入日志实现（如 `logback-classic`）；`ja-agent-core` 另依赖 `jackson-datatype-jdk8` 以支持 `Optional<T>`。

## 快速开始

### 1. 五行代码快速运行（零凭据 Mock）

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

接入真实大模型时，只需将 `ModelRef.mock("quickstart")` 替换为 `ModelRef.openAi("gpt-4.1-mini")`（读取 `OPENAI_API_KEY`）、`ModelRef.openAiResponses(...)`、`ModelRef.anthropic("claude-sonnet-4-5")`（读取 `ANTHROPIC_API_KEY`）或 `ModelRef.gemini(...)`。四个协议工厂均提供对称重载：`(model)`、`(model, String|URI baseUrl)` 与 `(model, String|URI baseUrl, String credentialId)`。厂商与网关不是独立协议，传入对应 `baseUrl` 复用匹配协议工厂即可，例如 `ModelRef.openAi("deepseek-chat", baseUrl, "DEEPSEEK_API_KEY").withProvider("deepseek")`。`.withProvider(String)` 只修改提供方标签；`.withEndpoint(URI)` 显式拒绝内嵌 userinfo，并在规范化 Origin 变化时清空 `credentialId`、重新计算兼容档位与能力。`ModelRouteSupport.resolveEndpoint(api, model, baseOrEndpoint)` 会按协议确定性补全裸 Origin 与版本化 base（`/v1/chat/completions` 或 `/chat/completions`、`/v1/responses` 或 `/responses`、`/v1/messages` 或 `/messages`，以及 Gemini 的 `/v1beta/models/{model}:streamGenerateContent?alt=sse`），完整 endpoint 幂等，后缀冲突则快速失败。官方 Origin 使用官方凭据 ID、`standard()` 兼容档位与官方能力；自定义 Origin 在全部四种协议上均使用 `null` 凭据 ID、`conservative()` 兼容档位与 `conservative()` 能力。一次性短调用可直接使用 `Ja.quickChat(model, prompt)`。

#### 模型路由迁移说明（0.3.3）

| 旧用法 / 已移除项 | Ja 0.3.3 替代方案 |
| --- | --- |
| 将厂商或网关作为独立协议类型 | 仅保留 **4 种内置线协议**（`openai-completions`、`openai-responses`、`anthropic-messages`、`google-gemini`）加 `mock`；传入 `baseUrl` 复用匹配协议工厂 |
| 已移除的 `ModelRef.openAiCompatible(...)` 重载 | 改用 `ModelRef.openAi(model, baseUrl[, credentialId])`，按需链式调用 `.withProvider(...)`、`.withCapabilities(...)`、`.withCompatibility(...)` |
| 已移除的 Starter 配置键 `ja.agent.model.endpoint`、`ja.agent.compaction.summary.model-endpoint`、`ja.agent.compaction.summary.modelEndpoint`（启动快速失败） | 改用 `ja.agent.model.base-url` 与 `ja.agent.compaction.summary.model-base-url` |
| 在 `ModelRef.withEndpoint(URI)` 中内嵌 userinfo | 直接以 `INVALID_ARGUMENT` 拒绝；改为通过 `CredentialResolver` 解析 `credentialId` |
| 无密钥本地 Ollama / vLLM 路由仅将 `credentialId` 留空 | Java 显式调用 `.withoutCredential()`（`ModelRef.ANONYMOUS_CREDENTIAL_ID = "ja:anonymous"`），Spring Boot / Solon YAML 设置 `ja.agent.model.anonymous: true`（或 `ja.agent.compaction.summary.model-anonymous: true`） |

### 2. Spring Boot Starter（`@JaTool` + 创建与 SSE 重连分离）

引入 `ja-agent-spring-boot-starter` 与 Spring Web MVC 后，Starter 自动装配共享 `AgentRuntime`（默认 Memory，支持 JSONL 与可选 JDBC `AgentStore`），通过 `ModelRouteResolver` 解析默认凭据（`credential-id` 默认为 `null`），扫描 Spring Bean 中的 `@JaTool` 方法，收集宿主声明的 `AgentStore` / `AgentExtension` / `AgentMiddleware` / `ToolGuardrail` Bean，按需装配 `OtelExecutionTraceBridge` 与 Actuator `JaAgentHealthIndicator`，并提供 `AgentSseBridge`：

```java
import io.github.kongweiguang.ja.agent.tool.JaTool;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class TimeTools {
    @JaTool(name = "current_time", description = "获取当前 UTC 时间", readOnly = true)
    public String currentTime() {
        return Instant.now().toString();
    }
}
```

建议将**创建运行**（`POST /runs`，通过 `operationKey` 保证幂等）与**订阅/重连 SSE**（`GET /runs/{runId}/events`，基于双游标 `Last-Event-ID`）明确分离：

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

    // 1. 幂等创建并启动 Run（立即返回 runId，不把运行生命周期绑定到 HTTP 连接）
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

    // 2. 使用双游标 Last-Event-ID（journalCursor:streamEpoch:liveSequence）订阅或断线重连
    // 帧载荷携带 deliveryMode: REPLAY | LIVE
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

SSE 连接断开或超时只会释放当前订阅，**绝不会中止后台运行中的 `AgentRun`**。若创建请求抛出 `RUN_ADMISSION_OUTCOME_UNKNOWN`（`C0409`），**禁止**更换 `operationKey` 盲目重试，应按原 `operationKey` 核对结果。

引入 `ja-agent-store-jdbc` 与 `DataSource` 后，可通过配置直接启用 JDBC 持久化与生产传输参数：

```yaml
ja:
  agent:
    model:
      api: openai-completions
      name: gpt-4.1-mini # 默认为 null：仅官方 OpenAI 且未设置 base-url 时可零配置使用 gpt-4.1-mini，其余必须显式配置
      # provider 默认为 null，由 api 推导
      # base-url: https://api.deepseek.com/v1 # 自定义 Origin -> conservative()/conservative() 与 null credential-id
      temperature: 0.2
      # credential-id 默认为 null，仅由 ModelRouteResolver 按协议与规范化官方 Origin 解析
    store:
      type: jdbc
      auto-install-schema: false # 生产默认仅校验 Schema，DDL 建议显式安装
    # auto-recovery 为三态 Boolean：未配置时 JDBC 默认 true，其余默认 false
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
      cost-policy: track-if-available # 配置 max-cost-amount 与 max-cost-currency 时自动升级为 REQUIRE_PRICING
```

如需自定义装配，也可显式声明 `AgentStore` 或 `SkillsExtension` Bean：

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

### 3. Solon Starter（`@JaTool` + 创建与 SSE 重连分离）

引入 `ja-agent-solon-starter`（如需 SSE 端点再引入可选 `org.noear:solon-web-sse`）后，Solon 通过 `META-INF/solon/` 自动加载 `JaAgentSolonPlugin`，显式绑定 `ja.agent.*` 配置（含 `store.type=jdbc`、`model.temperature`、`http.*`、`sse.max-timeout` 与三态 `auto-recovery`），扫描 `@Component` 中的 `@JaTool` 方法、收集宿主声明的 `AgentStore` / `AgentExtension` Bean、按需装配 `OtelExecutionTraceBridge`，并提供 `AgentSseBridge`：

```java
import io.github.kongweiguang.ja.agent.tool.JaTool;
import java.time.Instant;
import org.noear.solon.annotation.Component;

@Component
public class TimeTools {
    @JaTool(name = "current_time", description = "获取当前 UTC 时间", readOnly = true)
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

> 更多完整指南，请访问 **[Ja 官方使用文档](https://open-ja.github.io/ja-docs/)**。

## 进阶示例

<details>
<summary><strong>多租户 JDBC 持久化（PostgreSQL / MySQL / H2）</strong></summary>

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

JdbcAgentSchema.install(dataSource); // 幂等建表、约束与排序规则校验
JdbcAgentStore store = new JdbcAgentStore(dataSource);

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.openAi("gpt-4.1-mini"))
        .store(store)
        .build()) {
    SessionKey key = new SessionKey("tenant-acme", "user-42", "session-001");
    var session = runtime.openSession(key);
    AgentRun<String> run = session.prompt("总结我们最新版本的改动。");
    AgentResult<String> result = run.result().toCompletableFuture().join();
    if (result.isSuccess() && result.finalMessage() != null) {
        System.out.println(result.finalMessage().text());
    }
}
```

> **Schema 升级与启动对账说明**：若从早期 `ja_run.first_entry_id` 为 `NOT NULL` 的表升级，需在执行
> `JdbcAgentSchema.verify(dataSource)` 前先调整为可空：PostgreSQL/H2 执行
> `ALTER TABLE ja_run ALTER COLUMN first_entry_id DROP NOT NULL`，MySQL 执行
> `ALTER TABLE ja_run MODIFY COLUMN first_entry_id VARCHAR(128) NULL`（用于支持无 Entry 的纯计费运行）。
> 此外，`AgentRuntime` 启动时会调用 `reconcileOpenChildWaits()`，分页扫描
> `store.listAllSessions(128, offset)` 并检查 `SUSPENDED` 运行（即使 `autoRecovery=false`）。

</details>

<details>
<summary><strong>HITL 人工审批挂起与恢复（有界且感知终态）</strong></summary>

挂起后的 `AgentRun.result()` 会持续等待审批完成。在有界且感知终态的循环中检查
`resultFuture.isDone()` 与 `run.state().isTerminal()`，轮询 `session.openSuspension(run.runId())`
（生产环境也可结合 `AgentEvent.SuspensionOpened` 或独立 HTTP 审批入口），并在提交
`ApprovalAnswer` 前通过 `item.request() instanceof ApprovalRequest` 确认请求类型：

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
    AgentRun<String> run = session.prompt("为订单 ORD-1024 退款 128.00 元，原因：商品运输破损。");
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
<summary><strong>强类型结构化输出（<code>OutputContracts.forRecord</code>）</strong></summary>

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
        UserMessage.text("分析本次订单超时故障。"), contract);
AgentResult<IncidentReport> result = run.result().toCompletableFuture().join();
IncidentReport report = result.value();
```

`session.promptStructured(msg, contract)` 可在同一个仍运行的 `AgentRuntime` 进程内执行，并支持
审批挂起后继续恢复。跨进程恢复或 Runtime 重启后的恢复，必须在构建 Runtime 时通过
`AgentRuntime.Builder.outputContract(contract)` 注册合同，供恢复的运行查找对应合同。

</details>

<details>
<summary><strong>优雅排空、持久化取消与 <code>CostPolicy</code></strong></summary>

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

// 核心传输默认参数：10s 连接 / 120s 读 / 30s 写 / 无 callTimeout / 128 并发 / 64 单主机 / 16 空闲 / 5m 保活
OkHttpTransportOptions httpOptions = OkHttpTransportOptions.defaults();

// 有界队列与显式定价策略（配置 maxCost 时自动升级为 REQUIRE_PRICING）
PendingQueuePolicy queuePolicy = PendingQueuePolicy.defaults(); // 64 条，2 MiB
RunBudget budget = RunBudget.builder().costPolicy(CostPolicy.REQUIRE_PRICING).build();

// 使用 Profile 默认合同类型安全启动
var profileRun = session.startWithProfileDefaults(ProfileRunRequest.of("default", userMessage));

// 持久化取消返回 CancelResult(runKey, state, newlyRequested, terminal)：
// state() 为持久化生命周期状态（取消意图落盘期间仍为 RUNNING）；StoredRun.effectiveState() 投影为 CANCEL_REQUESTED；
// newlyRequested() 表示是否首次记录取消意图；terminal() 表示运行是否已进入终态。
CancelResult cancel = store.requestCancel(new CancelRequest(runKey, "cancel-op-1", "operator", "user requested"));

// 两阶段优雅排空：RuntimeState 依次经过 RUNNING -> DRAINING -> CLOSING -> CLOSED
DrainResult drained = runtime.drain(Duration.ofSeconds(15));
```

自定义 `ModelProvider` 应实现三参 `stream(CompletionRequest, CancellationToken, ModelEventSink)`，使核心运行时经由可靠内部通道接收模型事件，避免受 256 条历史队列容量影响。两参重载默认委托 `ModelEventSink.noop()`。

</details>

<details>
<summary><strong>MCP 服务、懒加载 <code>SKILL.md</code>、Workspace 与 Micrometer 可观测性</strong></summary>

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
    // 已同时挂载 MCP 远程工具、懒加载 SKILL.md 目录、沙箱 Workspace 与 Micrometer 指标/实时 Gauge 采集。
}
```

</details>

## AI 编程 Skill（`skills/ja-agent/` 与 `SKILL.md`）

推荐一键安装符合 Agent Skills 规范的多文件渐进披露 Skill（按需加载 `references/`，节省上下文 Token），支持 Claude Code、Cursor、Codex、Antigravity、Windsurf 与 Cline：

```bash
# 推荐：安装模块化 Skill（skills/ja-agent/）
npx skills add open-ja/ja
```

如需单文件版，可将根目录 [`SKILL.md`](SKILL.md) 复制到业务项目的 `.agents/skills/ja-agent/SKILL.md`（或 `.claude/skills/ja-agent/SKILL.md`）。

## 运行时与并发不变量

1. **单 Session 串行、跨 Session 并行**：核心无 `ThreadLocal` 隐式状态，`RunContext`、`ToolCallContext` 与 `CancellationToken` 在 JDK 21 虚拟线程间显式传递。
2. **Pi 双层循环与双队列分离**：内层处理工具批与 `SteeringQueue` 即时引导，外层自然结束时排空 `FollowUpQueue`（均支持 `ALL` / `ONE_AT_A_TIME`）。
3. **持久化工具批与原序落盘**：按模型原始顺序完成校验、守卫、`beforeToolCall`、强制审批校验与本轮工具白名单冻结，执行前提交 `RunCommit.PrepareToolBatch`；全批并发安全时以虚拟线程并行执行，结果严格按原序落盘。
4. **截断禁执行**：`StopReason.LENGTH` 绝不执行工具调用，而是返回结构化错误交回模型处理。
5. **中止协议闭合**：取消后自动持久化关闭打开的挂起批，为所有未执行调用补齐中止 `ToolResultMessage`，已启动且副作用不可确认的调用标记为 `OUTCOME_UNKNOWN`。
6. **大输出头尾裁剪保护**：单工具结果默认上限 64 KiB / 2,000 行，超限执行 UTF-8 安全的头尾裁剪（尊重 `prunable = false`）。
7. **Tree Session + CAS 乐观锁**：节点只追加；`branch(entryId)` 仅移动 `tip` 指针不复制历史；版本冲突与过期 Fence 以 `SessionConflictException`（`A0409`）显式拒绝。
8. **有界背压、断线保活与脱敏**：每个订阅者拥有独立有界队列（慢消费者隔离退出，不阻塞生产者）；SSE 断线不取消后台运行；对外事件递归脱敏密钥。

## 构建与测试

仅需 JDK 21 与内置 Maven Wrapper 即可离线完成全量构建与静态检查：

```bash
./mvnw --batch-mode clean verify
```

```powershell
.\mvnw.cmd --batch-mode clean verify
```

`verify` 将编译全部 **14 个 Reactor 工程**（`--release 21`、`-parameters`），运行全部单元测试，执行 **Checkstyle**、**SpotBugs** 静态质量门禁与 **Maven Enforcer** 依赖边界检查，并产出主 JAR、`-sources.jar` 与 `-javadoc.jar`。

### 外部 PostgreSQL / MySQL 集成测试（DB03 / DB04）

常规 `verify` 在未配置外部数据库连接串时会自动跳过 `ExternalJdbcDatabaseIT` 与 `ExternalJdbcSkillIT`。

> **警告**：外部集成测试在每条测试前会删除并重建 `ja_schema_version` 及全部 10 张存储表（以及 `ja_skill` 表），务必仅指向**可随时销毁的测试数据库**，并显式传入 `-Dja.jdbc.it.allowReset=true`。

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

MySQL 8.4 将 `-Dja.jdbc.it.dialect=MYSQL` 且 `-Dja.jdbc.it.url='jdbc:mysql://127.0.0.1:3306/ja_test?useSSL=false&allowPublicKeyRetrieval=true'` 即可。

## CI 与发版

- **CI**（[`.github/workflows/ci.yml`](.github/workflows/ci.yml)）：在 **Ubuntu、Windows、macOS** 三系统以 Temurin JDK 21 运行全量 `verify`，并在独立服务容器上真实执行 **PostgreSQL 16（DB03）** 与 **MySQL 8.4（DB04）** 集成测试，强制校验 `skipped == 0`（`ExternalJdbcDatabaseIT >= 8`、`ExternalJdbcSkillIT >= 3`，以及仅 MySQL 运行的 `ExternalMysqlSkillCollationIT >= 1`）。
- **发版**（[`.github/workflows/publish.yml`](.github/workflows/publish.yml)）：推送 `v*` 标签（或手动触发 `dry_run` 预演）后，先通过真实 PostgreSQL 16 / MySQL 8.4 门禁，校验标签与 POM 版本一致，通过单次 `clean verify` + `maven-deploy-plugin:3.1.2:deploy`（`-Possrh`）暂存签名产物，对暂存目录内全部 **50 个** `.jar`/`.pom` 与 **50 个** `.asc` 签名（共 100 个文件）执行真实 `gpg --batch --no-tty --verify` 与确定性 SHA-256 清单校验，并严格基于该已校验暂存目录构建 `central-bundle.zip` 且逐项核对压缩包内 `.jar`/`.pom`/`.asc` 的 SHA-256；非 `dry_run` 时直接上传该已校验压缩包至 Sonatype Central Portal API 并轮询至 `PUBLISHED`，最后创建 GitHub Release。

## 参考应用与历史分支

- **官方文档站点**：[https://open-ja.github.io/ja-docs/](https://open-ja.github.io/ja-docs/)（源码位于 [`open-ja/ja-docs`](https://github.com/open-ja/ja-docs)）— 含 [实战 Cookbook](https://open-ja.github.io/ja-docs/guide/cookbook/) 与 [错误码手册](https://open-ja.github.io/ja-docs/reference/error-codes/)
- **参考应用**：[`open-ja/ja-agent-demo`](https://github.com/open-ja/ja-agent-demo) 作为独立的 Spring Boot 3.5 + React 19 参考应用维护，保证本仓库保持纯粹的 Java 库形态。
- **OpenJa 社区生态**：**[OpenJa（「驾」· 驾驭 Java Agent，打造企业级 Java Agent 全套解决方案）](https://github.com/open-ja)** 的核心运行时，同生态项目包括 [`livekit-agents-java`](https://github.com/open-ja/livekit-agents-java)（实时语音 Agent 运行时）、[`livekit-java`](https://github.com/open-ja/livekit-java)（Rust-FFI LiveKit SDK）与 [`llm-protocol-bridge`](https://github.com/open-ja/llm-protocol-bridge)（多协议 LLM 网关）。
- **历史桌面/CLI 版本**：完整归档保留在 [`old`](https://github.com/open-ja/ja/tree/old) 分支。

## 开源协议

Copyright 2026 kongweiguang / Ja Contributors. 基于 [Apache License, Version 2.0](LICENSE) 开源。详见 [NOTICE](NOTICE) 与 [CHANGELOG](CHANGELOG.md).
