<!-- @author kongweiguang -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Ja 1.0 实施计划与开发基线（多 Agent 协同单一事实源）

本文档为所有参与 `Ja` 开发的协调者、评审者（Codex）和实施者（Pi / Subagents）的**统一实施计划与防跑偏基线**。开工前务必先核对本文档和 [architecture.md](architecture.md)。

---

## 一、项目定位与不可变基线

- **定位**：纯 Java 21、Apache-2.0 开源协议、面向后端服务器的轻量级极简 Agent 运行时框架。
- **架构源泉**：吸收 `Pi`（极简双层循环、Tree Session、Steering/Follow-up 队列、Skill 延迟加载）、`AgentScope Java`（版本化乐观锁 CAS、清晰 Spring 条件装配）、`Embabel Agent`（`@JaTool` 声明式工具与强类型 `ToolFlags`）、`Codex / JCode`（大输出 head+tail 保护、严格协议闭合与 Guardrail）的设计精华，**绝不引入过度膨胀的平台杂糅**。
- **技术栈强约束**：
  - **JDK**：Java 21（`--release 21`，Records / Sealed Interfaces / Pattern Matching / Virtual Threads / Text Blocks）
  - **HTTP**：OkHttp `4.12.0`（`okhttp` + `okhttp-sse`，挂在 `HttpTransport` SPI 下保持可替换）
  - **JSON**：Jackson `2.19.4`（严禁混入 Jackson 3 `tools.jackson.core:*`；`ja-ai` 领域层零泄漏 `JsonNode` / OkHttp）
  - **JSON Schema**：NetworkNT `1.5.9`（Draft 2020-12，Jackson 2 兼容）
  - **日志**：SLF4J `2.0.17`（严禁直接调用 Log4j/Logback API 或 `System.out`）
  - **Spring Boot**：`3.5.14`（仅限 Starter 模块，`ja-ai` 与 `ja-agent-core` 零 Spring 依赖）
  - **开源协议**：Apache-2.0（所有源码保留 SPDX 头与 `@author kongweiguang`）
- **仓库边界**：
  - 主仓库 `ja`：仅包含 **6 个纯 Java 库模块**，零 Rust、零 Tauri、零 Node 构建链；旧版桌面/CLI 代码归档在 `old` 分支。
  - 独立示范仓库 `ja-agent-demo`：独立维护的准生产 Spring Boot + React 参考应用（消费本地/远程 Maven 构件），绝不反向污染 `ja` 核心 API。
  - 参考源码目录 `ref/`（已加入 `.gitignore`）：本地对照学习用，严禁提交入库。

---

## 二、DDD 分层、设计模式与核心不变量

1. **DDD 分层**：各模块按 `domain`（聚合/实体/值对象/领域服务/SPI 端口）→ `application`（运行编排/用例）→ `infrastructure`（OkHttp/Jackson/NetworkNT/JDBC/YAML 适配器）→ 门面（`Ja` / Spring Autoconfigure）组织，严格依赖倒置（DIP）与开闭原则（OCP）。
2. **核心设计模式**：Strategy（Provider / Retry / Compaction / OutputProjector）、Chain of Responsibility（5 点 Middleware + ToolGuardrail）、State（RunState / SessionState）、Observer（有界背压 EventStream）、Registry/Factory（ProviderRegistry / ToolCatalog）、Adapter（MCP / JDBC / Reflective `@JaTool` / SSE Bridge）、Facade（`Ja`）。
3. **不可破坏的 8 条运行时不变量**：
   1. **单 Session 串行、跨 Session 并行**：无 `ThreadLocal` 核心状态，显式传递 `RunContext` / `ToolCallContext` / `CancellationToken`。
   2. **Pi 双层循环与双队列分离**：内层处理工具批 + `SteeringQueue`，外层自然结束时排空 `FollowUpQueue`（各支持 `ALL` / `ONE_AT_A_TIME`）。
   3. **两段式工具批与原序落盘**：按模型原始顺序完成 preflight（校验 + Guardrail + `beforeToolCall`）→ 全批 `concurrencySafe` 时虚拟线程并行否则串行 → 严格按 Assistant 原始顺序回填持久化 `ToolResultMessage`。
   4. **截断禁执行**：`stopReason == LENGTH` 绝不执行任何工具调用，生成错误结果交回模型。
   5. **Abort 协议闭合**：取消后为所有未执行调用补齐中止 `ToolResultMessage`，不留悬空 `toolCall`。
   6. **大输出硬保护**：单个工具结果默认上限 64 KiB / 2000 行，超出做 UTF-8 安全 `head + tail` 裁剪（尊重 `prunable=false`）。
   7. **Tree Session + CAS 乐观锁**：Entry append-only；`branch(entryId)` 仅移动 `tip` 不复制历史；版本不匹配抛 `SessionConflictException`（`A0409`）。
   8. **流背压与断线保活**：每个订阅者独立有界队列，慢订阅者触发 `SlowSubscriberException` 隔离退出不阻塞生产者；SSE 断线仅释放订阅句柄，绝不自动取消后台 `AgentRun`；所有对外序列化事件对密钥字段递归脱敏。

