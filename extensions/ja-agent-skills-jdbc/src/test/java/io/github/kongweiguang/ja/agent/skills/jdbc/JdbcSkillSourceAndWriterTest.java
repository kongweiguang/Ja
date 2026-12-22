/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    /** Verifies schema installation is idempotent when invoked repeatedly. */
    @Test
    void schemaInstallIsIdempotent() {
        DataSource dataSource = newDataSource();

        JdbcSkillSchema.install(dataSource);
        JdbcSkillSchema.install(dataSource);

        JdbcSkillSource source = new JdbcSkillSource(dataSource);
        assertTrue(source.list(new ArrayList<>()).isEmpty());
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
