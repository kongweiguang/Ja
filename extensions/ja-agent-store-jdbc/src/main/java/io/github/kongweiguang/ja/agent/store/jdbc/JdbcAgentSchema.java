/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import io.github.kongweiguang.ja.agent.session.SessionStorageException;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * Clean-slate Ja 1.0 relational schema owner for the 11-table JDBC session and run store
 * ({@code ja_schema_version} plus 10 store tables).
 *
 * <p>Every store table carries the full partition prefix {@code (tenant_id, user_id, session_id)}
 * so equal identifiers never collide across tenant boundaries and every query uses a uniform key
 * shape with zero column-alias drift. Declarative table specifications drive both live installation
 * and {@link #ddlScript(JdbcDialect)}, MySQL 8.4 {@code utf8mb4} index key-length verification, and
 * strict metadata validation so installation accepts only an empty database or an exact matching
 * 1.0 schema and rejects legacy {@code 0.3.x} or structurally mismatched layouts.
 *
 * @author kongweiguang
 */
public final class JdbcAgentSchema {
    /** Shared component schema version tracking table. */
    public static final String SCHEMA_VERSION_TABLE = "ja_schema_version";
    /** Component identifier recorded in {@code ja_schema_version} for the JDBC agent store. */
    public static final String COMPONENT = "agent-store";
    /** Current schema version expected and installed by this store release. */
    public static final int CURRENT_SCHEMA_VERSION = 1;
    /** Session header and write-slot table. */
    public static final String SESSION_TABLE = "ja_session";
    /** Append-only tree entry table. */
    public static final String ENTRY_TABLE = "ja_entry";
    /** Binary attachment table tied to entry content blocks. */
    public static final String ATTACHMENT_TABLE = "ja_attachment";
    /** Request idempotency operation table. */
    public static final String OPERATION_TABLE = "ja_operation";
    /** Durable run lifecycle and lease table. */
    public static final String RUN_TABLE = "ja_run";
    /** Latest single-row durable execution checkpoint per run. */
    public static final String CHECKPOINT_TABLE = "ja_checkpoint";
    /** Unified tool intent and execution outcome ledger. */
    public static final String TOOL_INTENT_TABLE = "ja_tool_intent";
    /** Unified suspension batch table for approval, input, and child waits. */
    public static final String SUSPENSION_TABLE = "ja_suspension";
    /** Per-item suspension request, decision, and idempotency table. */
    public static final String SUSPENSION_ITEM_TABLE = "ja_suspension_item";
    /** Milestone-only durable run event journal (never stores token deltas). */
    public static final String RUN_EVENT_TABLE = "ja_run_event";

    /**
     * Removed {@code 0.3.x} table names that must never coexist with the clean-slate 1.0 schema.
     */
    private static final List<String> LEGACY_TABLES = List.of(
            "ja_session_entry",
            "ja_session_operation",
            "ja_session_run",
            "ja_approval_batch",
            "ja_approval_request",
            "ja_session_attachment");

    /**
     * Minimum physical character/binary capacity accepted for large-object columns.
     *
     * <p>Tied directly to {@link AttachmentLimits#DEFAULT_MAX_FILE_BYTES} (10 MiB) so bounded
     * declarations such as {@code BLOB(2097152)} or {@code VARCHAR(65536)} fail verification
     * rather than silently rejecting valid payloads at runtime.
     */
    private static final long MIN_LARGE_COLUMN_SIZE = AttachmentLimits.DEFAULT_MAX_FILE_BYTES;

    private static final int COMPONENT_WIDTH = 64;
    private static final int TENANT_ID_WIDTH = 128;
    private static final int USER_ID_WIDTH = 128;
    private static final int SESSION_ID_WIDTH = 128;
    private static final int RUN_ID_WIDTH = 128;
    private static final int ENTRY_ID_WIDTH = 128;
    private static final int ATTACHMENT_ID_WIDTH = 128;
    private static final int BATCH_ID_WIDTH = 64;
    private static final int ITEM_ID_WIDTH = 64;
    private static final int OPERATION_KEY_WIDTH = 128;
    private static final int EXECUTION_KEY_WIDTH = 191;
    private static final int INTENT_ID_WIDTH = 191;
    private static final int TOOL_CALL_ID_WIDTH = 128;
    private static final int TOOL_NAME_WIDTH = 255;
    private static final int FINGERPRINT_WIDTH = 128;
    private static final int SHA256_WIDTH = 64;
    private static final int STATE_WIDTH = 32;
    private static final int KIND_WIDTH = 64;
    private static final int CODE_WIDTH = 64;
    private static final int ACTOR_WIDTH = 128;
    private static final int TITLE_WIDTH = 255;
    private static final int MIME_WIDTH = 128;
    private static final int FILE_NAME_WIDTH = 255;

    private static final List<ColumnSpec> SCHEMA_VERSION_COLUMNS = List.of(
            varchar("component", COMPONENT_WIDTH, false),
            integer("schema_version", false),
            bigint("installed_at_ms", false));

    private static final List<ColumnSpec> SESSION_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            bigint("version", false),
            varchar("tip_entry_id", ENTRY_ID_WIDTH, true),
            varchar("active_run_id", RUN_ID_WIDTH, true),
            varchar("title", TITLE_WIDTH, true),
            largeJson("metadata_json", false),
            bigint("created_at_ms", false),
            bigint("updated_at_ms", false),
            bigint("archived_at_ms", true));

    private static final List<ColumnSpec> ENTRY_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("entry_id", ENTRY_ID_WIDTH, false),
            varchar("parent_id", ENTRY_ID_WIDTH, true),
            bigint("revision", false),
            varchar("entry_kind", KIND_WIDTH, false),
            largeJson("payload_json", false),
            bigint("created_at_ms", false));

    private static final List<ColumnSpec> ATTACHMENT_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("attachment_id", ATTACHMENT_ID_WIDTH, false),
            varchar("entry_id", ENTRY_ID_WIDTH, false),
            integer("block_index", false),
            varchar("modality", STATE_WIDTH, false),
            varchar("mime_type", MIME_WIDTH, false),
            varchar("file_name", FILE_NAME_WIDTH, true),
            bigint("size_bytes", false),
            varchar("sha256", SHA256_WIDTH, false),
            binary("content_data", false),
            bigint("created_at_ms", false));

    private static final List<ColumnSpec> OPERATION_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("operation_key", OPERATION_KEY_WIDTH, false),
            varchar("request_fingerprint", FINGERPRINT_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            bigint("created_at_ms", false));

    private static final List<ColumnSpec> RUN_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            varchar("run_state", STATE_WIDTH, false),
            varchar("execution_phase", STATE_WIDTH, false),
            bigint("run_revision", false),
            varchar("owner_id", ACTOR_WIDTH, true),
            bigintWithDefault("generation", "0"),
            bigint("lease_until_ms", true),
            // Contractually nullable to support entryless accounting-only runs (e.g. billable
            // non-applied manual compactions).
            varcharRequiredNullable("first_entry_id", ENTRY_ID_WIDTH),
            varchar("final_entry_id", ENTRY_ID_WIDTH, true),
            varchar("parent_session_id", SESSION_ID_WIDTH, true),
            varchar("parent_run_id", RUN_ID_WIDTH, true),
            integer("subrun_depth", false),
            varchar("output_contract_id", ENTRY_ID_WIDTH, true),
            varchar("output_contract_fingerprint", FINGERPRINT_WIDTH, true),
            largeJson("profile_json", false),
            largeJson("accounting_json", false),
            largeJson("terminal_result_json", true),
            varchar("error_code", CODE_WIDTH, true),
            largeJson("error_message", true),
            largeJson("cancellation_json", true),
            bigint("created_at_ms", false),
            bigint("updated_at_ms", false),
            bigint("completed_at_ms", true));

    private static final List<ColumnSpec> CHECKPOINT_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            bigint("revision", false),
            varchar("expected_tip_entry_id", ENTRY_ID_WIDTH, true),
            integer("turn_index", false),
            varchar("assistant_entry_id", ENTRY_ID_WIDTH, true),
            varchar("batch_id", BATCH_ID_WIDTH, true),
            largeJson("payload_json", false),
            bigint("updated_at_ms", false));

    private static final List<ColumnSpec> TOOL_INTENT_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            varchar("batch_id", BATCH_ID_WIDTH, false),
            integer("call_index", false),
            varchar("tool_call_id", TOOL_CALL_ID_WIDTH, false),
            varchar("tool_name", TOOL_NAME_WIDTH, false),
            varchar("execution_key", EXECUTION_KEY_WIDTH, false),
            varchar("intent_state", STATE_WIDTH, false),
            integer("attempt", false),
            bigint("generation", false),
            largeJson("arguments_json", false),
            varchar("tool_fingerprint", FINGERPRINT_WIDTH, false),
            varchar("replay_policy", STATE_WIDTH, false),
            largeJson("result_json", true),
            varchar("resolution_actor", ACTOR_WIDTH, true),
            largeJson("resolution_reason", true),
            largeJson("tool_origin_json", true),
            bigint("created_at_ms", false),
            bigint("updated_at_ms", false));

    private static final List<ColumnSpec> SUSPENSION_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            varchar("batch_id", BATCH_ID_WIDTH, false),
            bigint("revision", false),
            varchar("suspension_state", STATE_WIDTH, false),
            bigint("created_at_ms", false),
            bigint("updated_at_ms", false),
            bigint("ready_at_ms", true));

    private static final List<ColumnSpec> SUSPENSION_ITEM_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            varchar("batch_id", BATCH_ID_WIDTH, false),
            varchar("item_id", ITEM_ID_WIDTH, false),
            integer("ordinal", false),
            varchar("intent_id", INTENT_ID_WIDTH, true),
            varchar("item_kind", STATE_WIDTH, false),
            varchar("item_state", STATE_WIDTH, false),
            bigint("expires_at_ms", true),
            largeJson("request_json", false),
            largeJson("answer_json", true),
            varchar("actor", ACTOR_WIDTH, true),
            varchar("operation_key", OPERATION_KEY_WIDTH, true),
            bigint("created_at_ms", false),
            bigint("decided_at_ms", true),
            bigint("updated_at_ms", false));

    private static final List<ColumnSpec> RUN_EVENT_COLUMNS = List.of(
            varchar("tenant_id", TENANT_ID_WIDTH, false),
            varchar("user_id", USER_ID_WIDTH, false),
            varchar("session_id", SESSION_ID_WIDTH, false),
            varchar("run_id", RUN_ID_WIDTH, false),
            bigint("event_cursor", false),
            varchar("event_type", KIND_WIDTH, false),
            varchar("entry_id", ENTRY_ID_WIDTH, true),
            largeJson("payload_json", false),
            bigint("created_at_ms", false));

    private static final List<String> SESSION_KEY_COLS =
            List.of("tenant_id", "user_id", "session_id");
    private static final List<String> RUN_KEY_COLS =
            List.of("tenant_id", "user_id", "session_id", "run_id");
    private static final List<String> ENTRY_KEY_COLS =
            List.of("tenant_id", "user_id", "session_id", "entry_id");
    private static final List<String> SUSPENSION_KEY_COLS =
            List.of("tenant_id", "user_id", "session_id", "run_id", "batch_id");

    /** Ordered in FK-safe installation sequence from roots to leaf tables. */
    private static final List<TableSpec> TABLES = List.of(
            new TableSpec(
                    SCHEMA_VERSION_TABLE,
                    SCHEMA_VERSION_COLUMNS,
                    List.of("component"),
                    List.of(),
                    List.of(),
                    List.of()),
            new TableSpec(
                    SESSION_TABLE,
                    SESSION_COLUMNS,
                    SESSION_KEY_COLS,
                    List.of(),
                    List.of(),
                    List.of(
                            new IndexSpec(
                                    "idx_ja_session_tenant_user_updated",
                                    List.of("tenant_id", "user_id", "updated_at_ms")),
                            new IndexSpec(
                                    "idx_ja_session_archived",
                                    List.of("archived_at_ms", "updated_at_ms")))),
            new TableSpec(
                    ENTRY_TABLE,
                    ENTRY_COLUMNS,
                    ENTRY_KEY_COLS,
                    List.of(new UniqueSpec(
                            "uk_ja_entry_revision",
                            List.of("tenant_id", "user_id", "session_id", "revision"))),
                    List.of(sameNameFk("fk_ja_entry_session", SESSION_TABLE, SESSION_KEY_COLS)),
                    List.of(new IndexSpec(
                            "idx_ja_entry_parent",
                            List.of("tenant_id", "user_id", "session_id", "parent_id")))),
            new TableSpec(
                    ATTACHMENT_TABLE,
                    ATTACHMENT_COLUMNS,
                    List.of("tenant_id", "user_id", "session_id", "attachment_id"),
                    List.of(new UniqueSpec(
                            "uk_ja_attachment_entry_block",
                            List.of("tenant_id", "user_id", "session_id",
                                    "entry_id", "block_index"))),
                    List.of(sameNameFk("fk_ja_attachment_entry", ENTRY_TABLE, ENTRY_KEY_COLS)),
                    List.of()),
            new TableSpec(
                    OPERATION_TABLE,
                    OPERATION_COLUMNS,
                    List.of("tenant_id", "user_id", "session_id", "operation_key"),
                    List.of(),
                    List.of(sameNameFk("fk_ja_operation_session", SESSION_TABLE, SESSION_KEY_COLS)),
                    List.of()),
            new TableSpec(
                    RUN_TABLE,
                    RUN_COLUMNS,
                    RUN_KEY_COLS,
                    List.of(),
                    List.of(sameNameFk("fk_ja_run_session", SESSION_TABLE, SESSION_KEY_COLS)),
                    List.of(
                            new IndexSpec(
                                    "idx_ja_run_recovery",
                                    List.of("run_state", "lease_until_ms", "run_id")),
                            new IndexSpec(
                                    "idx_ja_run_parent",
                                    List.of("tenant_id", "user_id",
                                            "parent_session_id", "parent_run_id")),
                            new IndexSpec(
                                    "idx_ja_run_session_state",
                                    List.of("tenant_id", "user_id", "session_id", "run_state")))),
            new TableSpec(
                    CHECKPOINT_TABLE,
                    CHECKPOINT_COLUMNS,
                    RUN_KEY_COLS,
                    List.of(),
                    List.of(sameNameFk("fk_ja_checkpoint_run", RUN_TABLE, RUN_KEY_COLS)),
                    List.of()),
            new TableSpec(
                    TOOL_INTENT_TABLE,
                    TOOL_INTENT_COLUMNS,
                    List.of("tenant_id", "user_id", "session_id",
                            "run_id", "batch_id", "call_index"),
                    List.of(new UniqueSpec(
                            "uk_ja_tool_intent_exec_key",
                            List.of("tenant_id", "user_id", "session_id", "execution_key"))),
                    List.of(sameNameFk("fk_ja_tool_intent_run", RUN_TABLE, RUN_KEY_COLS)),
                    List.of(new IndexSpec(
                            "idx_ja_tool_intent_state",
                            List.of("intent_state", "updated_at_ms")))),
            new TableSpec(
                    SUSPENSION_TABLE,
                    SUSPENSION_COLUMNS,
                    SUSPENSION_KEY_COLS,
                    List.of(),
                    List.of(sameNameFk("fk_ja_suspension_run", RUN_TABLE, RUN_KEY_COLS)),
                    List.of(new IndexSpec(
                            "idx_ja_suspension_runnable",
                            List.of("suspension_state", "ready_at_ms", "batch_id")))),
            new TableSpec(
                    SUSPENSION_ITEM_TABLE,
                    SUSPENSION_ITEM_COLUMNS,
                    List.of("tenant_id", "user_id", "session_id",
                            "run_id", "batch_id", "item_id"),
                    List.of(
                            new UniqueSpec(
                                    "uk_ja_suspension_item_ordinal",
                                    List.of("tenant_id", "user_id", "session_id",
                                            "run_id", "batch_id", "ordinal")),
                            new UniqueSpec(
                                    "uk_ja_suspension_item_opkey",
                                    List.of("tenant_id", "user_id", "session_id",
                                            "run_id", "batch_id", "operation_key"))),
                    List.of(sameNameFk(
                            "fk_ja_suspension_item_batch",
                            SUSPENSION_TABLE,
                            SUSPENSION_KEY_COLS)),
                    List.of(new IndexSpec(
                            "idx_ja_suspension_item_due",
                            List.of("item_state", "expires_at_ms")))),
            new TableSpec(
                    RUN_EVENT_TABLE,
                    RUN_EVENT_COLUMNS,
                    List.of("tenant_id", "user_id", "session_id", "run_id", "event_cursor"),
                    List.of(),
                    List.of(sameNameFk("fk_ja_run_event_run", RUN_TABLE, RUN_KEY_COLS)),
                    List.of(new IndexSpec(
                            "idx_ja_run_event_created",
                            List.of("created_at_ms")))));

    private static final Map<String, TableSpec> TABLES_BY_NAME = indexTables(TABLES);
    private static final List<String> ALL_TABLES = TABLES.stream().map(TableSpec::name).toList();

    private JdbcAgentSchema() {
    }

    /** Returns the immutable list of all 11 Ja 1.0 schema table names in FK-safe order. */
    static List<String> allTables() {
        return ALL_TABLES;
    }

    /**
     * Installs the clean-slate 11-table Ja 1.0 schema idempotently and verifies metadata before
     * recording {@code component='agent-store'} in {@code ja_schema_version}.
     *
     * <p>Any detected {@code 0.3.x} legacy table, incompatible pre-existing table definition, or
     * mismatched {@code ja_schema_version} row fails immediately with
     * {@link SessionStorageException} before dependent DDL executes. On MySQL, where DDL commits
     * implicitly, deferring the version upsert until verification succeeds prevents partial installs
     * from masquerading as valid schemas.
     */
    public static void install(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcTransactions.execute(dataSource, "install schema", connection -> {
            JdbcDialect dialect = JdbcDialect.detect(connection);
            boolean h2PostgresMode = JdbcDialect.h2PostgresMode(connection);
            rejectLegacyTables(connection, dialect);
            rejectIncompatibleExistingTables(connection, dialect);
            rejectMismatchedSchemaVersion(connection, dialect);
            for (TableSpec table : TABLES) {
                execute(connection, createTableSql(dialect, h2PostgresMode, table.name()));
            }
            for (TableSpec table : TABLES) {
                for (IndexSpec index : table.indexes()) {
                    ensureIndex(
                            connection,
                            dialect,
                            table.name(),
                            index.name(),
                            index.createSql(table.name()));
                }
            }
            verify(connection, false);
            upsertSchemaVersion(connection, System.currentTimeMillis());
            return null;
        });
    }

    /**
     * Renders a complete, deterministic DDL script for {@code dialect} directly from the same
     * declarative {@link TableSpec} metadata used by {@link #install(DataSource)}.
     *
     * <p>Includes {@code CREATE TABLE IF NOT EXISTS} statements, secondary indexes, and an
     * idempotent {@code ja_schema_version} seed statement for {@code component='agent-store'}.
     *
     * @param dialect target relational dialect
     * @return complete SQL script with LF newlines
     */
    public static String ddlScript(JdbcDialect dialect) {
        Objects.requireNonNull(dialect, "dialect");
        StringBuilder script = new StringBuilder(4096);
        script.append("-- Ja 1.0 Agent Store DDL (").append(dialect.name()).append(")\n");
        script.append("-- Component: ").append(COMPONENT)
                .append(", schema_version: ").append(CURRENT_SCHEMA_VERSION).append("\n\n");
        for (TableSpec table : TABLES) {
            String createSql = createTableSql(dialect, false, table.name());
            script.append(stripTrailingNewline(createSql)).append(";\n\n");
        }
        for (TableSpec table : TABLES) {
            for (IndexSpec index : table.indexes()) {
                String createSql = index.createSql(table.name());
                if (dialect.supportsCreateIndexIfNotExists()) {
                    int marker = createSql.indexOf("CREATE INDEX ");
                    createSql = createSql.substring(0, marker + "CREATE INDEX ".length())
                            + "IF NOT EXISTS "
                            + createSql.substring(marker + "CREATE INDEX ".length());
                } else {
                    script.append("-- MySQL index creation is non-idempotent; ")
                            .append("run once on a fresh schema.\n");
                }
                script.append(createSql).append(";\n");
            }
        }
        script.append('\n');
        script.append("-- Replace installed_at_ms (0) with deployment epoch millis if desired.\n");
        script.append(schemaVersionSeedSql(dialect)).append('\n');
        return script.toString();
    }

    /** Produces the dialect-specific idempotent seed upsert for {@code ja_schema_version}. */
    private static String schemaVersionSeedSql(JdbcDialect dialect) {
        return switch (dialect) {
            case H2 -> "MERGE INTO " + SCHEMA_VERSION_TABLE
                    + " (component, schema_version, installed_at_ms) KEY (component) VALUES ('"
                    + COMPONENT + "', " + CURRENT_SCHEMA_VERSION + ", 0);";
            case POSTGRESQL -> "INSERT INTO " + SCHEMA_VERSION_TABLE
                    + " (component, schema_version, installed_at_ms) VALUES ('"
                    + COMPONENT + "', " + CURRENT_SCHEMA_VERSION + ", 0)"
                    + " ON CONFLICT (component) DO UPDATE SET"
                    + " schema_version = EXCLUDED.schema_version,"
                    + " installed_at_ms = EXCLUDED.installed_at_ms;";
            case MYSQL -> "INSERT INTO " + SCHEMA_VERSION_TABLE
                    + " (component, schema_version, installed_at_ms) VALUES ('"
                    + COMPONENT + "', " + CURRENT_SCHEMA_VERSION + ", 0)"
                    + " ON DUPLICATE KEY UPDATE"
                    + " schema_version = VALUES(schema_version),"
                    + " installed_at_ms = VALUES(installed_at_ms);";
        };
    }

    /** Removes a single trailing newline so generated scripts append semicolons cleanly. */
    private static String stripTrailingNewline(String sql) {
        return sql.endsWith("\n") ? sql.substring(0, sql.length() - 1) : sql;
    }

    /**
     * Builds one {@code CREATE TABLE IF NOT EXISTS} DDL statement for the selected dialect.
     *
     * @param dialect detected SQL dialect
     * @param h2PostgresMode whether an H2 connection runs in PostgreSQL compatibility mode
     * @param table one of the ten Ja 1.0 schema table constants
     * @return complete DDL statement with deterministic LF newlines
     */
    static String createTableSql(JdbcDialect dialect, boolean h2PostgresMode, String table) {
        Objects.requireNonNull(dialect, "dialect");
        TableSpec spec = TABLES_BY_NAME.get(table);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown schema table: " + table);
        }
        StringBuilder sql = new StringBuilder(512);
        sql.append("CREATE TABLE IF NOT EXISTS ").append(spec.name()).append(" (\n");
        List<String> items = new ArrayList<>(
                spec.columns().size() + 1 + spec.uniqueConstraints().size()
                        + spec.foreignKeys().size());
        for (ColumnSpec column : spec.columns()) {
            items.add("    " + column.ddl(dialect, h2PostgresMode));
        }
        items.add("    PRIMARY KEY (" + String.join(", ", spec.primaryKey()) + ")");
        for (UniqueSpec unique : spec.uniqueConstraints()) {
            items.add("    CONSTRAINT " + unique.name()
                    + " UNIQUE (" + String.join(", ", unique.columns()) + ")");
        }
        for (ForeignKeySpec foreignKey : spec.foreignKeys()) {
            items.add("    CONSTRAINT " + foreignKey.name()
                    + " FOREIGN KEY (" + String.join(", ", foreignKey.fromColumns()) + ")"
                    + " REFERENCES " + foreignKey.referencedTable()
                    + " (" + String.join(", ", foreignKey.toColumns()) + ") ON DELETE CASCADE");
        }
        sql.append(String.join(",\n", items)).append("\n)");
        String tableOptions = dialect.tableOptions();
        if (!tableOptions.isEmpty()) {
            sql.append(tableOptions);
        }
        sql.append('\n');
        return sql.toString();
    }

    /**
     * Estimates the conservative worst-case MySQL 8.4 InnoDB {@code utf8mb4} byte length for every
     * primary key, unique constraint, and secondary index across all 10 tables.
     *
     * <p>Each {@code VARCHAR(N)} counts {@code 4 * N + 2} bytes (4 bytes per {@code utf8mb4}
     * code point plus the 2-byte length prefix), {@code BIGINT} counts 8 bytes, {@code INT} counts
     * 4 bytes, and every nullable column adds 1 null-indicator byte.
     */
    static Map<String, Integer> mysqlIndexKeyByteLengths() {
        Map<String, Integer> lengths = new LinkedHashMap<>();
        for (TableSpec table : TABLES) {
            lengths.put(
                    table.name() + ".PK",
                    estimateMysqlKeyBytes(table, table.primaryKey()));
            for (UniqueSpec unique : table.uniqueConstraints()) {
                lengths.put(
                        table.name() + "." + unique.name(),
                        estimateMysqlKeyBytes(table, unique.columns()));
            }
            for (IndexSpec index : table.indexes()) {
                lengths.put(
                        table.name() + "." + index.name(),
                        estimateMysqlKeyBytes(table, index.columns()));
            }
        }
        return Map.copyOf(lengths);
    }

    /** Computes the conservative MySQL InnoDB index key length in bytes for one column list. */
    private static int estimateMysqlKeyBytes(TableSpec table, List<String> keyColumns) {
        Map<String, ColumnSpec> byName = table.columnsByName();
        int total = 0;
        for (String name : keyColumns) {
            ColumnSpec column = byName.get(name);
            if (column == null) {
                throw new IllegalStateException(
                        "Unknown index column " + table.name() + "." + name);
            }
            total += switch (column.kind()) {
                case VARCHAR -> column.width() * JdbcDialect.MYSQL_UTF8MB4_BYTES_PER_CHAR + 2;
                case BIGINT -> 8;
                case INT -> 4;
                case LARGE_JSON, BINARY -> throw new IllegalStateException(
                        "Unbounded column cannot be indexed without prefix: "
                                + table.name() + "." + name);
                default -> throw new IllegalStateException(
                        "Unexpected column kind: " + column.kind());
            };
            if (column.nullable()) {
                total += 1;
            }
        }
        return total;
    }

    /**
     * Verifies all 11 tables, {@code ja_schema_version} compatibility, columns, nullability,
     * primary keys, unique constraints, composite foreign keys with {@code ON DELETE CASCADE},
     * secondary indexes, large-object capacities, absence of legacy {@code 0.3.x} tables, and
     * MySQL {@code utf8mb4_0900_bin} collations.
     *
     * @return {@code true} when the complete Ja 1.0 schema is usable
     * @throws SessionStorageException when the schema is absent, legacy, or mismatched
     */
    public static boolean verify(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection connection = dataSource.getConnection()) {
            verify(connection, true);
            return true;
        } catch (SQLException error) {
            throw JdbcTransactions.storage("verify schema", error);
        }
    }

    /** Verifies through an existing connection so installation validates before recording version. */
    private static void verify(Connection connection, boolean requireVersionRow)
            throws SQLException {
        JdbcDialect dialect = JdbcDialect.detect(connection);
        rejectLegacyTables(connection, dialect);
        Map<String, TableRef> resolved = new LinkedHashMap<>();
        for (TableSpec spec : TABLES) {
            TableRef tableRef = resolveTable(connection, dialect, spec.name());
            resolved.put(spec.name(), tableRef);
            Map<String, ColumnInfo> actualColumns = columns(connection, tableRef, spec.name());
            verifyColumnsAndNullability(actualColumns, spec, dialect);
            requirePrimaryKey(connection, tableRef, spec.name(), spec.primaryKey());
            for (UniqueSpec unique : spec.uniqueConstraints()) {
                requireIndex(
                        connection, tableRef, spec.name(), null, true, unique.columns());
            }
            for (IndexSpec index : spec.indexes()) {
                requireIndex(
                        connection,
                        tableRef,
                        spec.name(),
                        index.name(),
                        false,
                        index.columns());
            }
            for (ColumnSpec column : spec.columns()) {
                if (column.kind() == ColumnKind.LARGE_JSON) {
                    verifyLargeJsonColumn(
                            actualColumns, spec.name(), column.name(), dialect);
                } else if (column.kind() == ColumnKind.BINARY) {
                    verifyBinaryColumn(
                            connection, actualColumns, spec.name(), column.name(), dialect);
                }
            }
        }
        for (TableSpec spec : TABLES) {
            TableRef tableRef = resolved.get(spec.name());
            for (ForeignKeySpec foreignKey : spec.foreignKeys()) {
                TableRef referencedRef = resolved.get(foreignKey.referencedTable());
                requireForeignKey(
                        connection,
                        tableRef,
                        spec.name(),
                        referencedRef,
                        foreignKey.referencedTable(),
                        foreignKey.columns());
            }
        }
        if (dialect == JdbcDialect.MYSQL) {
            verifyMysqlExactIdentityCollation(connection, resolved);
        }
        verifySchemaVersionRow(connection, requireVersionRow);
    }

    /** Fails fast when an already-installed {@code ja_schema_version} row diverges from v1. */
    private static void rejectMismatchedSchemaVersion(Connection connection, JdbcDialect dialect)
            throws SQLException {
        if (findTable(connection, dialect, SCHEMA_VERSION_TABLE) == null) {
            return;
        }
        verifySchemaVersionRow(connection, false);
    }

    /** Checks the {@code agent-store} row in {@code ja_schema_version} against {@link #CURRENT_SCHEMA_VERSION}. */
    private static void verifySchemaVersionRow(Connection connection, boolean requireVersionRow)
            throws SQLException {
        String sql = "SELECT schema_version FROM " + SCHEMA_VERSION_TABLE
                + " WHERE component = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, COMPONENT);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    if (requireVersionRow) {
                        throw new SessionStorageException(
                                "Missing schema version row in " + SCHEMA_VERSION_TABLE
                                        + " for component '" + COMPONENT + "'",
                                null);
                    }
                    return;
                }
                int version = rows.getInt("schema_version");
                if (version != CURRENT_SCHEMA_VERSION) {
                    throw new SessionStorageException(
                            "Schema version mismatch for component '" + COMPONENT
                                    + "': expected " + CURRENT_SCHEMA_VERSION
                                    + " but found " + version,
                            null);
                }
            }
        }
    }

    /**
     * Portably records {@code (component, schema_version, installed_at_ms)} using
     * update-then-insert so H2 (default and compatibility modes), PostgreSQL, and MySQL behave
     * identically even under concurrent installs.
     */
    private static void upsertSchemaVersion(Connection connection, long installedAtMs)
            throws SQLException {
        String updateSql = "UPDATE " + SCHEMA_VERSION_TABLE
                + " SET schema_version = ?, installed_at_ms = ? WHERE component = ?";
        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
            update.setInt(1, CURRENT_SCHEMA_VERSION);
            update.setLong(2, installedAtMs);
            update.setString(3, COMPONENT);
            if (update.executeUpdate() == 1) {
                return;
            }
        }
        String insertSql = "INSERT INTO " + SCHEMA_VERSION_TABLE
                + " (component, schema_version, installed_at_ms) VALUES (?, ?, ?)";
        try (PreparedStatement insert = connection.prepareStatement(insertSql)) {
            insert.setString(1, COMPONENT);
            insert.setInt(2, CURRENT_SCHEMA_VERSION);
            insert.setLong(3, installedAtMs);
            insert.executeUpdate();
        } catch (SQLException error) {
            if (JdbcValues.isDuplicateKey(error)) {
                verifySchemaVersionRow(connection, true);
                return;
            }
            throw error;
        }
    }

    /** Fails immediately if any removed {@code 0.3.x} table exists in the active namespace. */
    private static void rejectLegacyTables(Connection connection, JdbcDialect dialect)
            throws SQLException {
        for (String legacyTable : LEGACY_TABLES) {
            if (findTable(connection, dialect, legacyTable) != null) {
                throw new SessionStorageException(
                        "Legacy 0.3.x schema table detected: " + legacyTable
                                + "; Ja 1.0 requires a clean-slate 10-table database",
                        null);
            }
        }
    }

    /** Rejects any pre-existing 1.0 table whose columns or primary key already diverge. */
    private static void rejectIncompatibleExistingTables(
            Connection connection, JdbcDialect dialect) throws SQLException {
        for (TableSpec spec : TABLES) {
            TableRef existing = findTable(connection, dialect, spec.name());
            if (existing == null) {
                continue;
            }
            Map<String, ColumnInfo> actualColumns = columns(connection, existing, spec.name());
            verifyColumnsAndNullability(actualColumns, spec, dialect);
            requirePrimaryKey(connection, existing, spec.name(), spec.primaryKey());
        }
    }

    /** Executes fixed DDL with a short-lived statement. */
    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Creates an index idempotently using dialect-appropriate syntax or metadata probing. */
    private static void ensureIndex(
            Connection connection,
            JdbcDialect dialect,
            String table,
            String index,
            String createSql) throws SQLException {
        if (!dialect.supportsCreateIndexIfNotExists()) {
            TableRef tableRef = resolveTable(connection, dialect, table);
            if (!indexExists(connection, tableRef, index)) {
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

    /**
     * Verifies every declared column is present and enforces bidirectional nullability where
     * declared: NOT NULL columns reject nullable definitions, while contractually nullable columns
     * ({@code requireNullable}) reject NOT NULL definitions with a dialect-specific migration hint.
     * Columns reporting {@link DatabaseMetaData#columnNullableUnknown} are never rejected.
     */
    private static void verifyColumnsAndNullability(
            Map<String, ColumnInfo> actual, TableSpec spec, JdbcDialect dialect) {
        for (ColumnSpec column : spec.columns()) {
            ColumnInfo info = actual.get(normalize(column.name()));
            if (info == null) {
                throw new SessionStorageException(
                        "Missing required column on " + spec.name() + ": " + column.name(),
                        null);
            }
            if (!column.nullable() && info.nullable()) {
                throw new SessionStorageException(
                        "Invalid nullable column on " + spec.name() + ": " + column.name()
                                + " must be NOT NULL",
                        null);
            }
            if (column.requireNullable() && !info.nullable() && !info.nullabilityUnknown()) {
                throw new SessionStorageException(
                        "Invalid NOT NULL column on " + spec.name() + ": " + column.name()
                                + " must be nullable; migrate with: "
                                + nullableMigrationHint(spec.name(), column, dialect),
                        null);
            }
        }
    }

    /** Builds an actionable, dialect-specific ALTER statement to allow NULL on a column. */
    private static String nullableMigrationHint(
            String table, ColumnSpec column, JdbcDialect dialect) {
        return switch (dialect) {
            case POSTGRESQL, H2 ->
                    "ALTER TABLE " + table + " ALTER COLUMN " + column.name() + " DROP NOT NULL";
            case MYSQL ->
                    "ALTER TABLE " + table + " MODIFY COLUMN " + column.name() + " "
                            + column.sqlType(dialect, false) + " NULL";
            default -> throw new IllegalStateException("Unexpected JDBC dialect: " + dialect);
        };
    }

    /** Requires a large-JSON column to use a dialect-appropriate unbounded large-object type. */
    private static void verifyLargeJsonColumn(
            Map<String, ColumnInfo> actual,
            String table,
            String column,
            JdbcDialect dialect) {
        ColumnInfo info = actual.get(normalize(column));
        if (info == null) {
            throw new SessionStorageException(
                    "Missing required column on " + table + ": " + column, null);
        }
        String type = normalizeType(info.typeName());
        boolean unboundedType = switch (dialect) {
            case H2 -> type.equals("character large object")
                    || type.equals("clob")
                    || type.equals("nclob")
                    || type.equals("text");
            case POSTGRESQL -> type.equals("text") || type.equals("jsonb");
            case MYSQL -> type.equals("longtext");
            default -> throw new IllegalStateException("Unexpected JDBC dialect: " + dialect);
        };
        boolean valid = unboundedType && hasSufficientLargeCapacity(
                info.typeName(), info.size(), dialect);
        if (!valid) {
            throw new SessionStorageException(
                    "Invalid large JSON column type on " + table + "." + column
                            + ": expected " + dialect.largeJsonType() + " with at least "
                            + MIN_LARGE_COLUMN_SIZE + " bytes or an unbounded declaration but found "
                            + info.typeName() + "(" + info.size() + ")",
                    null);
        }
    }

    /** Requires the attachment payload column to use a dialect-appropriate large binary type. */
    private static void verifyBinaryColumn(
            Connection connection,
            Map<String, ColumnInfo> actual,
            String table,
            String column,
            JdbcDialect dialect) throws SQLException {
        ColumnInfo info = actual.get(normalize(column));
        if (info == null) {
            throw new SessionStorageException(
                    "Missing required column on " + table + ": " + column, null);
        }
        String type = normalizeType(info.typeName());
        boolean unboundedType = isDialectProvenUnboundedBinaryType(type, dialect);
        boolean boundedBinaryType = switch (dialect) {
            case H2 -> type.equals("binary")
                    || type.equals("varbinary")
                    || type.equals("binary varying");
            case POSTGRESQL -> false;
            case MYSQL -> type.equals("binary")
                    || type.equals("varbinary")
                    || type.equals("tinyblob")
                    || type.equals("blob")
                    || type.equals("mediumblob");
            default -> throw new IllegalStateException("Unexpected JDBC dialect: " + dialect);
        };
        boolean valid = (unboundedType || boundedBinaryType)
                && hasSufficientLargeCapacity(info.typeName(), info.size(), dialect);
        if (!valid) {
            boolean h2PostgresMode = dialect == JdbcDialect.H2
                    && JdbcDialect.h2PostgresMode(connection);
            throw new SessionStorageException(
                    "Invalid binary attachment column type on " + table + "." + column
                            + ": expected " + dialect.binaryType(h2PostgresMode)
                            + " with at least " + MIN_LARGE_COLUMN_SIZE
                            + " bytes or an unbounded declaration but found "
                            + info.typeName() + "(" + info.size() + ")",
                    null);
        }
    }

    /**
     * Checks physical column capacity without trusting unknown sizes for bounded SQL types.
     *
     * <p>Unknown or non-positive driver capacities are accepted only for physical types which the
     * selected dialect proves unbounded. Bounded binary declarations must expose a measurable
     * capacity of at least {@link AttachmentLimits#DEFAULT_MAX_FILE_BYTES}.
     */
    static boolean hasSufficientLargeCapacity(String typeName, long size, JdbcDialect dialect) {
        if (size >= MIN_LARGE_COLUMN_SIZE) {
            return true;
        }
        return size <= 0L && isDialectProvenUnboundedType(normalizeType(typeName), dialect);
    }

    /** Returns whether the dialect proves that a physical type has no bounded declaration. */
    private static boolean isDialectProvenUnboundedType(String type, JdbcDialect dialect) {
        return isDialectProvenUnboundedBinaryType(type, dialect)
                || switch (dialect) {
                    case H2 -> type.equals("clob")
                            || type.equals("nclob")
                            || type.equals("character large object")
                            || type.equals("text");
                    case POSTGRESQL -> type.equals("text") || type.equals("jsonb");
                    case MYSQL -> type.equals("longtext");
                    default -> throw new IllegalStateException(
                            "Unexpected JDBC dialect: " + dialect);
                };
    }

    /** Returns whether the dialect proves that a binary physical type is unbounded. */
    private static boolean isDialectProvenUnboundedBinaryType(String type, JdbcDialect dialect) {
        return switch (dialect) {
            case H2 -> type.equals("blob") || type.equals("binary large object");
            case POSTGRESQL -> type.equals("bytea");
            case MYSQL -> type.equals("longblob");
            default -> throw new IllegalStateException("Unexpected JDBC dialect: " + dialect);
        };
    }

    /** Finds an index by name, or by uniqueness and ordered columns when name is null. */
    private static void requireIndex(
            Connection connection,
            TableRef tableRef,
            String table,
            String indexName,
            boolean unique,
            List<String> columns) throws SQLException {
        for (IndexInfo index : indexes(connection, tableRef)) {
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
            Connection connection,
            TableRef tableRef,
            String table,
            List<String> expectedColumns) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<String> actualFound = null;
        List<PrimaryKeyColumn> columns = new ArrayList<>();
        try (ResultSet rows = metadata.getPrimaryKeys(
                tableRef.catalog(), tableRef.schema(), tableRef.table())) {
            while (rows.next()) {
                if (!isExactTableIdentity(
                        rows, "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", tableRef)) {
                    continue;
                }
                String column = rows.getString("COLUMN_NAME");
                if (column != null) {
                    columns.add(new PrimaryKeyColumn(rows.getShort("KEY_SEQ"), normalize(column)));
                }
            }
        }
        if (!columns.isEmpty()) {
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
                            + String.join(",", expectedColumns) + ")",
                    null);
        }
        throw new SessionStorageException(
                "Invalid primary key on " + table + ": expected ("
                        + String.join(",", expectedColumns) + ") but found ("
                        + String.join(",", actualFound) + ")",
                null);
    }

    /** Requires an imported foreign key with exact source/target table identity, mapping, and CASCADE. */
    private static void requireForeignKey(
            Connection connection,
            TableRef tableRef,
            String table,
            TableRef referencedRef,
            String referencedTable,
            List<ForeignKeyColumn> expected) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        ActualForeignKey actualFound = null;
        Map<String, MutableForeignKey> grouped = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getImportedKeys(
                tableRef.catalog(), tableRef.schema(), tableRef.table())) {
            while (rows.next()) {
                if (!isExactTableIdentity(
                                rows,
                                "FKTABLE_CAT",
                                "FKTABLE_SCHEM",
                                "FKTABLE_NAME",
                                tableRef)
                        || !isExactTableIdentity(
                                rows,
                                "PKTABLE_CAT",
                                "PKTABLE_SCHEM",
                                "PKTABLE_NAME",
                                referencedRef)) {
                    continue;
                }
                String pkTable = rows.getString("PKTABLE_NAME");
                String fkColumn = rows.getString("FKCOLUMN_NAME");
                String pkColumn = rows.getString("PKCOLUMN_NAME");
                if (pkTable == null || fkColumn == null || pkColumn == null) {
                    continue;
                }
                String fkName = rows.getString("FK_NAME");
                String key = (fkName == null ? "" : fkName.toLowerCase(Locale.ROOT))
                        + "|" + normalize(rows.getString("PKTABLE_CAT"))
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
        String expectedDescription = describeForeignKey(expected) + " ON DELETE CASCADE";
        if (actualFound == null) {
            throw new SessionStorageException(
                    "Missing foreign key on " + table + " referencing " + referencedTable
                            + " in the current schema: expected (" + expectedDescription + ")",
                    null);
        }
        throw new SessionStorageException(
                "Invalid foreign key on " + table + " referencing " + referencedTable
                        + ": expected (" + expectedDescription + ") but found ("
                        + describeForeignKey(actualFound.columns()) + ") "
                        + describeDeleteRule(actualFound.deleteRule()),
                null);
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

    /** Compares metadata identifiers exactly while treating null and empty as absent. */
    private static boolean exactIdentifier(String actual, String expected) {
        return Objects.equals(actual == null ? "" : actual, expected == null ? "" : expected);
    }

    /** Checks returned metadata row identity against the resolved physical table identity. */
    private static boolean isExactTableIdentity(
            ResultSet rows,
            String catalogColumn,
            String schemaColumn,
            String tableColumn,
            TableRef expected) throws SQLException {
        return exactIdentifier(rows.getString(catalogColumn), expected.catalog())
                && exactIdentifier(rows.getString(schemaColumn), expected.schema())
                && exactIdentifier(rows.getString(tableColumn), expected.table());
    }

    /** Escapes JDBC metadata pattern wildcards so underscore table names match literally. */
    private static String escapePattern(String identifier, DatabaseMetaData metadata)
            throws SQLException {
        String escape = metadata.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) {
            escape = "\\";
        }
        StringBuilder escaped = new StringBuilder(identifier.length() + 4);
        for (int index = 0; index < identifier.length(); index++) {
            char character = identifier.charAt(index);
            if (character == '_' || character == '%' || escape.indexOf(character) >= 0) {
                escaped.append(escape);
            }
            escaped.append(character);
        }
        return escaped.toString();
    }

    /** Resolves one required table or fails closed when missing or ambiguous. */
    private static TableRef resolveTable(
            Connection connection, JdbcDialect dialect, String logicalTable) throws SQLException {
        TableRef found = findTable(connection, dialect, logicalTable);
        if (found == null) {
            String expectedPhysicalName = storedIdentifier(connection.getMetaData(), logicalTable);
            throw new SessionStorageException(
                    "Missing required table " + expectedPhysicalName + " in active schema",
                    null);
        }
        return found;
    }

    /**
     * Looks up one physical table in the connection's active namespace using driver identifier
     * storage rules, returning {@code null} when absent and failing on ambiguity.
     */
    private static TableRef findTable(
            Connection connection, JdbcDialect dialect, String logicalTable) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String currentCatalog = connection.getCatalog();
        String currentSchema = connection.getSchema();
        boolean catalogPresent = hasText(currentCatalog);
        boolean schemaPresent = hasText(currentSchema);
        if (dialect == JdbcDialect.H2 || dialect == JdbcDialect.POSTGRESQL) {
            if (!schemaPresent) {
                throw new SessionStorageException(
                        "Cannot resolve table " + logicalTable
                                + ": JDBC connection reports no active schema",
                        null);
            }
        } else if (!schemaPresent && !catalogPresent) {
            throw new SessionStorageException(
                    "Cannot resolve table " + logicalTable
                            + ": JDBC connection reports no active database namespace",
                    null);
        }
        String expectedPhysicalName = storedIdentifier(metadata, logicalTable);
        Map<TableRef, TableRef> matches = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getTables(null, null, null, null)) {
            while (rows.next()) {
                String candidate = rows.getString("TABLE_NAME");
                if (candidate == null || !candidate.equals(expectedPhysicalName)) {
                    continue;
                }
                TableRef ref = new TableRef(
                        rows.getString("TABLE_CAT"), rows.getString("TABLE_SCHEM"), candidate);
                if (inCurrentNamespace(ref, currentCatalog, currentSchema, dialect)) {
                    matches.putIfAbsent(ref, ref);
                }
            }
        }
        if (matches.isEmpty()) {
            return null;
        }
        if (matches.size() > 1) {
            throw new SessionStorageException(
                    "Ambiguous table in current schema: " + logicalTable
                            + " matches " + matches.keySet(),
                    null);
        }
        return matches.values().iterator().next();
    }

    /**
     * Converts one unquoted logical identifier into the driver's stored physical spelling.
     *
     * <p>JDBC metadata must report exactly one identifier storage convention; ambiguity fails
     * closed instead of falling back to case-insensitive matching.
     */
    private static String storedIdentifier(DatabaseMetaData metadata, String logicalIdentifier)
            throws SQLException {
        boolean upper = metadata.storesUpperCaseIdentifiers();
        boolean lower = metadata.storesLowerCaseIdentifiers();
        boolean mixed = metadata.storesMixedCaseIdentifiers();
        int conventions = (upper ? 1 : 0) + (lower ? 1 : 0) + (mixed ? 1 : 0);
        if (conventions != 1) {
            throw new SessionStorageException(
                    "Cannot determine JDBC identifier storage convention for physical table lookup",
                    null);
        }
        if (upper) {
            return logicalIdentifier.toUpperCase(Locale.ROOT);
        }
        if (lower) {
            return logicalIdentifier.toLowerCase(Locale.ROOT);
        }
        return logicalIdentifier;
    }

    /** Determines whether a metadata table belongs strictly to the connection's active namespace. */
    private static boolean inCurrentNamespace(
            TableRef candidate,
            String currentCatalog,
            String currentSchema,
            JdbcDialect dialect) {
        boolean catalogPresent = hasText(currentCatalog);
        boolean schemaPresent = hasText(currentSchema);
        if (catalogPresent && !exactIdentifier(candidate.catalog(), currentCatalog)) {
            return false;
        }
        if (schemaPresent) {
            if (hasText(candidate.schema())) {
                return exactIdentifier(candidate.schema(), currentSchema);
            }
            // MySQL reports databases as catalogs with a null schema while some drivers expose the
            // database through getSchema(); accept that exact pair only when both names agree.
            return dialect == JdbcDialect.MYSQL
                    && catalogPresent
                    && exactIdentifier(currentCatalog, currentSchema);
        }
        if (dialect == JdbcDialect.MYSQL) {
            return catalogPresent
                    && !hasText(candidate.schema())
                    && exactIdentifier(candidate.catalog(), currentCatalog);
        }
        return false;
    }

    /** Returns whether a nullable JDBC identifier contains non-blank text. */
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Returns whether a named index is visible through metadata for the resolved table. */
    private static boolean indexExists(Connection connection, TableRef tableRef, String indexName)
            throws SQLException {
        return indexes(connection, tableRef).stream()
                .anyMatch(index -> index.name().equalsIgnoreCase(indexName));
    }

    /** Reads and groups index columns in ordinal order for one exact physical table identity. */
    private static List<IndexInfo> indexes(Connection connection, TableRef tableRef)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<IndexInfo> result = new ArrayList<>();
        Map<String, MutableIndex> grouped = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getIndexInfo(
                tableRef.catalog(), tableRef.schema(), tableRef.table(), false, false)) {
            while (rows.next()) {
                String rowTable = rows.getString("TABLE_NAME");
                String rowCatalog = rows.getString("TABLE_CAT");
                String rowSchema = rows.getString("TABLE_SCHEM");
                if ((rowTable != null && !exactIdentifier(rowTable, tableRef.table()))
                        || (rowCatalog != null && !exactIdentifier(rowCatalog, tableRef.catalog()))
                        || (rowSchema != null && !exactIdentifier(rowSchema, tableRef.schema()))) {
                    continue;
                }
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
        return result;
    }

    /** Reads explicit column metadata for one exact table identity with an escaped table pattern. */
    private static Map<String, ColumnInfo> columns(
            Connection connection, TableRef tableRef, String table) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String pattern = escapePattern(tableRef.table(), metadata);
        Map<String, ColumnInfo> columns = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getColumns(
                tableRef.catalog(), tableRef.schema(), pattern, null)) {
            while (rows.next()) {
                if (!isExactTableIdentity(
                        rows, "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", tableRef)) {
                    continue;
                }
                String name = rows.getString("COLUMN_NAME");
                if (name == null) {
                    continue;
                }
                int nullability = rows.getInt("NULLABLE");
                boolean nullabilityUnknown =
                        rows.wasNull() || nullability == DatabaseMetaData.columnNullableUnknown;
                columns.putIfAbsent(
                        normalize(name),
                        new ColumnInfo(
                                name,
                                rows.getString("TYPE_NAME"),
                                rows.getInt("DATA_TYPE"),
                                rows.getLong("COLUMN_SIZE"),
                                !nullabilityUnknown
                                        && nullability == DatabaseMetaData.columnNullable,
                                nullabilityUnknown));
            }
        }
        if (columns.isEmpty()) {
            throw new SessionStorageException("Missing required table: " + table, null);
        }
        return columns;
    }

    /** Verifies every MySQL identity and key column resolves to {@code utf8mb4_0900_bin} NO PAD. */
    private static void verifyMysqlExactIdentityCollation(
            Connection connection, Map<String, TableRef> resolved) throws SQLException {
        String sql = "SELECT c.COLUMN_NAME, c.COLLATION_NAME, p.PAD_ATTRIBUTE "
                + "FROM INFORMATION_SCHEMA.COLUMNS c "
                + "LEFT JOIN INFORMATION_SCHEMA.COLLATIONS p "
                + "ON p.COLLATION_NAME = c.COLLATION_NAME "
                + "WHERE c.TABLE_SCHEMA = ? AND c.TABLE_NAME = ?";
        for (TableSpec spec : TABLES) {
            TableRef tableRef = resolved.get(spec.name());
            String schema = hasText(tableRef.schema())
                    ? tableRef.schema()
                    : hasText(tableRef.catalog())
                            ? tableRef.catalog()
                            : connection.getCatalog();
            Map<String, CollationRecord> collations = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, schema);
                statement.setString(2, tableRef.table());
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String column = rows.getString("COLUMN_NAME");
                        if (column != null) {
                            collations.put(
                                    normalize(column),
                                    new CollationRecord(
                                            rows.getString("COLLATION_NAME"),
                                            rows.getString("PAD_ATTRIBUTE")));
                        }
                    }
                }
            }
            if (collations.isEmpty()) {
                throw new SessionStorageException(
                        "Cannot verify MySQL identity collation for table: " + spec.name(), null);
            }
            for (ColumnSpec column : spec.columns()) {
                if (!isIdentityColumn(column.name())) {
                    continue;
                }
                CollationRecord info = collations.get(normalize(column.name()));
                if (info == null
                        || !isNoPadIdentityCollation(info.collationName(), info.padAttribute())) {
                    throw new SessionStorageException(
                            "Invalid MySQL identity column collation on "
                                    + spec.name() + "." + column.name()
                                    + ": expected no-pad binary collation utf8mb4_0900_bin but found "
                                    + (info == null ? null : info.collationName())
                                    + " (PAD_ATTRIBUTE="
                                    + (info == null ? null : info.padAttribute()) + ")",
                            null);
                }
            }
        }
    }

    /**
     * Accepts only the exact MySQL 8 binary identity collation with explicit {@code NO PAD}
     * semantics so trailing-space or linguistic equivalence never collapses distinct IDs.
     */
    static boolean isNoPadIdentityCollation(String collationName, String padAttribute) {
        return collationName != null
                && "utf8mb4_0900_bin".equals(collationName.toLowerCase(Locale.ROOT))
                && padAttribute != null
                && "NO PAD".equalsIgnoreCase(padAttribute.trim());
    }

    /** Returns whether a column participates in exact tenant, session, entity, component, or key identity. */
    private static boolean isIdentityColumn(String column) {
        String normalized = normalize(column);
        return normalized.equals("id")
                || normalized.equals("component")
                || normalized.endsWith("_id")
                || normalized.endsWith("_key");
    }

    /** Builds a lookup map of table definitions keyed by logical table name. */
    private static Map<String, TableSpec> indexTables(List<TableSpec> tables) {
        Map<String, TableSpec> map = new LinkedHashMap<>();
        for (TableSpec table : tables) {
            map.put(table.name(), table);
        }
        return Map.copyOf(map);
    }

    private static ColumnSpec varchar(String name, int width, boolean nullable) {
        return new ColumnSpec(name, ColumnKind.VARCHAR, width, nullable, false, null);
    }

    /** Declares a VARCHAR column that runtime writes contractually require to allow NULL. */
    private static ColumnSpec varcharRequiredNullable(String name, int width) {
        return new ColumnSpec(name, ColumnKind.VARCHAR, width, true, true, null);
    }

    private static ColumnSpec bigint(String name, boolean nullable) {
        return new ColumnSpec(name, ColumnKind.BIGINT, 0, nullable, false, null);
    }

    private static ColumnSpec bigintWithDefault(String name, String defaultValue) {
        return new ColumnSpec(name, ColumnKind.BIGINT, 0, false, false, defaultValue);
    }

    private static ColumnSpec integer(String name, boolean nullable) {
        return new ColumnSpec(name, ColumnKind.INT, 0, nullable, false, null);
    }

    private static ColumnSpec largeJson(String name, boolean nullable) {
        return new ColumnSpec(name, ColumnKind.LARGE_JSON, 0, nullable, false, null);
    }

    private static ColumnSpec binary(String name, boolean nullable) {
        return new ColumnSpec(name, ColumnKind.BINARY, 0, nullable, false, null);
    }

    private static ForeignKeySpec sameNameFk(
            String name, String referencedTable, List<String> columns) {
        List<ForeignKeyColumn> mappings = columns.stream()
                .map(column -> new ForeignKeyColumn(column, column))
                .toList();
        return new ForeignKeySpec(name, referencedTable, mappings);
    }

    /** Physical column families mapped onto dialect-specific DDL types. */
    private enum ColumnKind {
        VARCHAR,
        BIGINT,
        INT,
        LARGE_JSON,
        BINARY
    }

    /** Declarative column specification shared by DDL generation, verification, and key sizing. */
    private record ColumnSpec(
            String name,
            ColumnKind kind,
            int width,
            boolean nullable,
            boolean requireNullable,
            String defaultValue) {
        private ColumnSpec {
            if (requireNullable && !nullable) {
                throw new IllegalArgumentException(
                        "Column " + name + " cannot require nullable when declared NOT NULL");
            }
        }

        /** Renders this column's portable SQL type declaration for the target dialect. */
        private String sqlType(JdbcDialect dialect, boolean h2PostgresMode) {
            return switch (kind) {
                case VARCHAR -> "VARCHAR(" + width + ")";
                case BIGINT -> "BIGINT";
                case INT -> "INT";
                case LARGE_JSON -> dialect.largeJsonType();
                case BINARY -> dialect.binaryType(h2PostgresMode);
                default -> throw new IllegalStateException("Unexpected column kind: " + kind);
            };
        }

        /** Renders this column's portable SQL declaration for the target dialect. */
        private String ddl(JdbcDialect dialect, boolean h2PostgresMode) {
            StringBuilder definition = new StringBuilder(64);
            definition.append(name).append(' ').append(sqlType(dialect, h2PostgresMode));
            if (!nullable) {
                definition.append(" NOT NULL");
            }
            if (defaultValue != null) {
                definition.append(" DEFAULT ").append(defaultValue);
            }
            return definition.toString();
        }
    }

    /** Declarative unique constraint specification. */
    private record UniqueSpec(String name, List<String> columns) {
        private UniqueSpec {
            columns = List.copyOf(columns);
        }
    }

    /** Declarative non-unique secondary index specification. */
    private record IndexSpec(String name, List<String> columns) {
        private IndexSpec {
            columns = List.copyOf(columns);
        }

        /** Builds the portable CREATE INDEX statement for H2, PostgreSQL, or MySQL. */
        private String createSql(String table) {
            return "CREATE INDEX " + name + " ON " + table + " ("
                    + String.join(", ", columns) + ")";
        }
    }

    /** Declarative composite foreign key specification enforcing ON DELETE CASCADE. */
    private record ForeignKeySpec(
            String name, String referencedTable, List<ForeignKeyColumn> columns) {
        private ForeignKeySpec {
            columns = List.copyOf(columns);
        }

        private List<String> fromColumns() {
            return columns.stream().map(ForeignKeyColumn::fromColumn).toList();
        }

        private List<String> toColumns() {
            return columns.stream().map(ForeignKeyColumn::toColumn).toList();
        }
    }

    /** Complete declarative specification for one Ja 1.0 schema table. */
    private record TableSpec(
            String name,
            List<ColumnSpec> columns,
            List<String> primaryKey,
            List<UniqueSpec> uniqueConstraints,
            List<ForeignKeySpec> foreignKeys,
            List<IndexSpec> indexes) {
        private TableSpec {
            columns = List.copyOf(columns);
            primaryKey = List.copyOf(primaryKey);
            uniqueConstraints = List.copyOf(uniqueConstraints);
            foreignKeys = List.copyOf(foreignKeys);
            indexes = List.copyOf(indexes);
        }

        private Map<String, ColumnSpec> columnsByName() {
            Map<String, ColumnSpec> byName = new LinkedHashMap<>();
            for (ColumnSpec column : columns) {
                byName.put(column.name(), column);
            }
            return byName;
        }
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
            String name,
            String typeName,
            int dataType,
            long size,
            boolean nullable,
            boolean nullabilityUnknown) {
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

    /** MySQL column collation metadata paired with its comparator padding attribute. */
    private record CollationRecord(String collationName, String padAttribute) {
    }

    /** Actual JDBC metadata table identity. */
    private record TableRef(String catalog, String schema, String table) {
    }
}