---

## 三、实施阶段与状态追踪

| 阶段 | 模块 / 范围 | 负责人 | 状态 | 验收门禁与产出 |
| --- | --- | --- | --- | --- |
| Phase 0 | 工具链核验、旧版归档 `old` 分支、Codex 架构定稿 | Orchestrator + Codex | DONE | `old` 指向 `a5670b6b`，JDK 21.0.7 + Maven 3.9.16 |
| Phase 1 | 清理旧栈、搭建 Apache-2.0 Java 21 多模块骨架 | `pi-scaffold` | DONE | 零 Rust/Tauri/Node 残留，Enforcer 生效 |
| Phase 2 | `ja-ai`（OkHttp + Jackson + 3 大协议 + 背压流） | `pi-ja-ai` | DONE (`43fc8607`) | 64 Tests 全绿（含 `MockWebServer` 真实 SSE/重试/取消） |
| Phase 3 | `ja-agent-core`（DDD 运行时 + Pi 双层循环 + Tree Session） | `pi-ja-agent-core` | DONE (`0d5bf439`) | 35 Tests 全绿（JDK 21 实测） |
| Phase 4a | `ja-agent-mcp`（Streamable HTTP + 弱依赖降级） | `pi-mcp` | DONE (`baf9f2ac`) | 18 Tests 全绿（含持久 SSE 早返回与降级） |
| Phase 4b | `ja-agent-store-jdbc`（三表 JDBC + 事务 CAS 压测） | `pi-store-jdbc` | DONE (`35a1be2f`) | 20 Tests 全绿（16 虚拟线程并发 CAS + PG 兼容） |
| Phase 4c | `ja-agent-skills`（`SKILL.md` 目录注入 + `read_skill`） | `pi-skills` | DONE (`7a733350`) | 31/32 通过（1 项 Windows symlink 权限条件跳过） |
| Phase 4d | `ja-agent-spring-boot-starter`（自动装配 + `@JaTool` + SSE 桥） | `pi-spring-starter` | DONE (`f8223f24`) | 19 Tests 全绿（含代理感知扫描与断线保活） |
| Phase 5 | 剥离 Demo 至独立仓库、同步框架文档、6 模块 `clean install` | `pi-ja-cleanup` | DONE (`4fc54fd9`) | 188 Tests（187 pass / 0 fail / 1 skip），构件已入 `.m2` |
| Phase 6 | **Codex 全仓终审 & 根因返工闭环** | Codex + Pi 返工 | DONE | 4 项 Must Fix + 3 项 Should Fix 全部从根因修复，全量 233 Tests 绿灯通过 |
| Phase 7 | 独立参考应用 `ja-agent-demo`（Spring Boot + React）联调与实测 | `pi-demo-backend` + `pi-demo-frontend` | DONE | Spring Boot 3.5 + React 19 + `@microsoft/fetch-event-source`；16 Tests 全绿，实调本机 Magpie DeepSeek 工具调用 + SSE + H2 持久化闭环通过 |
| Phase 8 | **下一代核心能力演进（按需规划）** | 待 Phase 6/7 完成后排期 | PLANNED | 见下方第四节 Backlog |

