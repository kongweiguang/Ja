/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Idempotent relational schema owner for the JDBC session repository adapter.
 *
 * <p>Every table is physically partitioned by {@code (tenant_id, user_id)} and every primary or
 * foreign key includes that partition so equal session/entry/operation/run/batch/approval/
 * attachment identifiers can never collide across tenant boundaries. Dialect-specific binary and
 * unbounded JSON declarations keep large checkpoints and attachments portable across H2,
 * PostgreSQL, and MySQL.
 *
 * @author kongweiguang
 */
public final class JdbcSessionSchema {
    /** Session header table. */
    public static final String SESSION_TABLE = "ja_session";
    /** Append-only entry table. */
    public static final String ENTRY_TABLE = "ja_session_entry";
    /** Idempotency operation table. */
    public static final String OPERATION_TABLE = "ja_session_operation";
    /** Durable run lifecycle table. */
    public static final String RUN_TABLE = "ja_session_run";
    /** Frozen approval batch table. */
    public static final String APPROVAL_BATCH_TABLE = "ja_approval_batch";
    /** Per-tool approval request and decision audit table. */
    public static final String APPROVAL_REQUEST_TABLE = "ja_approval_request";
    /** Binary attachment table. */
    public static final String ATTACHMENT_TABLE = "ja_session_attachment";

    private static final List<String> SESSION_COLUMNS = List.of(
            "id", "tenant_id", "user_id", "version", "tip_entry_id", "title", "metadata_json",
            "created_at_ms", "updated_at_ms");
    private static final List<String> ENTRY_COLUMNS = List.of(
            "tenant_id", "user_id", "id", "session_id", "parent_id", "revision", "entry_type",
            "payload_json", "created_at_ms");
    private static final List<String> OPERATION_COLUMNS = List.of(
            "tenant_id", "user_id", "session_id", "operation_key", "run_id", "created_at_ms");
    private static final List<String> RUN_COLUMNS = List.of(
            "tenant_id", "user_id", "session_id", "run_id", "run_state", "run_version",
            "first_entry_id", "final_entry_id", "turn_count", "usage_json", "active_duration_ms",
            "output_contract_id", "output_contract_fingerprint", "parent_session_id",
            "parent_run_id", "subrun_depth", "error_code", "error_message", "created_at_ms",
            "updated_at_ms", "completed_at_ms");
    private static final List<String> APPROVAL_BATCH_COLUMNS = List.of(
            "tenant_id", "user_id", "session_id", "batch_id", "run_id", "turn_index",
            "assistant_entry_id", "expected_session_version", "expected_tip_entry_id",
            "batch_state", "batch_version", "policy_revision", "frozen_batch_json",
            "continuation_json", "claim_id", "claimed_at_ms", "created_at_ms", "updated_at_ms",
            "completed_at_ms");
    private static final List<String> APPROVAL_REQUEST_COLUMNS = List.of(
            "tenant_id", "user_id", "session_id", "approval_id", "batch_id", "call_index",
            "tool_call_id", "tool_name", "expected_session_version", "argument_summary_json",
            "request_reason", "approval_status", "decision", "decision_reason", "decided_by",
            "created_at_ms", "expires_at_ms", "decided_at_ms", "updated_at_ms");
    private static final List<String> ATTACHMENT_COLUMNS = List.of(
            "tenant_id", "user_id", "session_id", "attachment_id", "entry_id", "block_index",
            "modality", "mime_type", "file_name", "size_bytes", "sha256", "content_data",
            "created_at_ms");

    private static final List<String> SESSION_REQUIRED = List.of(
            "id", "tenant_id", "user_id", "version", "metadata_json", "created_at_ms",
            "updated_at_ms");
    private static final List<String> ENTRY_REQUIRED = List.of(
            "tenant_id", "user_id", "id", "session_id", "revision", "entry_type",
            "payload_json", "created_at_ms");
    private static final List<String> OPERATION_REQUIRED = List.of(
            "tenant_id", "user_id", "session_id", "operation_key", "run_id", "created_at_ms");
    private static final List<String> RUN_REQUIRED = List.of(
            "tenant_id", "user_id", "session_id", "run_id", "run_state", "run_version",
            "first_entry_id", "turn_count", "usage_json", "active_duration_ms", "subrun_depth",
            "created_at_ms", "updated_at_ms");
    private static final List<String> APPROVAL_BATCH_REQUIRED = List.of(
            "tenant_id", "user_id", "session_id", "batch_id", "run_id", "turn_index",
            "assistant_entry_id", "expected_session_version", "expected_tip_entry_id",
            "batch_state", "batch_version", "policy_revision", "frozen_batch_json",
            "continuation_json", "created_at_ms", "updated_at_ms");
    private static final List<String> APPROVAL_REQUEST_REQUIRED = List.of(
            "tenant_id", "user_id", "session_id", "approval_id", "batch_id", "call_index",
            "tool_call_id", "tool_name", "expected_session_version", "argument_summary_json",
            "request_reason", "approval_status", "created_at_ms", "expires_at_ms",
            "updated_at_ms");
    private static final List<String> ATTACHMENT_REQUIRED = List.of(
            "tenant_id", "user_id", "session_id", "attachment_id", "entry_id", "block_index",
            "modality", "mime_type", "size_bytes", "sha256", "content_data", "created_at_ms");

