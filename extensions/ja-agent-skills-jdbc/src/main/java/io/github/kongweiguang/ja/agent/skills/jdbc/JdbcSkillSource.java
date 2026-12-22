/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import io.github.kongweiguang.ja.agent.skills.SkillDescriptor;
import io.github.kongweiguang.ja.agent.skills.SkillDiagnostic;
import io.github.kongweiguang.ja.agent.skills.SkillDocument;
import io.github.kongweiguang.ja.agent.skills.SkillScope;
import io.github.kongweiguang.ja.agent.skills.SkillSource;
import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import io.github.kongweiguang.ja.agent.skills.SkillValidationException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Read-only {@link SkillSource} backed by a single tenant- and namespace-scoped partition of
 * {@code ja_skill}.
 *
 * <p>Directory listing queries only metadata columns so large Markdown bodies never enter heap
 * memory until {@link #load(String)} is explicitly requested. Write operations are intentionally
 * separated into {@link JdbcSkillWriter}.
 *
 * @author kongweiguang
 */
public final class JdbcSkillSource implements SkillSource {
    /** Bounded query timeout in seconds applied to read-only skill queries. */
    static final int QUERY_TIMEOUT_SECONDS = 15;

    private static final String LIST_SQL = """
            SELECT name, description, disable_model_invocation
            FROM ja_skill
            WHERE tenant_id = ? AND namespace = ?
            ORDER BY name
            """;

    private static final String LOAD_SQL = """
            SELECT name, description, body, disable_model_invocation
            FROM ja_skill
            WHERE tenant_id = ? AND namespace = ? AND name = ?
            """;

    private final DataSource dataSource;
    private final SkillScope scope;
    private final int priority;
    private final String sourceId;

    /** Creates a zero-priority source bound to {@link SkillScope#DEFAULT}. */
    public JdbcSkillSource(DataSource dataSource) {
        this(dataSource, SkillScope.DEFAULT, 0);
    }

    /** Creates a zero-priority source bound to the given scope. */
    public JdbcSkillSource(DataSource dataSource, SkillScope scope) {
        this(dataSource, scope, 0);
    }

    /** Creates a source bound to the given scope and collision-resolution priority. */
    public JdbcSkillSource(DataSource dataSource, SkillScope scope, int priority) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.priority = priority;
        this.sourceId = sourceIdFor(scope);
    }

    /** Returns the scope isolating all queries made by this source. */
    public SkillScope scope() {
        return scope;
    }

    /** Returns the stable scope-qualified source identity used in descriptors and diagnostics. */
    @Override
    public String sourceId() {
        return sourceId;
    }

    /** Returns the configured collision priority. */
    @Override
    public int priority() {
        return priority;
    }

    /**
     * Lists metadata columns only for this source's scope, converting invalid database rows into
     * error diagnostics rather than crashing sibling skill discovery.
     */
    @Override
    public List<SkillDescriptor> list(List<SkillDiagnostic> diagnostics) {
        Objects.requireNonNull(diagnostics, "diagnostics");
        List<SkillDescriptor> result = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LIST_SQL)) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.namespace());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("name");
                    String description = rows.getString("description");
                    boolean disableModelInvocation = rows.getBoolean("disable_model_invocation");
                    try {
                        result.add(new SkillDescriptor(
                                name,
                                description,
                                sourceId,
                                List.of(),
                                disableModelInvocation,
                                location(scope, name)));
                    } catch (SkillValidationException error) {
                        String rowLabel = name == null || name.isBlank() ? "<blank>" : name;
                        diagnostics.add(SkillDiagnostic.error(
                                sourceId,
                                location(scope, rowLabel),
                                "Invalid JDBC skill row: " + error.getMessage()));
                    }
                }
            }
            return List.copyOf(result);
        } catch (SQLException error) {
            throw new SkillSourceException(
                    JdbcSkillSchema.safeSqlMessage("list skills for " + sourceId, error), error);
        }
    }

    /** Loads one full skill document strictly within this source's tenant and namespace scope. */
    @Override
    public Optional<SkillDocument> load(String name) {
        String validName = SkillDescriptor.requireValidName(name);
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LOAD_SQL)) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.namespace());
            statement.setString(3, validName);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                String rowName = rows.getString("name");
                String description = rows.getString("description");
                String body = rows.getString("body");
                boolean disableModelInvocation = rows.getBoolean("disable_model_invocation");
                try {
                    SkillDescriptor descriptor = new SkillDescriptor(
                            rowName,
                            description,
                            sourceId,
                            List.of(),
                            disableModelInvocation,
                            location(scope, rowName));
                    return Optional.of(new SkillDocument(descriptor, body));
                } catch (SkillValidationException error) {
                    throw new SkillSourceException(
                            "Invalid JDBC skill row '" + validName + "' in " + sourceId + ": "
                                    + error.getMessage(),
                            error);
                }
            }
        } catch (SQLException error) {
            throw new SkillSourceException(
                    JdbcSkillSchema.safeSqlMessage("load skill '" + validName + "' for " + sourceId, error),
                    error);
        }
    }

    /** Builds the deterministic source identity shared with {@link JdbcSkillWriter}. */
    static String sourceIdFor(SkillScope scope) {
        return "jdbc:" + scope.tenantId() + ":" + scope.namespace();
    }

    /** Builds the deterministic resource location string for a scoped skill row. */
    static String location(SkillScope scope, String name) {
        return "jdbc://" + scope.tenantId() + "/" + scope.namespace() + "/" + name;
    }
}
