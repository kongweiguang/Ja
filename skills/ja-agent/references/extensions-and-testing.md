<!-- @author kongweiguang -->

# Ja 1.0 Extensions & Testing

## 1. Companion Modules

```java
// JDBC AgentStore (ja_schema_version + 10 tables; PG16 / MySQL 8.4 utf8mb4_0900_bin / H2)
// Pre-1.0 ja_run.first_entry_id migration:
//   PG/H2: ALTER TABLE ja_run ALTER COLUMN first_entry_id DROP NOT NULL
//   MySQL: ALTER TABLE ja_run MODIFY COLUMN first_entry_id VARCHAR(128) NULL
// AgentRuntime calls reconcileOpenChildWaits() on startup even when autoRecovery=false.
JdbcAgentSchema.install(dataSource);
String agentDdl = JdbcAgentSchema.ddlScript(JdbcDialect.POSTGRESQL);
JdbcAgentStore store = new JdbcAgentStore(dataSource);

// MCP (redirects disabled by default; optional McpEndpointPolicy SSRF guard; DispatchState/OUTCOME_UNKNOWN)
McpExtension mcp = new McpExtension(new McpServerConfig("docs", URI.create("https://mcp.example.com/mcp")));
mcp.onSnapshotChanged(() -> log.info("MCP refreshed"));

// Skills (sourceId required; use SkillsExtension.scoped(...) for multi-tenant SaaS)
SkillsExtension skills = new SkillsExtension(new FileSystemSkillSource("fs", Path.of("skills")));
skills.onSnapshotChanged(() -> log.info("Skills refreshed"));

// JDBC Skills (ja_schema_version + ja_skill; note JdbcSkillSchema.Dialect vs JdbcDialect!)
JdbcSkillSchema.install(dataSource);
String skillDdl = JdbcSkillSchema.ddlScript(JdbcSkillSchema.Dialect.POSTGRESQL);
JdbcSkillSource skillSource = new JdbcSkillSource(dataSource, new SkillScope("tenant-acme", "default"));
JdbcSkillWriter skillWriter = new JdbcSkillWriter(dataSource, new SkillScope("tenant-acme", "default"));

// Pure-JDK Local Workspace (maxScannedEntries=10_000, commands off by default)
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

## 2. Deterministic Testing (`MockModelProvider` & `ja-agent-testkit`)

```java
MockModelProvider provider = new MockModelProvider()
        .enqueueToolCall("c1", "query_order", JsonObject.builder().put("orderId", "ORD-1024").build())
        .enqueueText("Order ORD-1024 is paid.");

try (AgentRuntime runtime = Ja.agent()
        .model(ModelRef.mock("test-model"))
        .providerRegistry(ProviderRegistry.createDefault(
                transport, new JacksonJsonCodec(), Credentials.fromEnvironment(), RetryPolicy.none())
                .register(provider))
        .toolsFromObject(new OrderTools())
        .build()) {
    var result = runtime.openSession().prompt("Check ORD-1024").result().toCompletableFuture().join();
    assertThat(result.state()).isEqualTo(RunState.COMPLETED);
}
```

Use `ja-agent-testkit` (`<scope>test</scope>`) for `ScriptedModelScenario`, `RecordingTool`, `ApprovalScenario`, `ManualClock`, `FaultInjectingStore`, `AgentEventAssertions`, and `StoreContract`.