### Phase 6 Codex 终审根因整改清单（已全部根治）

- [x] **MF-1 租户隔离全链路闭环**：将 `SessionKey(tenantId, userId, sessionId)` 贯穿 `SessionStore` 与 `AgentRuntime` 的缓存/读取/追加/分支/删除/幂等全链路；JDBC 三表复合主键/外键全量带 `tenant_id + user_id`；JSONL SHA-256 租户分区与校验。
- [x] **MF-2 `operationKey` 与首条消息原子落盘**：`SessionStore.appendEntriesWithOperation(...)` 原子写入首条用户消息与 `operationKey -> runId` 绑定；JDBC 单事务、JSONL 单条原子记录 + `FileChannel.lock()` 跨进程互斥。
- [x] **MF-3 全链路凭据与诊断脱敏**：`ja-ai` 共享 `SensitiveDataSanitizer`；HTTP / MCP 401/403 丢弃响应体；`ToolCall.argumentsError` 禁拼 raw JSON；`AgentEventSerializer` 字段键名 + 文本双重脱敏。
- [x] **MF-4 `AgentSseBridge` 每连接发送隔离**：全局调度器仅非阻塞发信号，每连接独立 128 有界队列 + 专属虚拟线程写循环 + 独立 timeout/清理路径，慢客户端零队头阻塞。
- [x] **SF-1 Shutdown 有限 Deadline**：`AgentRuntime.Builder.shutdownTimeout(Duration)`（默认 5s）与 `AgentSession.close(Duration)`，杜绝无限 `join()`。
- [x] **SF-2 Responses / Anthropic 协议终态严格校验**：Responses `response.incomplete` 仅 `max_output_tokens` 映射 `LENGTH`，其余按结构化错误；Anthropic 缺 `stop_reason` 明确报协议错误 `C0200`。
- [x] **SF-3 Skills 解析统一 UTF-8 字节与 YAML 节点预算**：统一按 UTF-8 字节上限 + YAML streaming token/字段/数组/标量预算 + `NOFOLLOW_LINKS` 读取复核。

---

## 四、Ja 框架后续演进 Backlog（核心竞争力深化）

在 Phase 6 终审清零与 Phase 7 Demo 实测闭环后，框架自身按优先级推进以下增强：

1. **P1 — 显式审批挂起/恢复（HITL Approval Port）**：把 `ToolFlags.requiresApproval()` 升级为完整的服务端挂起/恢复闭环（`RunState.WAITING_APPROVAL` 释放 Session 槽位、持久化 `ApprovalRequest`、恢复时校验 `revision`）。
2. **P1 — 强类型结构化输出（Structured Output Strategy）**：提供 `OutputContract<T>` + `NativeJsonSchemaStrategy` / `ToolFallbackStrategy` + Jackson 反序列化与 NetworkNT 校验 + 有限重试。
3. **P2 — 原生多模态与附件受控读取**：扩展 `ImageContent` / PDF 受控字节预算校验与 Provider 模态交集检查。
4. **P2 — 子任务协作（Sub-run / Frozen Context Seed）**：独立子 Session + 冻结父上下文快照 + 显式 `ChildRunResult` 回传，不共享父可变状态。
5. **P2 — OpenTelemetry / Micrometer 可观测性扩展模块**：`ja-agent-observability`（基于 `AgentMiddleware` + `EventSubscriber` 无侵入接入，保持核心零耦合）。
6. **P3 — Maven Central 发布准备**：Javadoc/Sources 插件、PGP 签名、Checkstyle/SpotBugs 静态质量门禁与真实 PostgreSQL Testcontainers CI。

---

## 五、统一验证门禁（每次提交前必跑）

```powershell
$env:JAVA_HOME = 'C:\Users\24052\.jdks\liberica-21.0.7'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
& 'C:\Users\24052\AppData\Local\Programs\IntelliJ IDEA Ultimate 2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd' -B clean verify
```
