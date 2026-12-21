/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;

/**
 * Focused database fixtures and physical-schema assertions shared by the external JDBC IT class.
 *
 * @author kongweiguang
 */
final class ExternalJdbcDatabaseSupport {
    private static final List<String> TABLES_IN_DROP_ORDER = List.of(
            JdbcSessionSchema.ATTACHMENT_TABLE,
            JdbcSessionSchema.APPROVAL_REQUEST_TABLE,
            JdbcSessionSchema.APPROVAL_BATCH_TABLE,
            JdbcSessionSchema.RUN_TABLE,
            JdbcSessionSchema.OPERATION_TABLE,
            JdbcSessionSchema.ENTRY_TABLE,
            JdbcSessionSchema.SESSION_TABLE);

    private ExternalJdbcDatabaseSupport() {
    }

    /** Starts, renews, finishes, and idempotently retries one owned run at the supplied time. */
    static String finishOwnedRun(
            JdbcSessionStore store, SessionKey key, String runId, Instant createdAt) {
        SessionSnapshot before = store.findSession(key).orElseThrow();
        String entryId = "entry-" + runId;
        var initialEntry = JdbcTestSupport.entry(
                key.sessionId(), entryId, before.tipEntryId(), before.version() + 1);
        StoredRun initialRun = new StoredRun(
                key,
                runId,
                RunState.ACCEPTED,
                0L,
                entryId,
                null,
                0,
                Usage.ZERO,
                Duration.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                createdAt,
                createdAt,
                null);
        String operationKey = "operation-" + runId;
        String ownerId = "owner-" + runId;
        Instant initialLease = Instant.now().plusSeconds(60);
        var started = store.startRunOwned(
                key,
                before.version(),
                before.tipEntryId(),
                EntryBatch.single(initialEntry),
                initialRun,
                operationKey,
                ownerId,
                initialLease);
        assertFalse(started.existingOperation());
        RunOwnership ownership = Objects.requireNonNull(started.executionOwnership());

        var retry = store.startRunOwned(
                key,
                before.version(),
                before.tipEntryId(),
                EntryBatch.single(initialEntry),
                initialRun,
                operationKey,
                ownerId,
                initialLease);
        assertTrue(retry.existingOperation());
        Instant renewedLease = Instant.now().plusSeconds(3_600);
        assertTrue(store.renewRunExecutionLease(
                key, runId, ownerId, ownership.executionGeneration(), renewedLease));

        Instant terminalAt = Instant.now();
        StoredRun terminalRun = new StoredRun(
                key,
                runId,
                RunState.COMPLETED,
                1L,
                entryId,
                null,
                0,
                Usage.ZERO,
                Duration.ofMillis(25),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                createdAt,
                terminalAt,
                terminalAt,
                ownerId,
                ownership.executionGeneration(),
                renewedLease);
        store.finishRunOwned(
                key,
                started.snapshot().version(),
                started.snapshot().tipEntryId(),
                new EntryBatch(List.of(), List.of()),
                terminalRun,
                operationKey,
                ownership);
        assertEquals(RunState.COMPLETED, store.findRun(key, runId).orElseThrow().state());
        return runId;
    }

    /**
     * Proves that SQL comparison and the production composite primary key distinguish the requested
     * tenant values; SessionKey rejects padded input, so these rows deliberately use direct JDBC.
     */
    static void assertSqlIdentityValuesAreDistinct(
            DataSource dataSource, JdbcDialect dialect, String unpadded, String padded)
            throws SQLException {
        String comparison = "SELECT CASE WHEN ? = ? THEN 1 ELSE 0 END";
        if (dialect == JdbcDialect.MYSQL) {
            comparison = "SELECT CASE WHEN CAST(? AS CHAR CHARACTER SET utf8mb4) "
                    + "COLLATE utf8mb4_0900_bin = CAST(? AS CHAR CHARACTER SET utf8mb4) "
                    + "COLLATE utf8mb4_0900_bin THEN 1 ELSE 0 END";
        }
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(comparison)) {
                statement.setString(1, unpadded);
                statement.setString(2, padded);
                try (ResultSet row = statement.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(0, row.getInt(1), "Trailing-space identity must remain distinct in SQL");
                }
            }
            String insert = "INSERT INTO ja_session "
                    + "(id, tenant_id, user_id, version, metadata_json, created_at_ms, updated_at_ms) "
                    + "VALUES (?, ?, ?, 0, '{}', 0, 0)";
            try (PreparedStatement statement = connection.prepareStatement(insert)) {
                statement.setString(1, "identity-exact");
                statement.setString(2, unpadded);
                statement.setString(3, "identity-user");
                assertEquals(1, statement.executeUpdate());
                statement.setString(2, padded);
                assertEquals(1, statement.executeUpdate());
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM ja_session WHERE id = ? AND user_id = ?")) {
                statement.setString(1, "identity-exact");
                statement.setString(2, "identity-user");
                try (ResultSet row = statement.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(2, row.getInt(1));
                }
            }
        }
    }

    /** Confirms MySQL used the production NO PAD table collation for identity-bearing schema rows. */
    static void assertMysqlNoPadCollation(DataSource dataSource) throws SQLException {
        String sql = "SELECT TABLE_COLLATION FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ja_session'";
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery(sql)) {
            assertTrue(row.next(), "ja_session must be visible in information_schema");
            assertEquals("utf8mb4_0900_bin", row.getString(1));
        }
    }

    /** Drops only the fixed Ja-owned tables in reverse foreign-key order for deterministic reruns. */
    static void dropJaTables(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            for (String table : TABLES_IN_DROP_ORDER) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }
}
