<!-- @author kongweiguang -->

# Ja 0.3.4 Extensions, `SKILL.md` Authoring & Testing

## 1. `SKILL.md` Authoring Spec (Lazy Loading)

Ja injects only `<available_skills>` (`name` + `description`, capped at **`16,384` chars**). Models call read-only `read_skill(name)` (`prunable = false`) on demand.

```text
skills/
├── refund-sop/
│   ├── SKILL.md       # Skill boundary (sibling files are not scanned as separate skills)
│   └── examples.md
└── quick-guide.md     # Root-level *.md files also supported
```

```markdown
---
name: refund-sop
description: Standard operating procedure and risk rules for order refunds.
tags:
  - order
  - refund
disable-model-invocation: false
---

# Order Refund SOP

1. Always call `query_order` first to verify order status.
2. Refunds above 500 require human approval.
```

Exact constraints (`SkillDescriptor` / `SkillMarkdownParser` / `SkillDocument`):
- Must open and close with standalone `---` lines.
- `name` (required): ASCII lowercase kebab-case `[a-z0-9]+(?:-[a-z0-9]+)*`, max **64** chars.
- `description` (required): non-blank string, max **1,024** chars.
- `tags` (optional): array of non-blank strings.
- `disable-model-invocation` (optional): strict boolean (**kebab-case, NOT camelCase**), default `false`.
- Limits: max **1 MiB** UTF-8 file (body max `1,000,000` chars), strict UTF-8, **no YAML aliases**, max depth `20`, `2,048` tokens, `128` object fields, `256` array elements, `16 KiB` scalar.

## 2. Companion Modules

```java
// JDBC AgentStore (ja_schema_version + 10 tables; PG16 / MySQL 8.4 utf8mb4_0900_bin / H2)
// Pre-1.0 ja_run.first_entry_id migration:
//   PG/H2: ALTER TABLE ja_run ALTER COLUMN first_entry_id DROP NOT NULL
//   MySQL: ALTER TABLE ja_run MODIFY COLUMN first_entry_id VARCHAR(128) NULL
// AgentRuntime calls reconcileOpenChildWaits() on startup even when autoRecovery=false.
JdbcAgentSchema.install(dataSource);
String agentDdl = JdbcAgentSchema.ddlScript(JdbcDialect.POSTGRESQL);
JdbcAgentStore store = new JdbcAgentStore(dataSource);

// MCP (Streamable HTTP / stdio; redirects disabled by default; optional McpEndpointPolicy SSRF guard;
//      requiresApproval=true by default; DispatchState/OUTCOME_UNKNOWN; tool origin is ToolOrigin.Mcp)
McpExtension mcp = new McpExtension(new McpServerConfig("docs", URI.create("https://mcp.example.com/mcp")));
mcp.onSnapshotChanged(() -> log.info("MCP refreshed"));

// Single-tenant Skills (sourceId required; higher priority wins on name collision)
SkillsExtension skills = new SkillsExtension(new SkillCatalog(
        new FileSystemSkillSource("fs", Path.of("skills"), 100),
        new ClasspathSkillSource("cp", "skills", 0, "refund-sop")));
skills.onSnapshotChanged(() -> log.info("Skills refreshed"));

// Multi-tenant JDBC Skills (ja_schema_version + ja_skill; note JdbcSkillSchema.Dialect vs JdbcDialect!)
// SkillScope segments reject leading/trailing whitespace and NUL chars.
JdbcSkillSchema.install(dataSource);
String skillDdl = JdbcSkillSchema.ddlScript(JdbcSkillSchema.Dialect.POSTGRESQL);
SkillScope scope = SkillScope.forTenant("tenant-acme");
JdbcSkillWriter skillWriter = new JdbcSkillWriter(dataSource, scope);
SkillDescriptor desc = new SkillDescriptor(
        "refund-sop", "Acme refund SOP", "admin-portal",
        List.of("order", "refund"), false, "jdbc://tenant-acme/refund-sop");
skillWriter.save(new SkillDocument(desc, "# Acme Refund SOP\n\nRequire manager approval above 200."));

var builtin = new ClasspathSkillSource("builtin", "skills", 0, "refund-sop");
var cache = new ConcurrentHashMap<String, SkillCatalog>();
SkillsExtension scopedSkills = SkillsExtension.scoped(sessionKey ->
        cache.computeIfAbsent(sessionKey.tenantId(), tenantId ->
                new SkillCatalog(new JdbcSkillSource(dataSource, SkillScope.forTenant(tenantId), 100), builtin)));

// Pure-JDK Local Workspace (SANDBOXED/ROOTED; maxScannedEntries=10_000; commands off by default;
//   tools: list_files, read_file, write_file, delete_file, optional execute_command)
var workspace = LocalWorkspaceProvider.sandboxed(Path.of(".ja-workspaces"), WorkspacePolicy.defaults());
WorkspaceExtension workspaceExt = new WorkspaceExtension(workspace);

// Docker Sandbox (DockerSecurityPolicy: --cap-drop=ALL, no-new-privileges, --pids-limit=256, network=none)
var docker = new DockerWorkspaceProvider(DockerSandboxOptions.builder("alpine:3.20").build());
WorkspaceExtension dockerExt = new WorkspaceExtension(docker);

// Micrometer Observability (37 metrics: wire BOTH middleware and operationalMetrics)
ObservabilityMiddleware observability = JaObservability.create(
        meterRegistry, ObservationRegistry.NOOP, JaObservabilityOptions.defaults());
// On AgentRuntime.Builder:
//   .middleware(observability)
//   .operationalMetrics(observability.metrics())
//   .traceBridge(JaObservability.otelTraceBridge())
```

## 3. Deterministic Testing (`ScriptedModelScenario`, `MockModelProvider` & `ja-agent-testkit`)

`MockModelProvider` drains all queued steps in a **single** `stream(...)` call, so use `ScriptedModelScenario` (`ja-agent-testkit`, `<scope>test</scope>`) for multi-turn tool-call loops:

```java
ScriptedModelScenario scenario = new ScriptedModelScenario()
        .respondToolCall("c1", "query_order", JsonObject.builder().put("orderId", "ORD-1024").build())
        .respondText("Order ORD-1024 is paid.");

try (OkHttpTransport transport = new OkHttpTransport();
     AgentRuntime runtime = Ja.agent()
             .model(ModelRef.mock("test-model"))
             .providerRegistry(ProviderRegistry.createDefault(
                     transport, new JacksonJsonCodec(), Credentials.fromEnvironment(), RetryPolicy.none())
                     .register(scenario))
             .toolsFromObject(new OrderTools())
             .build()) {
    var result = runtime.openSession().prompt("Check ORD-1024").result().toCompletableFuture().join();
    scenario.assertRequestCount(2);
    assertThat(result.state()).isEqualTo(RunState.COMPLETED);
    assertThat(result.finalMessage()).isNotNull();
    assertThat(result.finalMessage().text()).isEqualTo("Order ORD-1024 is paid.");
}
```

Use `ja-agent-testkit` (`<scope>test</scope>`) for `ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario` (`awaitSuspended`, `approveAll`, `denyAll`, `submitInput`), `ManualClock`, `FaultInjectingStore`, `AgentEventAssertions`, and `StoreContract`.
