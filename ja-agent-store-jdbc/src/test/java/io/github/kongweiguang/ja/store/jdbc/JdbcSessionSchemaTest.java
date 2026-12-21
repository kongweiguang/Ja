/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies idempotent schema installation and validation in both supported H2 compatibility modes.
 *
 * @author kongweiguang
 */
class JdbcSessionSchemaTest {
    /** Repeated installation must not duplicate tables, constraints, or indexes. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void installIsIdempotentAndVerifyAcceptsCompleteSchema(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);

        JdbcSessionSchema.install(dataSource);
        JdbcSessionSchema.install(dataSource);

        assertTrue(JdbcSessionSchema.verify(dataSource));
    }

    /** Verification reports an absent schema as a storage failure rather than a false positive. */
    @Test
    void verifyRejectsMissingSchema() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");

        assertThrows(SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));
    }

    /** Legacy single-column primary keys must be rejected even when every column is present. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsLegacySingleColumnPrimaryKeys(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        createLegacySingleColumnPrimaryKeySchema(dataSource);

        SessionStorageException error = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));

        assertTrue(error.getMessage().contains("primary key"));
    }

    /** Missing or partial composite session foreign keys must reject schema verification. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsMissingCompositeForeignKeys(String mode) throws SQLException {
        JdbcDataSource entryMissing = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(entryMissing);
        dropConstraint(entryMissing, "ja_session_entry", "fk_ja_session_entry_session");
        SessionStorageException entryError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(entryMissing));
        assertTrue(entryError.getMessage().contains("foreign key"));

        JdbcDataSource operationMissing = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(operationMissing);
        dropConstraint(operationMissing, "ja_session_operation", "fk_ja_session_operation_session");
        SessionStorageException operationError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(operationMissing));
        assertTrue(operationError.getMessage().contains("foreign key"));

        JdbcDataSource partial = JdbcTestSupport.dataSource(mode);
        createPartialForeignKeySchema(partial);
        SessionStorageException partialError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(partial));
        assertTrue(partialError.getMessage().contains("foreign key"));
    }

    /** Drops one named constraint from an installed test schema. */
    private static void dropConstraint(
            JdbcDataSource dataSource, String table, String constraint) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + table + " DROP CONSTRAINT " + constraint);
        }
    }

    /** Creates legacy tables with complete columns, indexes, and FKs but single-column primary keys. */
    private static void createLegacySingleColumnPrimaryKeySchema(JdbcDataSource dataSource)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_session (
                        id VARCHAR(128) NOT NULL PRIMARY KEY,
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        version BIGINT NOT NULL,
                        tip_entry_id VARCHAR(128),
                        title VARCHAR(255),
                        metadata_json TEXT NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        CONSTRAINT uq_ja_session_partition UNIQUE (tenant_id, user_id, id)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE ja_session_entry (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        id VARCHAR(128) NOT NULL PRIMARY KEY,
                        session_id VARCHAR(128) NOT NULL,
                        parent_id VARCHAR(128),
                        revision BIGINT NOT NULL,
                        entry_type VARCHAR(64) NOT NULL,
                        payload_json TEXT NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        CONSTRAINT uq_ja_session_entry_revision
                            UNIQUE (tenant_id, user_id, session_id, revision),
                        CONSTRAINT fk_ja_session_entry_session
                            FOREIGN KEY (tenant_id, user_id, session_id)
                            REFERENCES ja_session (tenant_id, user_id, id) ON DELETE CASCADE
                    )
                    """);
            statement.execute("""
                    CREATE TABLE ja_session_operation (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        operation_key VARCHAR(256) NOT NULL PRIMARY KEY,
                        run_id VARCHAR(128) NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        CONSTRAINT fk_ja_session_operation_session
                            FOREIGN KEY (tenant_id, user_id, session_id)
                            REFERENCES ja_session (tenant_id, user_id, id) ON DELETE CASCADE
                    )
                    """);
            statement.execute("CREATE INDEX idx_ja_session_tenant_user_updated "
                    + "ON ja_session (tenant_id, user_id, updated_at_ms)");
            statement.execute("CREATE INDEX idx_ja_session_entry_session_parent "
                    + "ON ja_session_entry (tenant_id, user_id, session_id, parent_id)");
        }
    }

    /** Creates tables with correct primary keys but single-column session foreign keys. */
    private static void createPartialForeignKeySchema(JdbcDataSource dataSource)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_session (
                        id VARCHAR(128) NOT NULL,
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        version BIGINT NOT NULL,
                        tip_entry_id VARCHAR(128),
                        title VARCHAR(255),
                        metadata_json TEXT NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, id),
                        CONSTRAINT uq_ja_session_id UNIQUE (id)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE ja_session_entry (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        parent_id VARCHAR(128),
                        revision BIGINT NOT NULL,
                        entry_type VARCHAR(64) NOT NULL,
                        payload_json TEXT NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, id),
                        CONSTRAINT uq_ja_session_entry_revision
                            UNIQUE (tenant_id, user_id, session_id, revision),
                        CONSTRAINT fk_ja_session_entry_session
                            FOREIGN KEY (session_id) REFERENCES ja_session (id) ON DELETE CASCADE
                    )
                    """);
            statement.execute("""
                    CREATE TABLE ja_session_operation (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        operation_key VARCHAR(256) NOT NULL,
                        run_id VARCHAR(128) NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, operation_key),
                        CONSTRAINT fk_ja_session_operation_session
                            FOREIGN KEY (session_id) REFERENCES ja_session (id) ON DELETE CASCADE
                    )
                    """);
            statement.execute("CREATE INDEX idx_ja_session_tenant_user_updated "
                    + "ON ja_session (tenant_id, user_id, updated_at_ms)");
            statement.execute("CREATE INDEX idx_ja_session_entry_session_parent "
                    + "ON ja_session_entry (tenant_id, user_id, session_id, parent_id)");
        }
    }
}
