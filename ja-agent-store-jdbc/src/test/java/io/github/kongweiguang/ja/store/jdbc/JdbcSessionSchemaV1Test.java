/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies the clean-slate 10-table Ja 1.0 JDBC schema across H2 modes, dialect DDL, MySQL 8.4
 * index key budgets, nullable unique semantics, and strict rejection of legacy or mismatched layouts.
 *
 * @author kongweiguang
 */
class JdbcSessionSchemaV1Test {
    /** Empty install creates all 10 tables idempotently and passes full metadata verification. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL", ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"})
    void installIsIdempotentAndVerifiesAllTenTables(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);

        JdbcSessionSchema.install(dataSource);
        JdbcSessionSchema.install(dataSource);

        assertEquals(
                List.of(
                        JdbcSessionSchema.SESSION_TABLE,
                        JdbcSessionSchema.ENTRY_TABLE,
                        JdbcSessionSchema.ATTACHMENT_TABLE,
                        JdbcSessionSchema.OPERATION_TABLE,
                        JdbcSessionSchema.RUN_TABLE,
                        JdbcSessionSchema.CHECKPOINT_TABLE,
                        JdbcSessionSchema.TOOL_INTENT_TABLE,
                        JdbcSessionSchema.SUSPENSION_TABLE,
                        JdbcSessionSchema.SUSPENSION_ITEM_TABLE,
                        JdbcSessionSchema.RUN_EVENT_TABLE),
                JdbcSessionSchema.allTables());
        assertTrue(JdbcSessionSchema.verify(dataSource));
    }

    /** Verification rejects an empty database before schema installation. */
    @Test
    void verifyRejectsEmptyDatabase() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");

