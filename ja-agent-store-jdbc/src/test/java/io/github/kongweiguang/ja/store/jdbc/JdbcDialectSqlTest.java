/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies dialect detection, PostgreSQL/MySQL DDL type generation, and H2 compatibility-mode runs.
 *
 * @author kongweiguang
 */
class JdbcDialectSqlTest {
    /** Product-name mapping resolves H2, PostgreSQL, MySQL, and MariaDB while rejecting unknowns. */
    @Test
    void productNameDetectionMapsSupportedDialects() {
        assertEquals(JdbcDialect.H2, JdbcDialect.fromProductName("H2"));
        assertEquals(JdbcDialect.H2, JdbcDialect.fromProductName("h2"));
        assertEquals(JdbcDialect.POSTGRESQL, JdbcDialect.fromProductName("PostgreSQL"));
        assertEquals(JdbcDialect.MYSQL, JdbcDialect.fromProductName("MySQL"));
        assertEquals(JdbcDialect.MYSQL, JdbcDialect.fromProductName("MariaDB"));
        assertThrows(
                SessionStorageException.class,
                () -> JdbcDialect.fromProductName("Oracle"));
    }

    /** PostgreSQL DDL uses TEXT for every large JSON column and BYTEA for binary attachments. */
    @Test
    void postgresDdlUsesTextAndBytea() {
        String entry = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.ENTRY_TABLE);
        String run = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.RUN_TABLE);
        String batch = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.APPROVAL_BATCH_TABLE);
        String request = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.APPROVAL_REQUEST_TABLE);
        String attachment = JdbcSessionSchema.createTableSql(
                JdbcDialect.POSTGRESQL, false, JdbcSessionSchema.ATTACHMENT_TABLE);

        assertTrue(entry.contains("payload_json TEXT NOT NULL"));
        assertTrue(run.contains("usage_json TEXT NOT NULL"));
        assertTrue(batch.contains("frozen_batch_json TEXT NOT NULL"));
        assertTrue(batch.contains("continuation_json TEXT NOT NULL"));
        assertTrue(request.contains("argument_summary_json TEXT NOT NULL"));
        assertTrue(attachment.contains("content_data BYTEA NOT NULL"));
        assertFalse(entry.contains("LONGTEXT"));
        assertFalse(attachment.contains("LONGBLOB"));
    }

    /** MySQL DDL uses LONGTEXT and LONGBLOB so large checkpoints and attachments survive storage. */
    @Test
    void mysqlDdlUsesLongtextAndLongblob() {
        String session = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.SESSION_TABLE);
        String entry = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.ENTRY_TABLE);
        String run = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.RUN_TABLE);
        String batch = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.APPROVAL_BATCH_TABLE);
        String request = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.APPROVAL_REQUEST_TABLE);
        String attachment = JdbcSessionSchema.createTableSql(
                JdbcDialect.MYSQL, false, JdbcSessionSchema.ATTACHMENT_TABLE);

        assertTrue(session.contains("metadata_json TEXT NOT NULL"));
        assertTrue(entry.contains("payload_json LONGTEXT NOT NULL"));
        assertTrue(run.contains("usage_json LONGTEXT NOT NULL"));
        assertTrue(batch.contains("frozen_batch_json LONGTEXT NOT NULL"));
        assertTrue(batch.contains("continuation_json LONGTEXT NOT NULL"));
        assertTrue(request.contains("argument_summary_json LONGTEXT NOT NULL"));
        assertTrue(attachment.contains("content_data LONGBLOB NOT NULL"));
        assertTrue(session.contains("DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin"));
        assertFalse(session.contains("COLLATE=utf8mb4_bin"));
        assertFalse(attachment.contains("BYTEA"));
        assertFalse(entry.contains("payload_json TEXT NOT NULL"));
    }

    /** H2 default uses BLOB while H2 PostgreSQL mode uses the accepted binary large object spelling. */
    @Test
    void h2BinaryDdlAdaptsToPostgresCompatibilityMode() throws SQLException {
        String defaultDdl = JdbcSessionSchema.createTableSql(
                JdbcDialect.H2, false, JdbcSessionSchema.ATTACHMENT_TABLE);
        String postgresModeDdl = JdbcSessionSchema.createTableSql(
                JdbcDialect.H2, true, JdbcSessionSchema.ATTACHMENT_TABLE);
        assertTrue(defaultDdl.contains("content_data BLOB NOT NULL"));
        assertTrue(postgresModeDdl.contains("content_data BINARY LARGE OBJECT NOT NULL"));

        JdbcDataSource defaultSource = JdbcTestSupport.dataSource("");
        try (Connection connection = defaultSource.getConnection()) {
            assertEquals(JdbcDialect.H2, JdbcDialect.detect(connection));
            assertFalse(JdbcDialect.h2PostgresMode(connection));
        }
        JdbcDataSource pgSource = JdbcTestSupport.dataSource(";MODE=PostgreSQL");
        try (Connection connection = pgSource.getConnection()) {
            assertEquals(JdbcDialect.H2, JdbcDialect.detect(connection));
            assertTrue(JdbcDialect.h2PostgresMode(connection));
        }
        JdbcDataSource mysqlSource = JdbcTestSupport.dataSource(";MODE=MySQL");
        try (Connection connection = mysqlSource.getConnection()) {
            assertEquals(JdbcDialect.H2, JdbcDialect.detect(connection));
            assertFalse(JdbcDialect.h2PostgresMode(connection));
        }
    }

    /** Both H2 PostgreSQL and H2 MySQL compatibility modes install, verify, and store large payloads. */
    @ParameterizedTest
    @ValueSource(strings = {
        ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE",
        ";MODE=MySQL",
        ";MODE=MySQL;DATABASE_TO_LOWER=TRUE"
    })
    void h2CompatibilityModesInstallVerifyAndRoundTripLargeAttachment(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        assertTrue(JdbcSessionSchema.verify(dataSource));
        JdbcSessionSchema.install(dataSource);
        assertTrue(JdbcSessionSchema.verify(dataSource));
        SessionKey key = new SessionKey("tenant-a", "user-a", "dialect-roundtrip");
        store.createSession(key, "dialect", Map.of());
        byte[] bytes = JdbcApprovalTestFixtures.bytes(70_000, 11);
        StoredAttachment attachment =
                JdbcApprovalTestFixtures.imageAttachment("dialect-att", bytes);
        store.appendBatch(
                key,
                0L,
                null,
                new EntryBatch(
                        List.of(JdbcApprovalTestFixtures.messageEntry(
                                "entry-dialect",
                                key,
                                null,
                                1,
                                "dialect payload",
                                JdbcApprovalTestFixtures.T0)),
                        List.of(attachment)));

        StoredAttachment loaded = store.findAttachment(key, "dialect-att").orElseThrow();
        assertEquals(attachment.reference(), loaded.reference());
        assertArrayEquals(bytes, loaded.content());
    }
}