    private static final List<String> SESSION_PRIMARY_KEY = List.of("tenant_id", "user_id", "id");
    private static final List<String> ENTRY_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "id");
    private static final List<String> OPERATION_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "operation_key");
    private static final List<String> RUN_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "run_id");
    private static final List<String> APPROVAL_BATCH_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "batch_id");
    private static final List<String> APPROVAL_REQUEST_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "approval_id");
    private static final List<String> ATTACHMENT_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "attachment_id");

    private static final List<ForeignKeyColumn> ENTRY_SESSION_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "id"));
    private static final List<ForeignKeyColumn> OPERATION_SESSION_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "id"));
    private static final List<ForeignKeyColumn> RUN_SESSION_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "id"));
    private static final List<ForeignKeyColumn> APPROVAL_BATCH_RUN_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "session_id"),
            new ForeignKeyColumn("run_id", "run_id"));
    private static final List<ForeignKeyColumn> APPROVAL_REQUEST_BATCH_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "session_id"),
            new ForeignKeyColumn("batch_id", "batch_id"));
    private static final List<ForeignKeyColumn> ATTACHMENT_ENTRY_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "session_id"),
            new ForeignKeyColumn("entry_id", "id"));

    /**
     * Index definitions installed after all tables exist.
     *
     * @author kongweiguang
     */
    private record IndexSpec(
            String table, String name, boolean unique, List<String> columns) {
        /** Builds the portable CREATE INDEX statement for H2, PostgreSQL, or MySQL. */
        String createSql() {
            return "CREATE INDEX " + name + " ON " + table + " ("
                    + String.join(", ", columns) + ")";
        }
    }

    private static final List<IndexSpec> INDEXES = List.of(
            new IndexSpec(
                    SESSION_TABLE,
                    "idx_ja_session_tenant_user_updated",
                    false,
                    List.of("tenant_id", "user_id", "updated_at_ms")),
            new IndexSpec(
                    ENTRY_TABLE,
                    "idx_ja_session_entry_session_parent",
                    false,
                    List.of("tenant_id", "user_id", "session_id", "parent_id")),
            new IndexSpec(
                    RUN_TABLE,
                    "idx_ja_run_session_state",
                    false,
                    List.of("tenant_id", "user_id", "session_id", "run_state")),
            new IndexSpec(
                    RUN_TABLE,
                    "idx_ja_run_parent",
                    false,
                    List.of("tenant_id", "user_id", "parent_session_id", "parent_run_id")),
            new IndexSpec(
                    APPROVAL_BATCH_TABLE,
                    "idx_ja_batch_session_state",
                    false,
                    List.of("tenant_id", "user_id", "session_id", "batch_state")),
            new IndexSpec(
                    APPROVAL_REQUEST_TABLE,
                    "idx_ja_approval_pending_expiry",
                    false,
                    List.of("tenant_id", "user_id", "approval_status", "expires_at_ms")));

    /** Creates the schema and its indexes when absent; repeated installation is safe. */
    public static void install(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcTransactions.execute(dataSource, "install schema", connection -> {
            JdbcDialect dialect = JdbcDialect.detect(connection);
            boolean h2PostgresMode = JdbcDialect.h2PostgresMode(connection);
            for (String table : List.of(
                    SESSION_TABLE,
                    ENTRY_TABLE,
                    OPERATION_TABLE,
                    RUN_TABLE,
                    APPROVAL_BATCH_TABLE,
                    APPROVAL_REQUEST_TABLE,
                    ATTACHMENT_TABLE)) {
                execute(connection, createTableSql(dialect, h2PostgresMode, table));
            }
            for (IndexSpec index : INDEXES) {
                ensureIndex(connection, index.table(), index.name(), index.createSql());
            }
            verify(connection);
            return null;
        });
    }

    /**
     * Builds one table DDL statement for the selected dialect, including H2 compatibility-mode
     * binary type handling.
     *
     * @param dialect detected SQL dialect
     * @param h2PostgresMode whether an H2 connection runs in PostgreSQL compatibility mode
     * @param table one of the seven schema table constants
     * @return complete CREATE TABLE IF NOT EXISTS DDL statement
     */
    static String createTableSql(
            JdbcDialect dialect, boolean h2PostgresMode, String table) {
        Objects.requireNonNull(dialect, "dialect");
        String largeJson = dialect.largeJsonType();
        String binary = dialect.binaryType(h2PostgresMode);
        return switch (table) {
            case SESSION_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_session (
                        id VARCHAR(128) NOT NULL,
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        version BIGINT NOT NULL,
                        tip_entry_id VARCHAR(128),
                        title VARCHAR(255),
                        metadata_json TEXT NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, id)
                    )
                    """;
            case ENTRY_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_session_entry (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        parent_id VARCHAR(128),
                        revision BIGINT NOT NULL,
                        entry_type VARCHAR(64) NOT NULL,
                        payload_json %s NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, id),
                        CONSTRAINT uq_ja_session_entry_revision
                            UNIQUE (tenant_id, user_id, session_id, revision),
                        CONSTRAINT fk_ja_session_entry_session
                            FOREIGN KEY (tenant_id, user_id, session_id)
                            REFERENCES ja_session (tenant_id, user_id, id) ON DELETE CASCADE
                    )
                    """.formatted(largeJson);
            case OPERATION_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_session_operation (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        operation_key VARCHAR(256) NOT NULL,
                        run_id VARCHAR(128) NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, operation_key),
                        CONSTRAINT fk_ja_session_operation_session
                            FOREIGN KEY (tenant_id, user_id, session_id)
                            REFERENCES ja_session (tenant_id, user_id, id) ON DELETE CASCADE
                    )
                    """;
            case RUN_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_session_run (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        run_id VARCHAR(128) NOT NULL,
                        run_state VARCHAR(32) NOT NULL,
                        run_version BIGINT NOT NULL,
                        first_entry_id VARCHAR(128) NOT NULL,
                        final_entry_id VARCHAR(128),
                        turn_count INT NOT NULL,
                        usage_json %s NOT NULL,
                        active_duration_ms BIGINT NOT NULL,
                        output_contract_id VARCHAR(128),
                        output_contract_fingerprint CHAR(64),
                        parent_session_id VARCHAR(128),
                        parent_run_id VARCHAR(128),
                        subrun_depth INT NOT NULL,
                        error_code VARCHAR(16),
                        error_message VARCHAR(1024),
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        completed_at_ms BIGINT,
                        PRIMARY KEY (tenant_id, user_id, session_id, run_id),
                        CONSTRAINT fk_ja_run_session
                            FOREIGN KEY (tenant_id, user_id, session_id)
                            REFERENCES ja_session (tenant_id, user_id, id) ON DELETE CASCADE
                    )
                    """.formatted(largeJson);
            case APPROVAL_BATCH_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_approval_batch (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        batch_id VARCHAR(128) NOT NULL,
                        run_id VARCHAR(128) NOT NULL,
                        turn_index INT NOT NULL,
                        assistant_entry_id VARCHAR(128) NOT NULL,
                        expected_session_version BIGINT NOT NULL,
                        expected_tip_entry_id VARCHAR(128) NOT NULL,
                        batch_state VARCHAR(32) NOT NULL,
                        batch_version BIGINT NOT NULL,
                        policy_revision VARCHAR(128) NOT NULL,
                        frozen_batch_json %s NOT NULL,
                        continuation_json %s NOT NULL,
                        claim_id VARCHAR(128),
                        claimed_at_ms BIGINT,
                        created_at_ms BIGINT NOT NULL,
                        updated_at_ms BIGINT NOT NULL,
                        completed_at_ms BIGINT,
                        PRIMARY KEY (tenant_id, user_id, session_id, batch_id),
                        CONSTRAINT uk_ja_approval_run_turn
                            UNIQUE (tenant_id, user_id, session_id, run_id, turn_index),
                        CONSTRAINT fk_ja_approval_batch_run
                            FOREIGN KEY (tenant_id, user_id, session_id, run_id)
                            REFERENCES ja_session_run (
                                tenant_id, user_id, session_id, run_id
                            ) ON DELETE CASCADE
                    )
                    """.formatted(largeJson, largeJson);
            case APPROVAL_REQUEST_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_approval_request (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        approval_id VARCHAR(128) NOT NULL,
                        batch_id VARCHAR(128) NOT NULL,
                        call_index INT NOT NULL,
                        tool_call_id VARCHAR(256) NOT NULL,
                        tool_name VARCHAR(256) NOT NULL,
                        expected_session_version BIGINT NOT NULL,
                        argument_summary_json %s NOT NULL,
                        request_reason VARCHAR(1024) NOT NULL,
                        approval_status VARCHAR(32) NOT NULL,
                        decision VARCHAR(16),
                        decision_reason VARCHAR(1024),
                        decided_by VARCHAR(128),
                        created_at_ms BIGINT NOT NULL,
                        expires_at_ms BIGINT NOT NULL,
                        decided_at_ms BIGINT,
                        updated_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, approval_id),
                        CONSTRAINT uk_ja_approval_batch_call
                            UNIQUE (tenant_id, user_id, session_id, batch_id, call_index),
                        CONSTRAINT fk_ja_approval_request_batch
                            FOREIGN KEY (tenant_id, user_id, session_id, batch_id)
                            REFERENCES ja_approval_batch (
                                tenant_id, user_id, session_id, batch_id
                            ) ON DELETE CASCADE
                    )
                    """.formatted(largeJson);
            case ATTACHMENT_TABLE -> """
                    CREATE TABLE IF NOT EXISTS ja_session_attachment (
                        tenant_id VARCHAR(128) NOT NULL,
                        user_id VARCHAR(128) NOT NULL,
                        session_id VARCHAR(128) NOT NULL,
                        attachment_id VARCHAR(128) NOT NULL,
                        entry_id VARCHAR(128) NOT NULL,
                        block_index INT NOT NULL,
                        modality VARCHAR(32) NOT NULL,
                        mime_type VARCHAR(128) NOT NULL,
                        file_name VARCHAR(255),
                        size_bytes BIGINT NOT NULL,
                        sha256 CHAR(64) NOT NULL,
                        content_data %s NOT NULL,
                        created_at_ms BIGINT NOT NULL,
                        PRIMARY KEY (tenant_id, user_id, session_id, attachment_id),
                        CONSTRAINT uk_ja_attachment_entry_block
                            UNIQUE (tenant_id, user_id, session_id, entry_id, block_index),
                        CONSTRAINT fk_ja_attachment_entry
                            FOREIGN KEY (tenant_id, user_id, session_id, entry_id)
                            REFERENCES ja_session_entry (
                                tenant_id, user_id, session_id, id
                            ) ON DELETE CASCADE
                    )
                    """.formatted(binary);
            default -> throw new IllegalArgumentException("Unknown schema table: " + table);
        };
    }

    /**
     * Verifies required tables, explicit columns, indexes, tenant-scoped primary keys, composite
     * foreign keys with ON DELETE CASCADE, unique constraints, and large-object column capacity.
     *
     * @return {@code true} when the complete required schema is usable
     * @throws SessionStorageException when the schema is absent, incomplete, or not accessible
     */
    public static boolean verify(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection connection = dataSource.getConnection()) {
            verify(connection);
            return true;
        } catch (SQLException error) {
            throw JdbcTransactions.storage("verify schema", error);
        }
    }

    /** Verifies through an existing connection so installation can validate before committing. */
    private static void verify(Connection connection) throws SQLException {
        JdbcDialect dialect = JdbcDialect.detect(connection);

        // Legacy tables are validated first so partial legacy schemas report their exact defect.
        verifyColumns(connection, SESSION_TABLE, SESSION_COLUMNS);
        verifyColumns(connection, ENTRY_TABLE, ENTRY_COLUMNS);
        verifyColumns(connection, OPERATION_TABLE, OPERATION_COLUMNS);
        requireNotNullColumns(connection, SESSION_TABLE, SESSION_REQUIRED);
        requireNotNullColumns(connection, ENTRY_TABLE, ENTRY_REQUIRED);
        requireNotNullColumns(connection, OPERATION_TABLE, OPERATION_REQUIRED);
        requireIndex(
                connection,
                SESSION_TABLE,
                "idx_ja_session_tenant_user_updated",
                false,
                List.of("tenant_id", "user_id", "updated_at_ms"));
        requireIndex(
                connection,
                ENTRY_TABLE,
                "idx_ja_session_entry_session_parent",
                false,
                List.of("tenant_id", "user_id", "session_id", "parent_id"));
        requireIndex(
                connection,
                ENTRY_TABLE,
                null,
                true,
                List.of("tenant_id", "user_id", "session_id", "revision"));
        requirePrimaryKey(connection, SESSION_TABLE, SESSION_PRIMARY_KEY);
        requirePrimaryKey(connection, ENTRY_TABLE, ENTRY_PRIMARY_KEY);
        requirePrimaryKey(connection, OPERATION_TABLE, OPERATION_PRIMARY_KEY);
        requireForeignKey(
                connection, ENTRY_TABLE, SESSION_TABLE, ENTRY_SESSION_FOREIGN_KEY);
        requireForeignKey(
                connection, OPERATION_TABLE, SESSION_TABLE, OPERATION_SESSION_FOREIGN_KEY);

        verifyColumns(connection, RUN_TABLE, RUN_COLUMNS);
        verifyColumns(connection, APPROVAL_BATCH_TABLE, APPROVAL_BATCH_COLUMNS);
        verifyColumns(connection, APPROVAL_REQUEST_TABLE, APPROVAL_REQUEST_COLUMNS);
        verifyColumns(connection, ATTACHMENT_TABLE, ATTACHMENT_COLUMNS);
        requireNotNullColumns(connection, RUN_TABLE, RUN_REQUIRED);
        requireNotNullColumns(connection, APPROVAL_BATCH_TABLE, APPROVAL_BATCH_REQUIRED);
        requireNotNullColumns(connection, APPROVAL_REQUEST_TABLE, APPROVAL_REQUEST_REQUIRED);
        requireNotNullColumns(connection, ATTACHMENT_TABLE, ATTACHMENT_REQUIRED);

        requireIndex(
                connection,
                RUN_TABLE,
                "idx_ja_run_session_state",
                false,
                List.of("tenant_id", "user_id", "session_id", "run_state"));
        requireIndex(
                connection,
                RUN_TABLE,
                "idx_ja_run_parent",
                false,
                List.of("tenant_id", "user_id", "parent_session_id", "parent_run_id"));
        requireIndex(
                connection,
                APPROVAL_BATCH_TABLE,
                "idx_ja_batch_session_state",
                false,
                List.of("tenant_id", "user_id", "session_id", "batch_state"));
        requireIndex(
                connection,
                APPROVAL_REQUEST_TABLE,
                "idx_ja_approval_pending_expiry",
                false,
                List.of("tenant_id", "user_id", "approval_status", "expires_at_ms"));
        requireIndex(
                connection,
                APPROVAL_BATCH_TABLE,
                null,
                true,
                List.of("tenant_id", "user_id", "session_id", "run_id", "turn_index"));
        requireIndex(
                connection,
                APPROVAL_REQUEST_TABLE,
                null,
                true,
                List.of("tenant_id", "user_id", "session_id", "batch_id", "call_index"));
        requireIndex(
                connection,
                ATTACHMENT_TABLE,
                null,
                true,
                List.of("tenant_id", "user_id", "session_id", "entry_id", "block_index"));

        requirePrimaryKey(connection, RUN_TABLE, RUN_PRIMARY_KEY);
        requirePrimaryKey(connection, APPROVAL_BATCH_TABLE, APPROVAL_BATCH_PRIMARY_KEY);
        requirePrimaryKey(connection, APPROVAL_REQUEST_TABLE, APPROVAL_REQUEST_PRIMARY_KEY);
        requirePrimaryKey(connection, ATTACHMENT_TABLE, ATTACHMENT_PRIMARY_KEY);
        requireForeignKey(connection, RUN_TABLE, SESSION_TABLE, RUN_SESSION_FOREIGN_KEY);
        requireForeignKey(
                connection, APPROVAL_BATCH_TABLE, RUN_TABLE, APPROVAL_BATCH_RUN_FOREIGN_KEY);
        requireForeignKey(
                connection,
                APPROVAL_REQUEST_TABLE,
                APPROVAL_BATCH_TABLE,
                APPROVAL_REQUEST_BATCH_FOREIGN_KEY);
        requireForeignKey(
                connection, ATTACHMENT_TABLE, ENTRY_TABLE, ATTACHMENT_ENTRY_FOREIGN_KEY);

        verifyLargeJsonColumn(connection, ENTRY_TABLE, "payload_json", dialect);
        verifyLargeJsonColumn(connection, RUN_TABLE, "usage_json", dialect);
        verifyLargeJsonColumn(connection, APPROVAL_BATCH_TABLE, "frozen_batch_json", dialect);
        verifyLargeJsonColumn(connection, APPROVAL_BATCH_TABLE, "continuation_json", dialect);
        verifyLargeJsonColumn(
                connection, APPROVAL_REQUEST_TABLE, "argument_summary_json", dialect);
        verifyBinaryColumn(connection, ATTACHMENT_TABLE, "content_data", dialect);
    }

    /** Executes fixed DDL with a short-lived statement. */
    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Creates an index using the idempotent syntax supported by H2/PostgreSQL and metadata on MySQL. */
    private static void ensureIndex(
            Connection connection, String table, String index, String createSql) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        String normalized = product == null ? "" : product.toLowerCase(Locale.ROOT);
        if (normalized.contains("mysql") || normalized.contains("mariadb")) {
            if (!indexExists(connection, table, index)) {
                execute(connection, createSql);
            }
            return;
        }
        int extension = createSql.indexOf("CREATE INDEX ");
        if (extension < 0) {
            throw new SQLException("Unsupported index DDL");
        }
        String idempotentSql = createSql.substring(0, extension + "CREATE INDEX ".length())
                + "IF NOT EXISTS "
                + createSql.substring(extension + "CREATE INDEX ".length());
        execute(connection, idempotentSql);
    }

    /** Verifies all required explicit columns exist and reports missing columns by name. */
    private static void verifyColumns(
            Connection connection, String table, List<String> expectedColumns) throws SQLException {
        Map<String, ColumnInfo> actual = columns(connection, table);
        for (String column : expectedColumns) {
            if (!actual.containsKey(column)) {
                throw new SessionStorageException(
                        "Missing required column on " + table + ": " + column, null);
            }
        }
    }

    /** Requires every listed persistence-critical column to reject SQL NULL values. */
    private static void requireNotNullColumns(
            Connection connection, String table, List<String> requiredColumns) throws SQLException {
        Map<String, ColumnInfo> actual = columns(connection, table);
        for (String column : requiredColumns) {
            ColumnInfo info = actual.get(column);
            if (info == null) {
                throw new SessionStorageException(
                        "Missing required column on " + table + ": " + column, null);
            }
            if (info.nullable()) {
                throw new SessionStorageException(
                        "Invalid nullable column on " + table + ": " + column
                                + " must be NOT NULL",
                        null);
            }
        }
    }

    /** Requires a large-JSON column to use a dialect-appropriate unbounded or >64KiB type. */
    private static void verifyLargeJsonColumn(
            Connection connection, String table, String column, JdbcDialect dialect)
            throws SQLException {
        ColumnInfo info = columns(connection, table).get(column);
        if (info == null) {
            throw new SessionStorageException(
                    "Missing required column on " + table + ": " + column, null);
        }
        String type = normalizeType(info.typeName());
        boolean largeEnough = info.size() <= 0 || info.size() >= 65_536L;
        boolean valid = switch (dialect) {
            case H2 -> info.dataType() == Types.CLOB
                    || type.equals("character large object")
                    || type.equals("clob")
                    || ((type.equals("text")
                                    || type.equals("character varying")
                                    || type.equals("varchar"))
                            && largeEnough);
            case POSTGRESQL -> type.equals("text")
                    || type.equals("clob")
                    || (type.equals("character varying") && largeEnough);
            case MYSQL -> type.equals("longtext");
        };
        if (!valid) {
            throw new SessionStorageException(
                    "Invalid large JSON column type on " + table + "." + column
                            + ": expected " + dialect.largeJsonType() + " but found "
                            + info.typeName(),
                    null);
        }
    }

    /** Requires the attachment payload column to use a dialect-appropriate binary type. */
    private static void verifyBinaryColumn(
            Connection connection, String table, String column, JdbcDialect dialect)
            throws SQLException {
        ColumnInfo info = columns(connection, table).get(column);
        if (info == null) {
            throw new SessionStorageException(
                    "Missing required column on " + table + ": " + column, null);
        }
        String type = normalizeType(info.typeName());
        boolean largeEnough = info.size() <= 0 || info.size() >= 65_536L;
        boolean valid = switch (dialect) {
            case H2 -> info.dataType() == Types.BLOB
                    || type.equals("blob")
                    || type.equals("binary large object")
                    || (type.equals("bytea") && largeEnough);
            case POSTGRESQL -> type.equals("bytea");
            case MYSQL -> type.equals("longblob");
        };
        if (!valid) {
            boolean h2PostgresMode = dialect == JdbcDialect.H2
                    && JdbcDialect.h2PostgresMode(connection);
            throw new SessionStorageException(
                    "Invalid binary attachment column type on " + table + "." + column
                            + ": expected " + dialect.binaryType(h2PostgresMode)
                            + " but found " + info.typeName(),
                    null);
        }
    }

    /** Finds an index by name, or by uniqueness and ordered columns when name is null. */
    private static void requireIndex(
            Connection connection,
            String table,
            String indexName,
            boolean unique,
            List<String> columns) throws SQLException {
        for (IndexInfo index : indexes(connection, table)) {
            boolean nameMatches = indexName == null || index.name().equalsIgnoreCase(indexName);
            if (nameMatches && index.unique() == unique && index.columns().equals(columns)) {
                return;
            }
        }
        throw new SessionStorageException(
                "Missing or invalid " + (unique ? "unique " : "") + "index on " + table
                        + ": (" + String.join(",", columns) + ")",
                null);
    }

    /** Requires the primary key columns to match the tenant-scoped definition in exact order. */
    private static void requirePrimaryKey(
            Connection connection, String table, List<String> expectedColumns) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<String> actualFound = null;
        for (TableRef tableRef : tables(connection, table)) {
            List<PrimaryKeyColumn> columns = new ArrayList<>();
            try (ResultSet rows = metadata.getPrimaryKeys(
                    tableRef.catalog(), tableRef.schema(), tableRef.table())) {
                while (rows.next()) {
                    String column = rows.getString("COLUMN_NAME");
                    if (column != null) {
                        columns.add(new PrimaryKeyColumn(rows.getShort("KEY_SEQ"), normalize(column)));
                    }
                }
            }
            if (columns.isEmpty()) {
                continue;
            }
            List<String> actual = columns.stream()
                    .sorted(Comparator.comparingInt(PrimaryKeyColumn::position))
                    .map(PrimaryKeyColumn::column)
                    .toList();
            if (actual.equals(expectedColumns)) {
                return;
            }
            actualFound = actual;
        }
        if (actualFound == null) {
            throw new SessionStorageException(
                    "Missing primary key on " + table + ": expected ("
                            + String.join(",", expectedColumns) + ")", null);
        }
        throw new SessionStorageException(
                "Invalid primary key on " + table + ": expected ("
                        + String.join(",", expectedColumns) + ") but found ("
                        + String.join(",", actualFound) + ")", null);
    }

    /** Requires an imported foreign key with the exact tenant-scoped mapping and CASCADE rule. */
    private static void requireForeignKey(
            Connection connection,
            String table,
            String referencedTable,
            List<ForeignKeyColumn> expected) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        ActualForeignKey actualFound = null;
        for (TableRef tableRef : tables(connection, table)) {
            Map<String, MutableForeignKey> grouped = new LinkedHashMap<>();
            try (ResultSet rows = metadata.getImportedKeys(
                    tableRef.catalog(), tableRef.schema(), tableRef.table())) {
                while (rows.next()) {
                    String pkTable = rows.getString("PKTABLE_NAME");
                    String fkColumn = rows.getString("FKCOLUMN_NAME");
                    String pkColumn = rows.getString("PKCOLUMN_NAME");
                    if (pkTable == null || fkColumn == null || pkColumn == null
                            || !pkTable.equalsIgnoreCase(referencedTable)) {
                        continue;
                    }
                    String fkName = rows.getString("FK_NAME");
                    String key = (fkName == null ? "" : fkName.toLowerCase(Locale.ROOT))
                            + "|" + normalize(rows.getString("PKTABLE_SCHEM"))
                            + "|" + normalize(pkTable);
                    MutableForeignKey foreignKey = grouped.get(key);
                    if (foreignKey == null) {
                        foreignKey = new MutableForeignKey();
                        grouped.put(key, foreignKey);
                    }
                    foreignKey.deleteRule = rows.getShort("DELETE_RULE");
                    foreignKey.columns.add(new PositionedForeignKeyColumn(
                            rows.getShort("KEY_SEQ"), normalize(fkColumn), normalize(pkColumn)));
                }
            }
            for (MutableForeignKey foreignKey : grouped.values()) {
                ActualForeignKey actual = foreignKey.freeze();
                if (sameForeignKey(actual.columns(), expected)
                        && actual.deleteRule() == DatabaseMetaData.importedKeyCascade) {
                    return;
                }
                actualFound = actual;
            }
        }
        String expectedDescription = describeForeignKey(expected) + " ON DELETE CASCADE";
        if (actualFound == null) {
            throw new SessionStorageException(
                    "Missing foreign key on " + table + " referencing " + referencedTable
                            + ": expected (" + expectedDescription + ")", null);
        }
        throw new SessionStorageException(
                "Invalid foreign key on " + table + " referencing " + referencedTable
                        + ": expected (" + expectedDescription + ") but found ("
                        + describeForeignKey(actualFound.columns()) + ") "
                        + describeDeleteRule(actualFound.deleteRule()), null);
    }

    /** Compares composite foreign key mappings while rejecting extras. */
    private static boolean sameForeignKey(
            List<ForeignKeyColumn> actual, List<ForeignKeyColumn> expected) {
        return actual.size() == expected.size()
                && new HashSet<>(actual).equals(Set.copyOf(expected));
    }

    /** Formats normalized source-to-target column mappings for schema diagnostics. */
    private static String describeForeignKey(List<ForeignKeyColumn> columns) {
        return String.join(",", columns.stream()
                .map(column -> column.fromColumn() + "->" + column.toColumn())
                .toList());
    }

    /** Formats an imported-key delete rule for diagnostics. */
    private static String describeDeleteRule(int rule) {
        return switch (rule) {
            case DatabaseMetaData.importedKeyCascade -> "ON DELETE CASCADE";
            case DatabaseMetaData.importedKeyRestrict -> "ON DELETE RESTRICT";
            case DatabaseMetaData.importedKeySetNull -> "ON DELETE SET NULL";
            case DatabaseMetaData.importedKeyNoAction -> "ON DELETE NO ACTION";
            case DatabaseMetaData.importedKeySetDefault -> "ON DELETE SET DEFAULT";
            default -> "deleteRule=" + rule;
        };
    }

    /** Normalizes catalog identifiers for case-insensitive comparison across supported databases. */
    private static String normalize(String identifier) {
        return identifier == null ? "" : identifier.toLowerCase(Locale.ROOT);
    }

    /** Normalizes SQL type names across driver reporting differences. */
    private static String normalizeType(String typeName) {
        return typeName == null ? "" : typeName.toLowerCase(Locale.ROOT);
    }

    /** Returns whether a named index is visible through JDBC metadata. */
    private static boolean indexExists(Connection connection, String table, String indexName)
            throws SQLException {
        return indexes(connection, table).stream()
                .anyMatch(index -> index.name().equalsIgnoreCase(indexName));
    }

    /** Reads and groups index columns in ordinal order using case-insensitive identifier matching. */
    private static List<IndexInfo> indexes(Connection connection, String table) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<TableRef> tables = tables(connection, table);
        List<IndexInfo> result = new ArrayList<>();
        for (TableRef tableRef : tables) {
            Map<String, MutableIndex> grouped = new LinkedHashMap<>();
            try (ResultSet rows = metadata.getIndexInfo(
                    tableRef.catalog(), tableRef.schema(), tableRef.table(), false, false)) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    String column = rows.getString("COLUMN_NAME");
                    if (name == null || column == null) {
                        continue;
                    }
                    String key = name.toLowerCase(Locale.ROOT);
                    MutableIndex index = grouped.get(key);
                    if (index == null) {
                        index = new MutableIndex(name, rows.getBoolean("NON_UNIQUE"));
                        grouped.put(key, index);
                    }
                    index.columns.add(new IndexedColumn(rows.getShort("ORDINAL_POSITION"), column));
                }
            }
            grouped.values().forEach(index -> result.add(index.freeze()));
        }
        return result;
    }

    /** Reads explicit column metadata for one table, failing clearly when the table is absent. */
    private static Map<String, ColumnInfo> columns(Connection connection, String table)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<TableRef> tableRefs = tables(connection, table);
        if (tableRefs.isEmpty()) {
            throw new SessionStorageException("Missing required table: " + table, null);
        }
        Map<String, ColumnInfo> columns = new LinkedHashMap<>();
        for (TableRef tableRef : tableRefs) {
            try (ResultSet rows = metadata.getColumns(
                    tableRef.catalog(), tableRef.schema(), tableRef.table(), null)) {
                while (rows.next()) {
                    String name = rows.getString("COLUMN_NAME");
                    if (name == null) {
                        continue;
                    }
                    columns.putIfAbsent(
                            normalize(name),
                            new ColumnInfo(
                                    name,
                                    rows.getString("TYPE_NAME"),
                                    rows.getInt("DATA_TYPE"),
                                    rows.getLong("COLUMN_SIZE"),
                                    rows.getInt("NULLABLE") == DatabaseMetaData.columnNullable));
                }
            }
            if (!columns.isEmpty()) {
                return columns;
            }
        }
        throw new SessionStorageException("Missing required table: " + table, null);
    }

    /** Resolves actual catalog/schema/table spelling, preferring the connection's own schema. */
    private static List<TableRef> tables(Connection connection, String table) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<TableRef> all = new ArrayList<>();
        try (ResultSet rows = metadata.getTables(null, null, null, null)) {
            while (rows.next()) {
                String candidate = rows.getString("TABLE_NAME");
                if (candidate != null && candidate.equalsIgnoreCase(table)) {
                    all.add(new TableRef(
                            rows.getString("TABLE_CAT"), rows.getString("TABLE_SCHEM"), candidate));
                }
            }
        }
        String catalog = normalize(connection.getCatalog());
        String schema = normalize(connection.getSchema());
        List<TableRef> preferred = new ArrayList<>();
        for (TableRef ref : all) {
            boolean catalogMatches = catalog.isEmpty() || normalize(ref.catalog()).equals(catalog);
            boolean schemaMatches = schema.isEmpty() || normalize(ref.schema()).equals(schema);
            if (catalogMatches && schemaMatches) {
                preferred.add(ref);
            }
        }
        return preferred.isEmpty() ? all : preferred;
    }

    /** Mutable metadata accumulator used only while reading a driver result set. */
    private static final class MutableIndex {
        private final String name;
        private final boolean nonUnique;
        private final List<IndexedColumn> columns = new ArrayList<>();

        private MutableIndex(String name, boolean nonUnique) {
            this.name = name;
            this.nonUnique = nonUnique;
        }

        /** Freezes the accumulated column names in database ordinal order. */
        private IndexInfo freeze() {
            List<String> names = columns.stream()
                    .sorted(Comparator.comparingInt(IndexedColumn::position))
                    .map(IndexedColumn::name)
                    .map(name -> name.toLowerCase(Locale.ROOT))
                    .toList();
            return new IndexInfo(name, nonUnique, names);
        }
    }

    /** One indexed column and its one-based ordinal position. */
    private record IndexedColumn(short position, String name) {
    }

    /** Immutable index metadata used by verification. */
    private record IndexInfo(String name, boolean nonUnique, List<String> columns) {
        private boolean unique() {
            return !nonUnique;
        }
    }

    /** One primary key column and its one-based ordinal position. */
    private record PrimaryKeyColumn(short position, String column) {
    }

    /** Explicit column metadata used for presence, nullability, and type-capacity verification. */
    private record ColumnInfo(
            String name, String typeName, int dataType, long size, boolean nullable) {
    }

    /** Mutable accumulator for one imported foreign key while reading metadata rows. */
    private static final class MutableForeignKey {
        private final List<PositionedForeignKeyColumn> columns = new ArrayList<>();
        private int deleteRule = -1;

        /** Freezes columns in KEY_SEQ order as normalized source-to-target mappings. */
        private ActualForeignKey freeze() {
            List<ForeignKeyColumn> frozen = columns.stream()
                    .sorted(Comparator.comparingInt(PositionedForeignKeyColumn::position))
                    .map(column -> new ForeignKeyColumn(column.fromColumn(), column.toColumn()))
                    .toList();
            return new ActualForeignKey(frozen, deleteRule);
        }
    }

    /** Positioned foreign key column mapping used only while sorting metadata rows. */
    private record PositionedForeignKeyColumn(short position, String fromColumn, String toColumn) {
    }

    /** Normalized source-to-target column mapping of one imported foreign key. */
    private record ForeignKeyColumn(String fromColumn, String toColumn) {
    }

    /** Actual imported foreign key mapping paired with its delete rule. */
    private record ActualForeignKey(List<ForeignKeyColumn> columns, int deleteRule) {
    }

    /** Actual JDBC metadata table identity. */
    private record TableRef(String catalog, String schema, String table) {
    }
}
