/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.skills.SkillCatalog;
import io.github.kongweiguang.ja.agent.skills.SkillDescriptor;
import io.github.kongweiguang.ja.agent.skills.SkillDiagnostic;
import io.github.kongweiguang.ja.agent.skills.SkillDocument;
import io.github.kongweiguang.ja.agent.skills.SkillScope;
import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import io.github.kongweiguang.ja.agent.skills.SkillsExtension;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * In-memory H2 tests for {@link JdbcSkillSchema}, {@link JdbcSkillSource}, {@link JdbcSkillWriter},
 * and end-to-end integration with {@link SkillsExtension#scoped}.
 *
 * @author kongweiguang
 */
class JdbcSkillSourceAndWriterTest {
    /** Verifies schema installation is idempotent, records {@code ja_schema_version}, and passes verify. */
    @Test
    void schemaInstallIsIdempotentAndRecordsVersion() throws Exception {
        DataSource dataSource = newDataSource();

        JdbcSkillSchema.install(dataSource);
        JdbcSkillSchema.install(dataSource);

        assertTrue(JdbcSkillSchema.verify(dataSource));
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT schema_version, installed_at_ms FROM "
                                + JdbcSkillSchema.SCHEMA_VERSION_TABLE + " WHERE component = ?")) {
            statement.setString(1, JdbcSkillSchema.COMPONENT);
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(JdbcSkillSchema.CURRENT_SCHEMA_VERSION, rows.getInt("schema_version"));
                assertTrue(rows.getLong("installed_at_ms") > 0L);
            }
        }
        JdbcSkillSource source = new JdbcSkillSource(dataSource);
        assertTrue(source.list(new ArrayList<>()).isEmpty());
    }

    /** Verifies verify and install fail fast on missing or mismatched {@code ja_schema_version} rows. */
    @Test
    void schemaVerifyAndInstallRejectMissingOrMismatchedVersion() throws Exception {
        DataSource missingVersionDs = newDataSource();
        JdbcSkillSchema.install(missingVersionDs);
        try (Connection connection = missingVersionDs.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "DELETE FROM " + JdbcSkillSchema.SCHEMA_VERSION_TABLE
                            + " WHERE component = '" + JdbcSkillSchema.COMPONENT + "'");
        }
        SkillSourceException missingError = assertThrows(
                SkillSourceException.class, () -> JdbcSkillSchema.verify(missingVersionDs));
        assertTrue(missingError.getMessage().contains("Missing schema version row"));

        DataSource mismatchDs = newDataSource();
        JdbcSkillSchema.install(mismatchDs);
        try (Connection connection = mismatchDs.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "UPDATE " + JdbcSkillSchema.SCHEMA_VERSION_TABLE
                            + " SET schema_version = 99 WHERE component = '"
                            + JdbcSkillSchema.COMPONENT + "'");
        }
        SkillSourceException verifyMismatch = assertThrows(
                SkillSourceException.class, () -> JdbcSkillSchema.verify(mismatchDs));
        SkillSourceException installMismatch = assertThrows(
                SkillSourceException.class, () -> JdbcSkillSchema.install(mismatchDs));
        assertAll(
                () -> assertTrue(verifyMismatch.getMessage().contains("mismatch")),
                () -> assertTrue(installMismatch.getMessage().contains("mismatch")));
    }

    /** Verifies {@code ddlScript(Dialect)} covers all dialects and executes idempotently on H2. */
    @Test
    void ddlScriptCoversAllDialectsAndRunsIdempotentlyOnH2() throws Exception {
        assertThrows(NullPointerException.class, () -> JdbcSkillSchema.ddlScript(null));

        String h2Script = JdbcSkillSchema.ddlScript(JdbcSkillSchema.Dialect.H2);
        String pgScript = JdbcSkillSchema.ddlScript(JdbcSkillSchema.Dialect.POSTGRESQL);
        String mysqlScript = JdbcSkillSchema.ddlScript(JdbcSkillSchema.Dialect.MYSQL);

        assertAll(
                () -> assertTrue(h2Script.contains("CREATE TABLE IF NOT EXISTS ja_schema_version")),
                () -> assertTrue(h2Script.contains("CREATE TABLE IF NOT EXISTS ja_skill")),
                () -> assertTrue(h2Script.contains("MERGE INTO ja_schema_version")),
                () -> assertTrue(h2Script.contains("agent-skills")),
                () -> assertTrue(pgScript.contains("ON CONFLICT (component) DO UPDATE")),
                () -> assertFalse(pgScript.contains("utf8mb4_0900_bin")),
                () -> assertTrue(mysqlScript.contains("ON DUPLICATE KEY UPDATE")),
                () -> assertTrue(mysqlScript.contains("utf8mb4_0900_bin")),
                () -> assertTrue(mysqlScript.contains("LONGTEXT")));

        DataSource dataSource = newDataSource();
        executeScript(dataSource, h2Script);
        executeScript(dataSource, h2Script);
        assertTrue(JdbcSkillSchema.verify(dataSource));
    }

    /** Executes semicolon-delimited SQL statements from a generated DDL script on H2. */
    private static void executeScript(DataSource dataSource, String script) throws Exception {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            for (String raw : script.split(";")) {
                String trimmed = raw.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (left, right) -> left.isEmpty() ? right : left + "\n" + right)
                        .trim();
                if (!trimmed.isEmpty()) {
                    statement.execute(trimmed);
                }
            }
        }
    }

    /** Verifies MySQL collation predicate accepts only {@code utf8mb4_0900_bin} with {@code NO PAD}. */
    @Test
    void noPadIdentityCollationAcceptsOnlyUtf8mb40900BinNoPad() {
        assertAll(
                () -> assertTrue(JdbcSkillSchema.isNoPadIdentityCollation("utf8mb4_0900_bin", "NO PAD")),
                () -> assertTrue(JdbcSkillSchema.isNoPadIdentityCollation("UTF8MB4_0900_BIN", "no pad")),
                () -> assertFalse(JdbcSkillSchema.isNoPadIdentityCollation("utf8mb4_0900_ai_ci", "NO PAD")),
                () -> assertFalse(JdbcSkillSchema.isNoPadIdentityCollation("utf8mb4_bin", "PAD SPACE")),
                () -> assertFalse(JdbcSkillSchema.isNoPadIdentityCollation("utf8mb4_0900_bin", "PAD SPACE")),
                () -> assertFalse(JdbcSkillSchema.isNoPadIdentityCollation(null, "NO PAD")),
                () -> assertFalse(JdbcSkillSchema.isNoPadIdentityCollation("utf8mb4_0900_bin", null)));
    }

    /** Verifies dialect DDL emits {@code utf8mb4_0900_bin} only for MySQL/MariaDB product names. */
    @Test
    void createTableSqlEmitsNoPadCollationForMysqlProducts() {
        String mysqlSql = JdbcSkillSchema.createTableSql("MySQL");
        String mariadbSql = JdbcSkillSchema.createTableSql("MariaDB");
        String postgresSql = JdbcSkillSchema.createTableSql("PostgreSQL");
        String h2Sql = JdbcSkillSchema.createTableSql("H2");

        assertAll(
                () -> assertTrue(mysqlSql.contains("CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin")),
                () -> assertTrue(mysqlSql.contains("LONGTEXT")),
                () -> assertTrue(mysqlSql.contains("DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin")),
                () -> assertTrue(mariadbSql.contains("utf8mb4_0900_bin")),
                () -> assertFalse(postgresSql.contains("utf8mb4_0900_bin")),
                () -> assertFalse(h2Sql.contains("utf8mb4_0900_bin")));
    }

    /** Verifies dialect upsert selection and SQL error classifiers remain strict. */
    @Test
    void writerDialectUpsertAndErrorClassifiersAreStrict() {
        assertAll(
                () -> assertTrue(JdbcSkillWriter.nativeUpsertSql("PostgreSQL").contains("ON CONFLICT")),
                () -> assertTrue(JdbcSkillWriter.nativeUpsertSql("MySQL").contains("ON DUPLICATE KEY UPDATE")),
                () -> assertTrue(JdbcSkillWriter.nativeUpsertSql("MariaDB").contains("ON DUPLICATE KEY UPDATE")),
                () -> assertTrue(JdbcSkillWriter.nativeUpsertSql("H2").contains("MERGE INTO")),
                () -> assertEquals(null, JdbcSkillWriter.nativeUpsertSql("SQLite")),
                () -> assertTrue(JdbcSkillWriter.isUniqueViolation(new SQLException("dup", "23505"))),
                () -> assertTrue(JdbcSkillWriter.isUniqueViolation(new SQLException("dup", "23000", 1062))),
                () -> assertFalse(JdbcSkillWriter.isUniqueViolation(new SQLException("not null", "23502"))),
                () -> assertFalse(JdbcSkillWriter.isUniqueViolation(new SQLException("fk", "23503"))),
                () -> assertFalse(JdbcSkillWriter.isUniqueViolation(new SQLException("check", "23514"))),
                () -> assertTrue(JdbcSkillWriter.isTransientConflict(new SQLException("ser", "40001"))),
                () -> assertTrue(JdbcSkillWriter.isTransientConflict(new SQLException("deadlock", "40P01"))),
                () -> assertTrue(JdbcSkillWriter.isTransientConflict(new SQLException("deadlock", "40001", 1213))),
                () -> assertFalse(JdbcSkillWriter.isTransientConflict(new SQLException("syntax", "42000"))));
    }

    /** Verifies schema install rejects an existing {@code ja_skill} table with broken PK or columns. */
    @Test
    void schemaInstallRejectsIncompatibleExistingTable() throws Exception {
        DataSource dataSource = newDataSource();
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_skill (
                        tenant_id VARCHAR(128) NOT NULL,
                        namespace VARCHAR(128) NOT NULL,
                        name VARCHAR(64) NOT NULL,
                        description VARCHAR(1024),
                        body TEXT NOT NULL,
                        disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                        updated_at TIMESTAMP NOT NULL,
                        PRIMARY KEY (tenant_id, name)
                    )
                    """);
        }

        SkillSourceException error = assertThrows(
                SkillSourceException.class, () -> JdbcSkillSchema.install(dataSource));
        assertTrue(error.getMessage().contains("description") || error.getMessage().contains("primary key"));
    }

    /** Verifies install, save, and delete explicitly commit when connections default to {@code autoCommit=false}. */
    @Test
    void installSaveAndDeleteCommitOnNonAutoCommitConnections() {
        DataSource raw = newDataSource();
        AtomicInteger commits = new AtomicInteger();
        DataSource nonAutoCommit = nonAutoCommitDataSource(raw, commits);

        JdbcSkillSchema.install(nonAutoCommit);
        int afterInstall = commits.get();

        SkillScope scope = SkillScope.forTenant("tx-tenant");
        JdbcSkillWriter writer = new JdbcSkillWriter(nonAutoCommit, scope);
        writer.save(document("tx-skill", "tx desc", "tx body", false));
        int afterSave = commits.get();

        // Read from a fresh raw connection to prove the write was committed, not left uncommitted.
        JdbcSkillSource reader = new JdbcSkillSource(raw, scope);
        assertEquals("tx body", reader.load("tx-skill").orElseThrow().body());

        assertTrue(writer.delete("tx-skill"));
        int afterDelete = commits.get();
        assertTrue(reader.load("tx-skill").isEmpty());

        assertAll(
                () -> assertEquals(1, afterInstall),
                () -> assertEquals(2, afterSave),
                () -> assertEquals(3, afterDelete));
    }

    /** Verifies save retries transient serialization errors and commits on a subsequent attempt. */
    @Test
    void saveRetriesTransientSerializationConflict() {
        DataSource raw = newDataSource();
        JdbcSkillSchema.install(raw);
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        DataSource flaky = transientConflictDataSource(raw, 2, attempts, rollbacks);

        SkillScope scope = SkillScope.forTenant("retry-tenant");
        SkillDescriptor saved = new JdbcSkillWriter(flaky, scope)
                .save(document("retry-skill", "retried", "RETRY_BODY", false));

        assertAll(
                () -> assertNotNull(saved),
                () -> assertEquals(3, attempts.get()),
                () -> assertEquals(2, rollbacks.get()),
                () -> assertEquals("RETRY_BODY", new JdbcSkillSource(raw, scope).load("retry-skill").orElseThrow().body()));
    }

    /** Verifies save stops after 3 failed transient attempts and surfaces {@link SkillSourceException}. */
    @Test
    void saveGivesUpAfterBoundedTransientRetries() {
        DataSource raw = newDataSource();
        JdbcSkillSchema.install(raw);
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        DataSource alwaysFails = transientConflictDataSource(raw, 5, attempts, rollbacks);

        SkillScope scope = SkillScope.forTenant("retry-exhausted");
        assertThrows(
                SkillSourceException.class,
                () -> new JdbcSkillWriter(alwaysFails, scope)
                        .save(document("retry-fail", "fails", "BODY", false)));
        assertAll(
                () -> assertEquals(3, attempts.get()),
                () -> assertEquals(3, rollbacks.get()));
    }

    /** Verifies same-content saves and concurrent multi-threaded saves remain idempotent and consistent. */
    @Test
    void saveIsIdempotentForSameContentAndConcurrentWriters() throws Exception {
        DataSource dataSource = newDataSource();
        JdbcSkillSchema.install(dataSource);
        SkillScope scope = SkillScope.forTenant("concurrent-tenant");
        JdbcSkillWriter writer = new JdbcSkillWriter(dataSource, scope);
        JdbcSkillSource source = new JdbcSkillSource(dataSource, scope);

        SkillDocument same = document("idempotent", "Same desc", "SAME_BODY", false);
        writer.save(same);
        writer.save(same);
        assertEquals(1, source.list(new ArrayList<>()).size());
        assertEquals("SAME_BODY", source.load("idempotent").orElseThrow().body());

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<SkillDescriptor>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < threads; index++) {
                int version = index;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    return writer.save(document("race-skill", "desc-" + version, "body-" + version, false));
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<SkillDescriptor> future : futures) {
                assertEquals("race-skill", future.get(15, TimeUnit.SECONDS).name());
            }
        }
        assertEquals(2, source.list(new ArrayList<>()).size());
        assertTrue(source.load("race-skill").orElseThrow().body().startsWith("body-"));
    }

    /** Verifies same-name skills coexist cleanly across tenants and namespaces without overwriting. */
    @Test
    void sameNameSkillsAreIsolatedAcrossTenantsAndNamespaces() {
        DataSource dataSource = newDataSource();
        JdbcSkillSchema.install(dataSource);

        SkillScope tenantADefault = SkillScope.forTenant("tenant-a");
        SkillScope tenantAAlt = SkillScope.of("tenant-a", "team-ops");
        SkillScope tenantBDefault = SkillScope.forTenant("tenant-b");

        JdbcSkillWriter writerADefault = new JdbcSkillWriter(dataSource, tenantADefault);
        JdbcSkillWriter writerAAlt = new JdbcSkillWriter(dataSource, tenantAAlt);
        JdbcSkillWriter writerBDefault = new JdbcSkillWriter(dataSource, tenantBDefault);

        writerADefault.save(document("shared", "A default desc", "BODY_A_DEFAULT", false));
        writerAAlt.save(document("shared", "A ops desc", "BODY_A_OPS", false));
        writerBDefault.save(document("shared", "B default desc", "BODY_B_DEFAULT", false));

        JdbcSkillSource sourceADefault = new JdbcSkillSource(dataSource, tenantADefault);
        JdbcSkillSource sourceAAlt = new JdbcSkillSource(dataSource, tenantAAlt);
        JdbcSkillSource sourceBDefault = new JdbcSkillSource(dataSource, tenantBDefault);

        assertAll(
                () -> assertEquals("BODY_A_DEFAULT", sourceADefault.load("shared").orElseThrow().body()),
                () -> assertEquals("BODY_A_OPS", sourceAAlt.load("shared").orElseThrow().body()),
                () -> assertEquals("BODY_B_DEFAULT", sourceBDefault.load("shared").orElseThrow().body()),
                () -> assertEquals("A default desc", sourceADefault.list(new ArrayList<>()).getFirst().description()),
                () -> assertEquals("A ops desc", sourceAAlt.list(new ArrayList<>()).getFirst().description()),
                () -> assertEquals("B default desc", sourceBDefault.list(new ArrayList<>()).getFirst().description()));
    }

    /** Verifies full save (insert + update), list, load, and scoped delete lifecycle. */
    @Test
    void saveListLoadUpdateAndDeleteWorkWithinScope() {
        DataSource dataSource = newDataSource();
        JdbcSkillSchema.install(dataSource);

        SkillScope scopeA = SkillScope.forTenant("tenant-a");
        SkillScope scopeB = SkillScope.forTenant("tenant-b");
        JdbcSkillWriter writerA = new JdbcSkillWriter(dataSource, scopeA);
        JdbcSkillWriter writerB = new JdbcSkillWriter(dataSource, scopeB);
        JdbcSkillSource sourceA = new JdbcSkillSource(dataSource, scopeA);
        JdbcSkillSource sourceB = new JdbcSkillSource(dataSource, scopeB);

        SkillDescriptor saved = writerA.save(document("deploy-guide", "v1 desc", "v1 body", false));
        writerB.save(document("deploy-guide", "B desc", "B body", false));

        assertEquals("jdbc:tenant-a:default", saved.sourceId());
        assertEquals("jdbc://tenant-a/default/deploy-guide", saved.location());
        assertEquals("v1 body", sourceA.load("deploy-guide").orElseThrow().body());

        // Update in tenant A must not touch tenant B.
        writerA.save(document("deploy-guide", "v2 desc", "v2 body", true));
        SkillDocument updatedA = sourceA.load("deploy-guide").orElseThrow();
        assertAll(
                () -> assertEquals("v2 desc", updatedA.descriptor().description()),
                () -> assertEquals("v2 body", updatedA.body()),
                () -> assertTrue(updatedA.descriptor().disableModelInvocation()),
                () -> assertEquals("B body", sourceB.load("deploy-guide").orElseThrow().body()));

        // Delete in tenant A must leave tenant B intact and report false on repeat delete.
        assertAll(
                () -> assertTrue(writerA.delete("deploy-guide")),
                () -> assertFalse(writerA.delete("deploy-guide")),
                () -> assertTrue(sourceA.load("deploy-guide").isEmpty()),
                () -> assertEquals("B body", sourceB.load("deploy-guide").orElseThrow().body()));
    }

    /** Verifies corrupt rows produce error diagnostics during list without hiding healthy skills. */
    @Test
    void invalidRowProducesDiagnosticWithoutCrashingDiscovery() throws Exception {
        DataSource dataSource = newDataSource();
        JdbcSkillSchema.install(dataSource);

        SkillScope scope = SkillScope.forTenant("tenant-a");
        new JdbcSkillWriter(dataSource, scope).save(document("valid-skill", "Healthy", "OK", false));

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO ja_skill (tenant_id, namespace, name, description, body, "
                                + "disable_model_invocation, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, "tenant-a");
            statement.setString(2, "default");
            statement.setString(3, "INVALID_UPPERCASE");
            statement.setString(4, "Bad row");
            statement.setString(5, "Bad body");
            statement.setBoolean(6, false);
            statement.setTimestamp(7, Timestamp.from(Instant.now()), JdbcSkillSchema.utcCalendar());
            statement.executeUpdate();
        }

        JdbcSkillSource source = new JdbcSkillSource(dataSource, scope);
        List<SkillDiagnostic> diagnostics = new ArrayList<>();
        List<SkillDescriptor> descriptors = source.list(diagnostics);

        assertAll(
                () -> assertEquals(List.of("valid-skill"), descriptors.stream().map(SkillDescriptor::name).toList()),
                () -> assertEquals(1, diagnostics.size()),
                () -> assertEquals("ERROR", diagnostics.getFirst().level()),
                () -> assertTrue(diagnostics.getFirst().message().contains("Invalid JDBC skill row")));
    }

    /** Verifies end-to-end multi-tenant isolation through SkillCatalog and SkillsExtension.scoped. */
    @Test
    void integratesEndToEndWithScopedSkillsExtension() {
        DataSource dataSource = newDataSource();
        JdbcSkillSchema.install(dataSource);

        SkillScope scopeA = SkillScope.forTenant("tenant-a");
        SkillScope scopeB = SkillScope.forTenant("tenant-b");

        JdbcSkillWriter writerA = new JdbcSkillWriter(dataSource, scopeA);
        JdbcSkillWriter writerB = new JdbcSkillWriter(dataSource, scopeB);
        writerA.save(document("common", "A common", "SECRET_A_BODY", false));
        writerA.save(document("alpha-only", "Alpha guide", "ALPHA_ONLY_BODY", false));
        writerB.save(document("common", "B common", "SECRET_B_BODY", false));
        writerB.save(document("beta-only", "Beta guide", "BETA_ONLY_BODY", false));
        writerB.save(document("beta-hidden", "Hidden", "HIDDEN_BODY", true));

        Map<String, SkillCatalog> catalogs = Map.of(
                "tenant-a", new SkillCatalog(new JdbcSkillSource(dataSource, scopeA)),
                "tenant-b", new SkillCatalog(new JdbcSkillSource(dataSource, scopeB)));

        SkillsExtension extension = SkillsExtension.scoped(key -> catalogs.get(key.tenantId()));
        ExtensionSnapshot snapshot = extension.snapshot();
        ContextContributor contributor = snapshot.contextContributors().getFirst();
        AgentTool readTool = snapshot.tools().getFirst();

        SessionKey sessionA = new SessionKey("tenant-a", "user-1", "sess-a");
        SessionKey sessionB = new SessionKey("tenant-b", "user-2", "sess-b");

        List<ContextContribution> contribA = contributor
                .contribute(turnContext(sessionA), CancellationToken.none())
                .toCompletableFuture()
                .join();
        List<ContextContribution> contribB = contributor
                .contribute(turnContext(sessionB), CancellationToken.none())
                .toCompletableFuture()
                .join();

        ToolResult readA = execute(readTool, sessionA, "common");
        ToolResult readB = execute(readTool, sessionB, "common");
        ToolResult crossTenant = execute(readTool, sessionA, "beta-only");
        ToolResult disabledB = execute(readTool, sessionB, "beta-hidden");
        String crossTenantAvailable = crossTenant.text().substring(crossTenant.text().indexOf("Available skills:"));

        assertAll(
                () -> assertTrue(snapshot.promptSections().isEmpty()),
                () -> assertTrue(contribA.getFirst().content().contains("<name>alpha-only</name>")),
                () -> assertFalse(contribA.getFirst().content().contains("beta-only")),
                () -> assertTrue(contribB.getFirst().content().contains("<name>beta-only</name>")),
                () -> assertFalse(contribB.getFirst().content().contains("alpha-only")),
                () -> assertFalse(contribB.getFirst().content().contains("beta-hidden")),
                () -> assertEquals("SECRET_A_BODY", readA.text()),
                () -> assertEquals("SECRET_B_BODY", readB.text()),
                () -> assertTrue(crossTenant.isError()),
                () -> assertFalse(crossTenantAvailable.contains("beta-only")),
                () -> assertFalse(crossTenantAvailable.contains("beta-hidden")),
                () -> assertTrue(crossTenantAvailable.contains("alpha-only")),
                () -> assertTrue(disabledB.isError()),
                () -> assertTrue(disabledB.text().contains("disabled for model invocation")));
    }

    /** Creates an isolated in-memory H2 database that stays open until the JVM exits. */
    private static DataSource newDataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:ja_skill_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        return dataSource;
    }

    /** Wraps a DataSource so every returned connection starts with {@code autoCommit=false}. */
    private static DataSource nonAutoCommitDataSource(DataSource delegate, AtomicInteger commits) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection raw = (Connection) method.invoke(delegate, args);
                        raw.setAutoCommit(false);
                        return wrapConnectionCommits(raw, commits);
                    }
                    return method.invoke(delegate, args);
                });
    }

    /** Counts explicit commits on a wrapped JDBC connection. */
    private static Connection wrapConnectionCommits(Connection raw, AtomicInteger commits) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    if ("commit".equals(method.getName())) {
                        commits.incrementAndGet();
                    }
                    return method.invoke(raw, args);
                });
    }

    /** Fails the first {@code failCount} prepared updates with SQLState {@code 40001}. */
    private static DataSource transientConflictDataSource(
            DataSource delegate, int failCount, AtomicInteger attempts, AtomicInteger rollbacks) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection raw = (Connection) method.invoke(delegate, args);
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (connProxy, connMethod, connArgs) -> {
                                    if ("rollback".equals(connMethod.getName())) {
                                        rollbacks.incrementAndGet();
                                    }
                                    if ("prepareStatement".equals(connMethod.getName())) {
                                        PreparedStatement rawStmt =
                                                (PreparedStatement) connMethod.invoke(raw, connArgs);
                                        return Proxy.newProxyInstance(
                                                PreparedStatement.class.getClassLoader(),
                                                new Class<?>[] {PreparedStatement.class},
                                                (stmtProxy, stmtMethod, stmtArgs) -> {
                                                    if ("executeUpdate".equals(stmtMethod.getName())
                                                            && attempts.incrementAndGet() <= failCount) {
                                                        throw new SQLException("Simulated serialization failure", "40001");
                                                    }
                                                    return stmtMethod.invoke(rawStmt, stmtArgs);
                                                });
                                    }
                                    return connMethod.invoke(raw, connArgs);
                                });
                    }
                    return method.invoke(delegate, args);
                });
    }

    /** Creates one validated skill document fixture. */
    private static SkillDocument document(
            String name, String description, String body, boolean disableModelInvocation) {
        return new SkillDocument(
                new SkillDescriptor(
                        name,
                        description,
                        "input",
                        List.of("ignored"),
                        disableModelInvocation,
                        "input:" + name),
                body);
    }

    /** Executes {@code read_skill} for the given session and skill name. */
    private static ToolResult execute(AgentTool tool, SessionKey sessionKey, String skillName) {
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-" + skillName),
                "call-1",
                "exec-" + skillName,
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
        return tool.execute(
                context,
                JsonObject.builder().put("name", skillName).build(),
                CancellationToken.none(),
                ToolUpdateSink.noop())
                .toCompletableFuture()
                .join();
    }

    /** Builds a minimal valid {@link TurnContext} for dynamic context contributor tests. */
    private static TurnContext turnContext(SessionKey sessionKey) {
        return new TurnContext(
                sessionKey,
                RunKey.of(sessionKey, "run-1"),
                0,
                ModelRef.mock("test-model"),
                ThinkingLevel.OFF,
                Usage.ZERO,
                Usage.ZERO,
                "default",
                null,
                List.of());
    }
}
