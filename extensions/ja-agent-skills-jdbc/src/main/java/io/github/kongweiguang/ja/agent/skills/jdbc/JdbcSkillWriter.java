/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import io.github.kongweiguang.ja.agent.skills.SkillDescriptor;
import io.github.kongweiguang.ja.agent.skills.SkillDocument;
import io.github.kongweiguang.ja.agent.skills.SkillScope;
import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * Administrative writer for inserting, updating, and deleting skills inside one {@link SkillScope}.
 *
 * <p>Kept separate from {@link JdbcSkillSource} so runtime agent execution stays strictly
 * read-only while management endpoints can mutate tenant partitions using standard ANSI SQL.
 *
 * @author kongweiguang
 */
public final class JdbcSkillWriter {
    private static final String UPDATE_SQL = """
            UPDATE ja_skill
            SET description = ?, body = ?, disable_model_invocation = ?, updated_at = ?
            WHERE tenant_id = ? AND namespace = ? AND name = ?
            """;

    private static final String INSERT_SQL = """
            INSERT INTO ja_skill (
                tenant_id, namespace, name, description, body, disable_model_invocation, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String DELETE_SQL = """
            DELETE FROM ja_skill
            WHERE tenant_id = ? AND namespace = ? AND name = ?
            """;

    private final DataSource dataSource;
    private final SkillScope scope;
    private final String sourceId;

    /** Creates a writer bound to {@link SkillScope#DEFAULT}. */
    public JdbcSkillWriter(DataSource dataSource) {
        this(dataSource, SkillScope.DEFAULT);
    }

    /** Creates a writer bound to the given scope; mutations never affect other scopes. */
    public JdbcSkillWriter(DataSource dataSource, SkillScope scope) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.scope = Objects.requireNonNull(scope, "scope");
        this.sourceId = JdbcSkillSource.sourceIdFor(scope);
    }

    /** Returns the scope isolating all mutations performed by this writer. */
    public SkillScope scope() {
        return scope;
    }

    /**
     * Atomically inserts or updates a validated skill document within this writer's scope.
     *
     * <p>Uses standard SQL update-then-insert with a single retry on SQLSTATE class {@code 23}
     * (unique-key race), using a savepoint when supported so PostgreSQL transactions remain usable
     * after a duplicate-key conflict.
     *
     * @param document validated skill document to persist
     * @return the normalized persisted descriptor reflecting the JDBC source id and location
     * @throws SkillSourceException if persistence fails
     */
    public SkillDescriptor save(SkillDocument document) {
        Objects.requireNonNull(document, "document");
        SkillDescriptor input = document.descriptor();
        Timestamp now = Timestamp.from(Instant.now());
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                upsert(connection, input, document.body(), now);
                connection.commit();
            } catch (SQLException | RuntimeException error) {
                rollbackQuietly(connection, error);
                throw error;
            } finally {
                restoreAutoCommitQuietly(connection, originalAutoCommit);
            }
        } catch (SQLException error) {
            throw new SkillSourceException(
                    JdbcSkillSchema.safeSqlMessage("save skill '" + input.name() + "' for " + sourceId, error),
                    error);
        }
        return new SkillDescriptor(
                input.name(),
                input.description(),
                sourceId,
                List.of(),
                input.disableModelInvocation(),
                JdbcSkillSource.location(scope, input.name()));
    }

    /**
     * Deletes one skill by validated name strictly within this writer's scope.
     *
     * @param name validated ASCII lowercase kebab-case skill name
     * @return {@code true} if a row was removed, {@code false} if no matching skill existed
     * @throws SkillSourceException if deletion fails
     */
    public boolean delete(String name) {
        String validName = SkillDescriptor.requireValidName(name);
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(DELETE_SQL)) {
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.namespace());
            statement.setString(3, validName);
            return statement.executeUpdate() > 0;
        } catch (SQLException error) {
            throw new SkillSourceException(
                    JdbcSkillSchema.safeSqlMessage("delete skill '" + validName + "' for " + sourceId, error),
                    error);
        }
    }

    /** Performs portable update-then-insert upsert, retrying update once on integrity conflict. */
    private void upsert(
            Connection connection, SkillDescriptor descriptor, String body, Timestamp now)
            throws SQLException {
        if (executeUpdate(connection, descriptor, body, now) > 0) {
            return;
        }
        boolean useSavepoint = connection.getMetaData().supportsSavepoints();
        Savepoint savepoint = useSavepoint ? connection.setSavepoint("ja_skill_insert") : null;
        try {
            executeInsert(connection, descriptor, body, now);
        } catch (SQLException insertError) {
            if (!isUniqueViolation(insertError)) {
                throw insertError;
            }
            if (savepoint != null) {
                connection.rollback(savepoint);
            }
            if (executeUpdate(connection, descriptor, body, now) == 0) {
                throw new SkillSourceException(
                        "Concurrent modification prevented saving skill '" + descriptor.name()
                                + "' in " + sourceId);
            }
        }
    }

    /** Updates an existing row strictly matching this writer's composite primary key. */
    private int executeUpdate(
            Connection connection, SkillDescriptor descriptor, String body, Timestamp now)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_SQL)) {
            statement.setString(1, descriptor.description());
            statement.setString(2, body);
            statement.setBoolean(3, descriptor.disableModelInvocation());
            statement.setTimestamp(4, now, JdbcSkillSchema.utcCalendar());
            statement.setString(5, scope.tenantId());
            statement.setString(6, scope.namespace());
            statement.setString(7, descriptor.name());
            return statement.executeUpdate();
        }
    }

    /** Inserts a new row into this writer's tenant and namespace partition. */
    private void executeInsert(
            Connection connection, SkillDescriptor descriptor, String body, Timestamp now)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SQL)) {
            statement.setString(1, scope.tenantId());
            statement.setString(2, scope.namespace());
            statement.setString(3, descriptor.name());
            statement.setString(4, descriptor.description());
            statement.setString(5, body);
            statement.setBoolean(6, descriptor.disableModelInvocation());
            statement.setTimestamp(7, now, JdbcSkillSchema.utcCalendar());
            statement.executeUpdate();
        }
    }

    /** Identifies ANSI SQL integrity/unique-key constraint violations across H2, PG, and MySQL. */
    private static boolean isUniqueViolation(SQLException error) {
        String state = error.getSQLState();
        return state != null && state.startsWith("23");
    }

    /** Rolls back without hiding the triggering persistence failure. */
    private static void rollbackQuietly(Connection connection, Throwable primary) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            primary.addSuppressed(rollbackError);
        }
    }

    /** Restores pooled connection auto-commit state cleanly. */
    private static void restoreAutoCommitQuietly(Connection connection, boolean originalAutoCommit) {
        try {
            if (connection.getAutoCommit() != originalAutoCommit) {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ignored) {
            // Connection may already be broken; avoid masking the primary outcome.
        }
    }
}