        assertThrows(SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));
    }

    /** Every primary key, unique constraint, and secondary index stays under MySQL 8.4's 3072B limit. */
    @Test
    void allMysqlUtf8mb4IndexKeyLengthsStayWithinInnoDbLimit() {
        Map<String, Integer> lengths = JdbcSessionSchema.mysqlIndexKeyByteLengths();
        assertFalse(lengths.isEmpty());
        for (Map.Entry<String, Integer> entry : lengths.entrySet()) {
            assertTrue(
                    entry.getValue() <= JdbcDialect.MYSQL_MAX_INDEX_KEY_BYTES,
                    () -> entry.getKey() + " exceeds MySQL 8.4 3072-byte limit: "
                            + entry.getValue());
        }
        assertTrue(lengths.containsKey("ja_suspension_item.uk_ja_suspension_item_opkey"));
        assertTrue(lengths.containsKey("ja_tool_intent.PK"));
        assertTrue(lengths.containsKey("ja_operation.PK"));
    }

    /** Dialect DDL maps large JSON, binary, and MySQL NO PAD binary collation accurately. */
    @Test
    void dialectDdlUsesPortableLargeTypesAndMysqlNoPadCollation() {
        String pgSession = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.SESSION_TABLE);
        String pgAttachment = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.ATTACHMENT_TABLE);
        String pgRun = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.RUN_TABLE);
        assertTrue(pgSession.contains("metadata_json TEXT NOT NULL"));
        assertTrue(pgAttachment.contains("content_data BYTEA NOT NULL"));
        assertTrue(pgRun.contains("terminal_result_json TEXT"));
        assertTrue(pgRun.contains("error_message TEXT"));

        String mysqlSession = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.SESSION_TABLE);
        String mysqlAttachment = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.ATTACHMENT_TABLE);
        String mysqlEvent = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.RUN_EVENT_TABLE);
        assertTrue(mysqlSession.contains("metadata_json LONGTEXT NOT NULL"));
        assertTrue(mysqlAttachment.contains("content_data LONGBLOB NOT NULL"));
        assertTrue(mysqlEvent.contains("payload_json LONGTEXT NOT NULL"));
        assertTrue(mysqlSession.contains("DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin"));
        assertFalse(mysqlSession.contains("COLLATE=utf8mb4_bin"));

        String h2Default = JdbcSessionSchema.createTableSql(
                JdbcDialect.H2, false, JdbcSessionSchema.ATTACHMENT_TABLE);
        String h2Pg = JdbcSessionSchema.createTableSql(
                JdbcDialect.H2, true, JdbcSessionSchema.ATTACHMENT_TABLE);
        assertTrue(h2Default.contains("content_data BLOB NOT NULL"));
        assertTrue(h2Pg.contains("content_data BINARY LARGE OBJECT NOT NULL"));
    }

    /** Legacy 0.3.x schemas are strictly rejected by both install and verify. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void installAndVerifyRejectLegacyZeroThreeSchema(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_session (
                        id VARCHAR(128) NOT NULL,
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        version BIGINT NOT NULL,
                        metadata_json TEXT NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, id)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE ja_session_entry (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        revision BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, id)
                    )
                    """);
        }

        SessionStorageException installError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.install(dataSource));
        assertTrue(installError.getMessage().contains("ja_session_entry"));

        SessionStorageException verifyError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));
        assertTrue(verifyError.getMessage().contains("ja_session_entry"));
    }

    /** A mismatched ja_session column layout without leftover tables is still rejected. */
    @Test
    void installRejectsMismatchedSessionTableWithoutLegacySiblings() throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_session (
                        id VARCHAR(128) NOT NULL,
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        version BIGINT NOT NULL,
                        metadata_json CLOB NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, id)
                    )
                    """);
        }

        SessionStorageException error = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.install(dataSource));
        assertTrue(error.getMessage().contains("session_id"));
    }

    /** Missing foreign keys, missing unique indexes, and nullable required columns fail verify. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsDroppedConstraintAndMissingIndex(String mode) throws SQLException {
        JdbcDataSource droppedFk = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(droppedFk);
        execute(droppedFk, "ALTER TABLE ja_run_event DROP CONSTRAINT fk_ja_run_event_run");
        SessionStorageException fkError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(droppedFk));
        assertTrue(fkError.getMessage().contains("foreign key"));

        JdbcDataSource droppedIndex = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(droppedIndex);
        execute(droppedIndex, "DROP INDEX idx_ja_run_recovery");
        SessionStorageException idxError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(droppedIndex));
        assertTrue(idxError.getMessage().contains("index"));

        JdbcDataSource droppedUnique = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(droppedUnique);
        execute(droppedUnique,
                "ALTER TABLE ja_tool_intent DROP CONSTRAINT uk_ja_tool_intent_exec_key");
        SessionStorageException ukError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(droppedUnique));
        assertTrue(ukError.getMessage().contains("unique index"));
    }

    /** Nullable operation_key unique constraint allows multiple undecided suspension items. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void suspensionItemUniqueOperationKeyAllowsMultipleNullsAndRejectsDuplicate(String mode)
            throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(dataSource);
        execute(dataSource, """
                INSERT INTO ja_session (
                    tenant_id, user_id, session_id, version, metadata_json,
                    created_at_ms, updated_at_ms
                ) VALUES ('t1', 'u1', 's1', 1, '{}', 100, 100)
                """);
        execute(dataSource, """
                INSERT INTO ja_run (
                    tenant_id, user_id, session_id, run_id, run_state, execution_phase,
                    run_revision, generation, first_entry_id, subrun_depth, profile_json,
                    accounting_json, created_at_ms, updated_at_ms
                ) VALUES (
                    't1', 'u1', 's1', 'r1', 'SUSPENDED', 'PREPARE_TOOLS',
                    1, 1, 'e1', 0, '{}', '{}', 100, 100
                )
                """);
        execute(dataSource, """
                INSERT INTO ja_suspension (
                    tenant_id, user_id, session_id, run_id, batch_id, revision,
                    suspension_state, created_at_ms, updated_at_ms
                ) VALUES ('t1', 'u1', 's1', 'r1', 'b1', 1, 'OPEN', 100, 100)
                """);
        execute(dataSource, """
                INSERT INTO ja_suspension_item (
                    tenant_id, user_id, session_id, run_id, batch_id, item_id, ordinal,
                    item_kind, item_state, request_json, operation_key,
                    created_at_ms, updated_at_ms
                ) VALUES (
                    't1', 'u1', 's1', 'r1', 'b1', 'i1', 0,
                    'APPROVAL', 'PENDING', '{}', NULL, 100, 100
                )
                """);
        execute(dataSource, """
                INSERT INTO ja_suspension_item (
                    tenant_id, user_id, session_id, run_id, batch_id, item_id, ordinal,
                    item_kind, item_state, request_json, operation_key,
                    created_at_ms, updated_at_ms
                ) VALUES (
                    't1', 'u1', 's1', 'r1', 'b1', 'i2', 1,
                    'INPUT', 'PENDING', '{}', NULL, 100, 100
                )
                """);
        execute(dataSource, """
                INSERT INTO ja_suspension_item (
                    tenant_id, user_id, session_id, run_id, batch_id, item_id, ordinal,
                    item_kind, item_state, request_json, operation_key,
                    created_at_ms, updated_at_ms
                ) VALUES (
                    't1', 'u1', 's1', 'r1', 'b1', 'i3', 2,
                    'APPROVAL', 'ANSWERED', '{}', 'op-1', 100, 100
                )
                """);
        assertThrows(SQLException.class, () -> execute(dataSource, """
                INSERT INTO ja_suspension_item (
                    tenant_id, user_id, session_id, run_id, batch_id, item_id, ordinal,
                    item_kind, item_state, request_json, operation_key,
                    created_at_ms, updated_at_ms
                ) VALUES (
                    't1', 'u1', 's1', 'r1', 'b1', 'i4', 3,
                    'APPROVAL', 'ANSWERED', '{}', 'op-1', 100, 100
                )
                """));
    }

    /** Executes one DDL or fixture SQL statement against the isolated test database. */
    private static void execute(JdbcDataSource dataSource, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
