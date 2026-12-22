/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import javax.sql.DataSource;

/**
 * Idempotent installer and shared JDBC helpers for the single {@code ja_skill} table.
 *
 * <p>Standard ANSI SQL is used for H2 and PostgreSQL while MySQL/MariaDB explicitly declares
 * {@code LONGTEXT} and {@code utf8mb4_0900_bin} {@code NO PAD} collation so distinct tenant,
 * namespace, and skill identifiers never collapse under case-insensitive or {@code PAD SPACE}
 * comparisons, matching {@code JdbcAgentSchema}.
 *
 * @author kongweiguang
 */
public final class JdbcSkillSchema {
    /** Table name storing tenant- and namespace-partitioned skills. */
    public static final String TABLE_NAME = "ja_skill";

    private static final List<String> REQUIRED_COLUMNS = List.of(
            "tenant_id",
            "namespace",
            "name",
            "description",
            "body",
            "disable_model_invocation",
            "updated_at");
    private static final List<String> IDENTITY_COLUMNS = List.of("tenant_id", "namespace", "name");

    private static final String CREATE_TABLE_STANDARD = """
            CREATE TABLE IF NOT EXISTS ja_skill (
                tenant_id VARCHAR(128) NOT NULL,
                namespace VARCHAR(128) NOT NULL,
                name VARCHAR(64) NOT NULL,
                description VARCHAR(1024) NOT NULL,
                body TEXT NOT NULL,
                disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (tenant_id, namespace, name)
            )
            """;

    private static final String CREATE_TABLE_MYSQL = """
            CREATE TABLE IF NOT EXISTS ja_skill (
                tenant_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                namespace VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                name VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                description VARCHAR(1024) NOT NULL,
                body LONGTEXT NOT NULL,
                disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (tenant_id, namespace, name)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin
            """;

