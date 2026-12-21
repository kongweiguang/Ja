/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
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
 * Idempotent relational schema owner for the JDBC session repository adapter.
 *
 * <p>Every table is physically partitioned by {@code (tenant_id, user_id)} and every primary or
 * foreign key includes that partition so equal session/entry/operation identifiers can never
 * collide across tenant boundaries.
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

    private static final String SESSION_COLUMNS =
            "id, tenant_id, user_id, version, tip_entry_id, title, metadata_json, "
                    + "created_at_ms, updated_at_ms";
    private static final String ENTRY_COLUMNS =
            "tenant_id, user_id, id, session_id, parent_id, revision, entry_type, payload_json, "
                    + "created_at_ms";
    private static final String OPERATION_COLUMNS =
            "tenant_id, user_id, session_id, operation_key, run_id, created_at_ms";

    private static final List<String> SESSION_PRIMARY_KEY = List.of("tenant_id", "user_id", "id");
    private static final List<String> ENTRY_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "id");
    private static final List<String> OPERATION_PRIMARY_KEY =
            List.of("tenant_id", "user_id", "session_id", "operation_key");
    private static final List<ForeignKeyColumn> ENTRY_SESSION_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "id"));
    private static final List<ForeignKeyColumn> OPERATION_SESSION_FOREIGN_KEY = List.of(
            new ForeignKeyColumn("tenant_id", "tenant_id"),
            new ForeignKeyColumn("user_id", "user_id"),
            new ForeignKeyColumn("session_id", "id"));

    private static final String CREATE_SESSION_TABLE =
            """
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
    private static final String CREATE_ENTRY_TABLE =
            """
            CREATE TABLE IF NOT EXISTS ja_session_entry (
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
                    FOREIGN KEY (tenant_id, user_id, session_id)
                    REFERENCES ja_session (tenant_id, user_id, id) ON DELETE CASCADE
            )
            """;
    private static final String CREATE_OPERATION_TABLE =
            """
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
    private static final String CREATE_SESSION_INDEX =
            "CREATE INDEX idx_ja_session_tenant_user_updated ON ja_session "
                    + "(tenant_id, user_id, updated_at_ms)";
    private static final String CREATE_ENTRY_INDEX =
            "CREATE INDEX idx_ja_session_entry_session_parent ON ja_session_entry "
                    + "(tenant_id, user_id, session_id, parent_id)";

    /** Creates the schema and its indexes when absent; repeated installation is safe. */
    public static void install(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        JdbcTransactions.execute(dataSource, "install schema", connection -> {
            execute(connection, CREATE_SESSION_TABLE);
            execute(connection, CREATE_ENTRY_TABLE);
            execute(connection, CREATE_OPERATION_TABLE);
            ensureIndex(connection, SESSION_TABLE, "idx_ja_session_tenant_user_updated", CREATE_SESSION_INDEX);
            ensureIndex(connection, ENTRY_TABLE, "idx_ja_session_entry_session_parent", CREATE_ENTRY_INDEX);
            verify(connection);
            return null;
        });
    }

    /**
     * Verifies required tables, explicit columns, indexes, tenant-scoped primary keys, composite
     * session foreign keys, and the entry revision uniqueness rule.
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
        verifyColumns(connection, SESSION_TABLE, SESSION_COLUMNS);
        verifyColumns(connection, ENTRY_TABLE, ENTRY_COLUMNS);
        verifyColumns(connection, OPERATION_TABLE, OPERATION_COLUMNS);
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
        requireForeignKey(connection, ENTRY_TABLE, SESSION_TABLE, ENTRY_SESSION_FOREIGN_KEY);
        requireForeignKey(connection, OPERATION_TABLE, SESSION_TABLE, OPERATION_SESSION_FOREIGN_KEY);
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

    /** Checks a relation through its explicit projection, which also validates every required column. */
    private static void verifyColumns(Connection connection, String table, String columns) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet ignored = statement.executeQuery(
                        "SELECT " + columns + " FROM " + table + " WHERE 1 = 0")) {
            // Executing the projection is the portable column check; no rows are required.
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
                "Missing or invalid index on " + table + ": " + String.join(",", columns), null);
    }

    /** Requires the primary key columns to match the tenant-scoped definition in exact order. */
    private static void requirePrimaryKey(
            Connection connection, String table, List<String> expectedColumns) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<String> actualFound = null;
        for (TableRef tableRef : tables(metadata, table)) {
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

    /** Requires an imported foreign key with the exact tenant-scoped composite column mapping. */
    private static void requireForeignKey(
            Connection connection,
            String table,
            String referencedTable,
            List<ForeignKeyColumn> expected) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<ForeignKeyColumn> actualFound = null;
        for (TableRef tableRef : tables(metadata, table)) {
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
                    foreignKey.columns.add(new PositionedForeignKeyColumn(
                            rows.getShort("KEY_SEQ"), normalize(fkColumn), normalize(pkColumn)));
                }
            }
            for (MutableForeignKey foreignKey : grouped.values()) {
                List<ForeignKeyColumn> actual = foreignKey.freeze();
                if (sameForeignKey(actual, expected)) {
                    return;
                }
                actualFound = actual;
            }
        }
        String expectedDescription = describeForeignKey(expected);
        if (actualFound == null) {
            throw new SessionStorageException(
                    "Missing foreign key on " + table + " referencing " + referencedTable
                            + ": expected (" + expectedDescription + ")", null);
        }
        throw new SessionStorageException(
                "Invalid foreign key on " + table + " referencing " + referencedTable
                        + ": expected (" + expectedDescription + ") but found ("
                        + describeForeignKey(actualFound) + ")", null);
    }

    /** Compares composite foreign key mappings independent of column order while rejecting extras. */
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

    /** Normalizes catalog identifiers for case-insensitive comparison across supported databases. */
    private static String normalize(String identifier) {
        return identifier == null ? "" : identifier.toLowerCase(Locale.ROOT);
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
        List<TableRef> tables = tables(metadata, table);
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

    /** Resolves actual catalog/schema/table spelling before requesting index metadata. */
    private static List<TableRef> tables(DatabaseMetaData metadata, String table) throws SQLException {
        List<TableRef> result = new ArrayList<>();
        try (ResultSet rows = metadata.getTables(null, null, null, null)) {
            while (rows.next()) {
                String candidate = rows.getString("TABLE_NAME");
                if (candidate != null && candidate.equalsIgnoreCase(table)) {
                    result.add(new TableRef(
                            rows.getString("TABLE_CAT"), rows.getString("TABLE_SCHEM"), candidate));
                }
            }
        }
        return result;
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

    /** Mutable accumulator for one imported foreign key while reading metadata rows. */
    private static final class MutableForeignKey {
        private final List<PositionedForeignKeyColumn> columns = new ArrayList<>();

        /** Freezes columns in KEY_SEQ order as normalized source-to-target mappings. */
        private List<ForeignKeyColumn> freeze() {
            return columns.stream()
                    .sorted(Comparator.comparingInt(PositionedForeignKeyColumn::position))
                    .map(column -> new ForeignKeyColumn(column.fromColumn(), column.toColumn()))
                    .toList();
        }
    }

    /** Positioned foreign key column mapping used only while sorting metadata rows. */
    private record PositionedForeignKeyColumn(short position, String fromColumn, String toColumn) {
    }

    /** Normalized source-to-target column mapping of one imported foreign key. */
    private record ForeignKeyColumn(String fromColumn, String toColumn) {
    }

    /** Actual JDBC metadata table identity. */
    private record TableRef(String catalog, String schema, String table) {
    }
}
