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
import java.util.Locale;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * Administrative writer for inserting, updating, and deleting skills inside one {@link SkillScope}.
 *
 * <p>Kept separate from {@link JdbcSkillSource} so runtime agent execution stays strictly
 * read-only while management endpoints mutate tenant partitions inside explicit transactions using
 * dialect-native atomic upserts with bounded transient deadlock/serialization retries.
 *
 * @author kongweiguang
 */
public final class JdbcSkillWriter {
    private static final int MAX_SAVE_ATTEMPTS = 3;
    private static final int MYSQL_DUPLICATE_KEY_ERROR = 1062;
    private static final int MYSQL_DEADLOCK_ERROR = 1213;

    private static final String POSTGRES_UPSERT_SQL = """
            INSERT INTO ja_skill (
                tenant_id, namespace, name, description, body, disable_model_invocation, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id, namespace, name) DO UPDATE SET
                description = EXCLUDED.description,
                body = EXCLUDED.body,
                disable_model_invocation = EXCLUDED.disable_model_invocation,
                updated_at = EXCLUDED.updated_at
            """;

    private static final String MYSQL_UPSERT_SQL = """
            INSERT INTO ja_skill (
                tenant_id, namespace, name, description, body, disable_model_invocation, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                description = VALUES(description),
                body = VALUES(body),
                disable_model_invocation = VALUES(disable_model_invocation),
                updated_at = VALUES(updated_at)
            """;

    private static final String H2_UPSERT_SQL = """
            MERGE INTO ja_skill (
                tenant_id, namespace, name, description, body, disable_model_invocation, updated_at
            ) KEY (tenant_id, namespace, name) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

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
     * <p>Uses dialect-native atomic upserts for PostgreSQL, MySQL/MariaDB, and H2, falling back to
     * savepoint-protected update-then-insert on other dialects only for genuine unique violations.
     * Retries up to {@value #MAX_SAVE_ATTEMPTS} times on transient serialization or deadlock errors.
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
                for (int attempt = 1; attempt <= MAX_SAVE_ATTEMPTS; attempt++) {
                    try {
                        upsert(connection, input, document.body(), now);
                        connection.commit();
                        return savedDescriptor(input);
                    } catch (SQLException error) {
                        JdbcSkillSchema.rollbackQuietly(connection, error);
                        if (attempt < MAX_SAVE_ATTEMPTS && isTransientConflict(error)) {
                            continue;
                        }
                        throw error;
                    } catch (RuntimeException error) {
                        JdbcSkillSchema.rollbackQuietly(connection, error);
                        throw error;
                    }
                }
            } finally {
                JdbcSkillSchema.restoreAutoCommitQuietly(connection, originalAutoCommit);
            }
        } catch (SQLException error) {
            throw new SkillSourceException(
                    JdbcSkillSchema.safeSqlMessage("save skill '" + input.name() + "' for " + sourceId, error),
                    error);
        }
        throw new IllegalStateException("Unreachable save retry exit for skill '" + input.name() + "'");
    }

    /**
     * Deletes one skill by validated name strictly within this writer's scope inside an explicit
     * transaction boundary so pooled non-autoCommit connections always commit or roll back cleanly.
     *
     * @param name validated ASCII lowercase kebab-case skill name
     * @return {@code true} if a row was removed, {@code false} if no matching skill existed
     * @throws SkillSourceException if deletion fails
     */
    public boolean delete(String name) {
        String validName = SkillDescriptor.requireValidName(name);
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(DELETE_SQL)) {
                statement.setString(1, scope.tenantId());
                statement.setString(2, scope.namespace());
                statement.setString(3, validName);
                boolean deleted = statement.executeUpdate() > 0;
                connection.commit();
                return deleted;
            } catch (SQLException | RuntimeException error) {
                JdbcSkillSchema.rollbackQuietly(connection, error);
                throw error;
            } finally {
                JdbcSkillSchema.restoreAutoCommitQuietly(connection, originalAutoCommit);
            }
        } catch (SQLException error) {
            throw new SkillSourceException(
                    JdbcSkillSchema.safeSqlMessage("delete skill '" + validName + "' for " + sourceId, error),
                    error);
        }
    }

    /** Builds the normalized descriptor returned after a committed save. */
    private SkillDescriptor savedDescriptor(SkillDescriptor input) {
        return new SkillDescriptor(
                input.name(),
                input.description(),
                sourceId,
                List.of(),
                input.disableModelInvocation(),
                JdbcSkillSource.location(scope, input.name()));
    }

    /** Dispatches to a dialect-native atomic upsert or the savepoint-protected fallback. */
    private void upsert(
            Connection connection, SkillDescriptor descriptor, String body, Timestamp now)
            throws SQLException {
        String upsertSql = nativeUpsertSql(connection.getMetaData().getDatabaseProductName());
        if (upsertSql != null) {
            executeInsertStyle(connection, upsertSql, descriptor, body, now);
            return;
        }
        fallbackUpsert(connection, descriptor, body, now);
    }

    /** Selects the native atomic upsert statement for supported dialects, or {@code null}. */
    static String nativeUpsertSql(String productName) {
        String normalized = productName == null ? "" : productName.toLowerCase(Locale.ROOT);
        if (normalized.contains("postgres")) {
            return POSTGRES_UPSERT_SQL;
        }
        if (JdbcSkillSchema.isMysqlFamily(productName)) {
            return MYSQL_UPSERT_SQL;
        }
        if (normalized.contains("h2")) {
            return H2_UPSERT_SQL;
        }
        return null;
    }

    /** Performs update-then-insert fallback retrying update once only on genuine unique conflicts. */
    private void fallbackUpsert(
            Connection connection, SkillDescriptor descriptor, String body, Timestamp now)
            throws SQLException {
        if (executeUpdate(connection, descriptor, body, now) > 0) {
            return;
        }
        boolean useSavepoint = connection.getMetaData().supportsSavepoints();
        Savepoint savepoint = useSavepoint ? connection.setSavepoint("ja_skill_insert") : null;
        try {
            executeInsertStyle(connection, INSERT_SQL, descriptor, body, now);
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

    /** Binds and executes an insert-ordered statement ({@code INSERT}, {@code ON CONFLICT}, or {@code MERGE}). */
    private void executeInsertStyle(
            Connection connection, String sql, SkillDescriptor descriptor, String body, Timestamp now)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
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

    /** Identifies only genuine unique-key violations without swallowing FK or CHECK failures. */
    static boolean isUniqueViolation(SQLException error) {
        String state = error.getSQLState();
        return "23505".equals(state) || error.getErrorCode() == MYSQL_DUPLICATE_KEY_ERROR;
    }

    /** Identifies retryable serialization failures and deadlocks across PostgreSQL, MySQL, and H2. */
    static boolean isTransientConflict(SQLException error) {
        String state = error.getSQLState();
        return "40001".equals(state)
                || "40P01".equals(state)
                || error.getErrorCode() == MYSQL_DEADLOCK_ERROR;
    }
}
