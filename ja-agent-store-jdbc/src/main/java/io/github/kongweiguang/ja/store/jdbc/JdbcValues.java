/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Shared portable JDBC parameter binding, large-object reading, timestamp conversion, and digest
 * helpers reused by the subpackage DAOs.
 *
 * @author kongweiguang
 */
public final class JdbcValues {
    private static final int IO_BUFFER_SIZE = 8192;

    private JdbcValues() {
    }

    /** Binds {@code (tenant_id, user_id, session_id)} starting at {@code index}. */
    public static void bindSessionKey(PreparedStatement statement, int index, SessionKey key)
            throws SQLException {
        Objects.requireNonNull(key, "key");
        statement.setString(index, key.tenantId());
        statement.setString(index + 1, key.userId());
        statement.setString(index + 2, key.sessionId());
    }

    /** Binds {@code (tenant_id, user_id, session_id, run_id)} starting at {@code index}. */
    public static void bindRunKey(PreparedStatement statement, int index, RunKey key)
            throws SQLException {
        Objects.requireNonNull(key, "key");
        bindSessionKey(statement, index, key.sessionKey());
        statement.setString(index + 3, key.runId());
    }

    /** Reads the canonical {@code (tenant_id, user_id, session_id)} prefix from a row. */
    public static SessionKey readSessionKey(ResultSet row) throws SQLException {
        return new SessionKey(
                row.getString("tenant_id"),
                row.getString("user_id"),
                row.getString("session_id"));
    }

    /** Reads the canonical {@code (tenant_id, user_id, session_id, run_id)} prefix from a row. */
    public static RunKey readRunKey(ResultSet row) throws SQLException {
        return new RunKey(readSessionKey(row), row.getString("run_id"));
    }

    /** Sets a nullable {@code VARCHAR} or unbounded text parameter portably. */
    public static void setNullableString(PreparedStatement statement, int index, String value)
            throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value);
        }
    }

    /** Sets a nullable {@code BIGINT} parameter portably. */
    public static void setNullableLong(PreparedStatement statement, int index, Long value)
            throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    /** Reads a nullable {@code BIGINT} column without coercing SQL {@code NULL} to zero. */
    public static Long getNullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    /** Sets a nullable epoch-millisecond UTC timestamp parameter. */
    public static void setNullableInstantMs(PreparedStatement statement, int index, Instant value)
            throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value.toEpochMilli());
        }
    }

    /** Reads a nullable epoch-millisecond UTC timestamp column. */
    public static Instant getNullableInstantMs(ResultSet row, String column) throws SQLException {
        Long value = getNullableLong(row, column);
        return value == null ? null : Instant.ofEpochMilli(value);
    }

    /** Reads a required epoch-millisecond UTC timestamp column. */
    public static Instant getInstantMs(ResultSet row, String column) throws SQLException {
        return Instant.ofEpochMilli(row.getLong(column));
    }

    /** Reads a CLOB/TEXT/LONGTEXT column portably without leaking open character streams. */
    public static String readLargeText(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        if (value != null) {
            return value;
        }
        try (Reader reader = row.getCharacterStream(column)) {
            if (reader == null) {
                return null;
            }
            StringBuilder builder = new StringBuilder();
            char[] buffer = new char[IO_BUFFER_SIZE];
            int count;
            while ((count = reader.read(buffer)) >= 0) {
                builder.append(buffer, 0, count);
            }
            return builder.toString();
        } catch (IOException error) {
            throw new SQLException("Failed to read large text column", error);
        }
    }

    /** Reads a BLOB/BYTEA/LONGBLOB column portably into a byte array. */
    public static byte[] readBinary(ResultSet row, String column) throws SQLException {
        try (InputStream stream = row.getBinaryStream(column)) {
            if (stream != null) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[IO_BUFFER_SIZE];
                int count;
                while ((count = stream.read(buffer)) >= 0) {
                    output.write(buffer, 0, count);
                }
                return output.toByteArray();
            }
        } catch (IOException error) {
            throw new SQLException("Failed to read binary column", error);
        }
        byte[] bytes = row.getBytes(column);
        return bytes == null ? new byte[0] : bytes;
    }

    /** Delegates unique-constraint detection across H2, PostgreSQL, MySQL, and MariaDB. */
    public static boolean isDuplicateKey(Throwable error) {
        return JdbcTransactions.isDuplicateKey(error);
    }

    /** Computes a lowercase hexadecimal SHA-256 digest of a UTF-8 string. */
    public static String sha256Hex(String value) {
        Objects.requireNonNull(value, "value");
        return sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    /** Computes a lowercase hexadecimal SHA-256 digest of raw bytes. */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", error);
        }
    }
}