    private static final String MYSQL_COLLATION_QUERY =
            "SELECT c.COLUMN_NAME, c.COLLATION_NAME, p.PAD_ATTRIBUTE "
                    + "FROM INFORMATION_SCHEMA.COLUMNS c "
                    + "LEFT JOIN INFORMATION_SCHEMA.COLLATIONS p "
                    + "ON p.COLLATION_NAME = c.COLLATION_NAME "
                    + "WHERE c.TABLE_SCHEMA = ? AND c.TABLE_NAME = ?";

    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);

    /** Utility class; not intended for instantiation. */
    private JdbcSkillSchema() {
    }

    /**
     * Installs the {@code ja_skill} table if it does not already exist and verifies its columns,
     * primary key, and MySQL {@code utf8mb4_0900_bin} {@code NO PAD} identity collations inside
     * an explicit transaction boundary.
     *
     * @param dataSource target JDBC data source
     * @throws SkillSourceException if schema installation or metadata verification fails
     */
    public static void install(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String product = connection.getMetaData().getDatabaseProductName();
                try (Statement statement = connection.createStatement()) {
                    statement.execute(createTableSql(product));
                }
                verifySchema(connection, product);
                connection.commit();
            } catch (SQLException | RuntimeException error) {
                rollbackQuietly(connection, error);
                throw error;
            } finally {
                restoreAutoCommitQuietly(connection, originalAutoCommit);
            }
        } catch (SQLException error) {
            throw new SkillSourceException(safeSqlMessage("install ja_skill schema", error), error);
        }
    }

    /**
     * Selects the {@code CREATE TABLE IF NOT EXISTS ja_skill} DDL for the given database product.
     *
     * <p>MySQL and MariaDB require {@code LONGTEXT} and explicit {@code utf8mb4_0900_bin} binary
     * collation on all identity columns as well as the table default charset.
     */
    static String createTableSql(String productName) {
        return isMysqlFamily(productName) ? CREATE_TABLE_MYSQL : CREATE_TABLE_STANDARD;
    }

    /** Returns whether the JDBC database product name identifies MySQL or MariaDB. */
    static boolean isMysqlFamily(String productName) {
        String normalized = productName == null ? "" : productName.toLowerCase(Locale.ROOT);
        return normalized.contains("mysql") || normalized.contains("mariadb");
    }

    /**
     * Accepts only the exact MySQL 8 binary identity collation with explicit {@code NO PAD}
     * semantics so trailing-space or linguistic equivalence never collapses distinct keys.
     */
    static boolean isNoPadIdentityCollation(String collationName, String padAttribute) {
        return collationName != null
                && "utf8mb4_0900_bin".equals(collationName.toLowerCase(Locale.ROOT))
                && padAttribute != null
                && "NO PAD".equalsIgnoreCase(padAttribute.trim());
    }

    /** Verifies required columns, NOT NULL constraints, primary key order, and MySQL collation. */
    private static void verifySchema(Connection connection, String productName) throws SQLException {
        boolean mysql = isMysqlFamily(productName);
        TableRef tableRef = resolveTable(connection, mysql);
        verifyColumns(connection, tableRef);
        verifyPrimaryKey(connection, tableRef);
        if (mysql) {
            verifyMysqlExactIdentityCollation(connection, tableRef);
        }
    }

    /** Resolves the physical {@code ja_skill} table within the connection's active namespace. */
    private static TableRef resolveTable(Connection connection, boolean mysql) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String currentCatalog = connection.getCatalog();
        String currentSchema = connection.getSchema();
        String expectedName = storedIdentifier(metadata, TABLE_NAME);
        Map<TableRef, TableRef> matches = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getTables(null, null, null, null)) {
            while (rows.next()) {
                String candidate = rows.getString("TABLE_NAME");
                if (candidate == null || !candidate.equals(expectedName)) {
                    continue;
                }
                TableRef ref = new TableRef(
                        rows.getString("TABLE_CAT"), rows.getString("TABLE_SCHEM"), candidate);
                if (inCurrentNamespace(ref, currentCatalog, currentSchema, mysql)) {
                    matches.putIfAbsent(ref, ref);
                }
            }
        }
        if (matches.isEmpty()) {
            throw new SkillSourceException("Missing required table " + expectedName + " in active schema");
        }
        if (matches.size() > 1) {
            throw new SkillSourceException(
                    "Ambiguous table in current schema: " + TABLE_NAME + " matches " + matches.keySet());
        }
        return matches.values().iterator().next();
    }

    /** Ensures every required column exists on {@code ja_skill} and enforces {@code NOT NULL}. */
    private static void verifyColumns(Connection connection, TableRef tableRef) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String pattern = escapePattern(tableRef.table(), metadata);
        Map<String, Boolean> nullableByColumn = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getColumns(
                tableRef.catalog(), tableRef.schema(), pattern, null)) {
            while (rows.next()) {
                if (!isExactTableIdentity(rows, "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", tableRef)) {
                    continue;
                }
                String columnName = rows.getString("COLUMN_NAME");
                if (columnName != null) {
                    nullableByColumn.putIfAbsent(
                            normalize(columnName),
                            rows.getInt("NULLABLE") == DatabaseMetaData.columnNullable);
                }
            }
        }
        for (String required : REQUIRED_COLUMNS) {
            Boolean nullable = nullableByColumn.get(required);
            if (nullable == null) {
                throw new SkillSourceException("Missing required column on " + TABLE_NAME + ": " + required);
            }
            if (nullable) {
                throw new SkillSourceException(
                        "Invalid nullable column on " + TABLE_NAME + ": " + required + " must be NOT NULL");
            }
        }
    }

    /** Requires the composite primary key to match {@code (tenant_id, namespace, name)} in order. */
    private static void verifyPrimaryKey(Connection connection, TableRef tableRef) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<PrimaryKeyColumn> columns = new ArrayList<>();
        try (ResultSet rows = metadata.getPrimaryKeys(
                tableRef.catalog(), tableRef.schema(), tableRef.table())) {
            while (rows.next()) {
                if (!isExactTableIdentity(rows, "TABLE_CAT", "TABLE_SCHEM", "TABLE_NAME", tableRef)) {
                    continue;
                }
                String column = rows.getString("COLUMN_NAME");
                if (column != null) {
                    columns.add(new PrimaryKeyColumn(rows.getShort("KEY_SEQ"), normalize(column)));
                }
            }
        }
        if (columns.isEmpty()) {
            throw new SkillSourceException(
                    "Missing primary key on " + TABLE_NAME + ": expected ("
                            + String.join(",", IDENTITY_COLUMNS) + ")");
        }
        List<String> actual = columns.stream()
                .sorted(Comparator.comparingInt(PrimaryKeyColumn::position))
                .map(PrimaryKeyColumn::column)
                .toList();
        if (!actual.equals(IDENTITY_COLUMNS)) {
            throw new SkillSourceException(
                    "Invalid primary key on " + TABLE_NAME + ": expected ("
                            + String.join(",", IDENTITY_COLUMNS) + ") but found ("
                            + String.join(",", actual) + ")");
        }
    }

    /** Verifies {@code tenant_id}, {@code namespace}, and {@code name} use {@code utf8mb4_0900_bin} NO PAD. */
    private static void verifyMysqlExactIdentityCollation(Connection connection, TableRef tableRef)
            throws SQLException {
        String schema = hasText(tableRef.schema())
                ? tableRef.schema()
                : hasText(tableRef.catalog())
                        ? tableRef.catalog()
                        : connection.getCatalog();
        Map<String, CollationRecord> collations = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(MYSQL_COLLATION_QUERY)) {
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
            throw new SkillSourceException(
                    "Cannot verify MySQL identity collation for table: " + TABLE_NAME);
        }
        for (String column : IDENTITY_COLUMNS) {
            CollationRecord info = collations.get(column);
            if (info == null || !isNoPadIdentityCollation(info.collationName(), info.padAttribute())) {
                throw new SkillSourceException(
                        "Invalid MySQL identity column collation on " + TABLE_NAME + "." + column
                                + ": expected no-pad binary collation utf8mb4_0900_bin but found "
                                + (info == null ? null : info.collationName())
                                + " (PAD_ATTRIBUTE="
                                + (info == null ? null : info.padAttribute()) + ")");
            }
        }
    }

    /** Converts a logical lowercase identifier into the driver's stored identifier casing. */
    private static String storedIdentifier(DatabaseMetaData metadata, String logicalIdentifier)
            throws SQLException {
        boolean upper = metadata.storesUpperCaseIdentifiers();
        boolean lower = metadata.storesLowerCaseIdentifiers();
        boolean mixed = metadata.storesMixedCaseIdentifiers();
        int conventions = (upper ? 1 : 0) + (lower ? 1 : 0) + (mixed ? 1 : 0);
        if (conventions != 1) {
            throw new SkillSourceException(
                    "Cannot determine JDBC identifier storage convention for physical table lookup");
        }
        if (upper) {
            return logicalIdentifier.toUpperCase(Locale.ROOT);
        }
        if (lower) {
            return logicalIdentifier.toLowerCase(Locale.ROOT);
        }
        return logicalIdentifier;
    }

    /** Filters metadata candidates strictly to the connection's active catalog or schema. */
    private static boolean inCurrentNamespace(
            TableRef candidate, String currentCatalog, String currentSchema, boolean mysql) {
        boolean catalogPresent = hasText(currentCatalog);
        boolean schemaPresent = hasText(currentSchema);
        if (catalogPresent && !exactIdentifier(candidate.catalog(), currentCatalog)) {
            return false;
        }
        if (schemaPresent) {
            if (hasText(candidate.schema())) {
                return exactIdentifier(candidate.schema(), currentSchema);
            }
            // MySQL reports databases as catalogs with a null schema while some drivers mirror the
            // database in getSchema(); accept that pair only when both names match exactly.
            return mysql && catalogPresent && exactIdentifier(currentCatalog, currentSchema);
        }
        if (mysql) {
            return catalogPresent
                    && !hasText(candidate.schema())
                    && exactIdentifier(candidate.catalog(), currentCatalog);
        }
        return false;
    }

    /** Escapes JDBC metadata pattern wildcards so {@code ja_skill} matches literally. */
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

    private static boolean exactIdentifier(String actual, String expected) {
        return Objects.equals(actual == null ? "" : actual, expected == null ? "" : expected);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String normalize(String identifier) {
        return identifier == null ? "" : identifier.toLowerCase(Locale.ROOT);
    }

    /** Returns a fresh UTC calendar per JDBC call to avoid shared mutable state and timezone drift. */
    static Calendar utcCalendar() {
        return Calendar.getInstance(UTC);
    }

    /** Formats a safe SQL error summary without exposing connection strings or credentials. */
    static String safeSqlMessage(String action, SQLException error) {
        String sqlState = error.getSQLState();
        String state = sqlState == null || sqlState.isBlank() ? "unknown" : sqlState;
        return "Failed to " + action + " (sqlState=" + state + ", errorCode=" + error.getErrorCode() + ")";
    }

    /** Rolls back without hiding the triggering persistence or schema verification failure. */
    static void rollbackQuietly(Connection connection, Throwable primary) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            primary.addSuppressed(rollbackError);
        }
    }

    /** Restores pooled connection auto-commit state cleanly. */
    static void restoreAutoCommitQuietly(Connection connection, boolean originalAutoCommit) {
        try {
            if (connection.getAutoCommit() != originalAutoCommit) {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ignored) {
            // Connection may already be broken; avoid masking the primary outcome.
        }
    }

    /** One primary key column and its one-based ordinal position. */
    private record PrimaryKeyColumn(short position, String column) {
    }

    /** MySQL column collation metadata paired with its comparator padding attribute. */
    private record CollationRecord(String collationName, String padAttribute) {
    }

    /** Actual JDBC metadata table identity. */
    private record TableRef(String catalog, String schema, String table) {
    }
}
