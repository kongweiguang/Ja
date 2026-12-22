/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc.session;

import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.store.jdbc.JdbcValues;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * JDBC DAO for the {@code ja_session} header and write-slot table.
 *
 * <p>Accepts a caller-owned {@link Connection} and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcSessionDao {
    private static final String SELECT_COLUMNS =
            "tenant_id, user_id, session_id, version, tip_entry_id, active_run_id, "
                    + "title, metadata_json, created_at_ms, updated_at_ms, archived_at_ms";

    private static final String SELECT_BY_KEY =
            "SELECT " + SELECT_COLUMNS
                    + " FROM ja_session WHERE tenant_id = ? AND user_id = ? AND session_id = ?";

    private static final String SELECT_BY_KEY_FOR_UPDATE =
            SELECT_BY_KEY + " FOR UPDATE";

    private static final String INSERT_SESSION =
            "INSERT INTO ja_session ("
                    + "tenant_id, user_id, session_id, version, tip_entry_id, active_run_id, "
                    + "title, metadata_json, created_at_ms, updated_at_ms, archived_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String UPDATE_HEADER =
            "UPDATE ja_session SET version = ?, tip_entry_id = ?, active_run_id = ?, "
                    + "title = ?, metadata_json = ?, updated_at_ms = ?, archived_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ?";

    private static final String DELETE_SESSION =
            "DELETE FROM ja_session WHERE tenant_id = ? AND user_id = ? AND session_id = ?";

    private final JdbcCodec codec;

    /** Creates a session DAO using the shared JSON codec adapter. */
    public JdbcSessionDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Inserts a brand-new empty version-zero session header, mapping duplicates to conflict. */
    public SessionSnapshot create(
            Connection connection,
            SessionKey key,
            String title,
            Map<String, String> metadata,
            Instant now) throws SQLException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(now, "now");
        SessionSnapshot snapshot = new SessionSnapshot(
                key, 0L, null, null, title, metadata, now, now, null);
        try {
            insert(connection, snapshot);
            return snapshot;
        } catch (SQLException error) {
            if (JdbcValues.isDuplicateKey(error)) {
                throw new SessionConflictException(
                        key.sessionId(),
                        0L,
                        0L,
                        "Session already exists: " + key.sessionId(),
                        null);
            }
            throw error;
        }
    }

    /** Inserts an explicit session header snapshot inside the caller's transaction. */
    public void insert(Connection connection, SessionSnapshot snapshot) throws SQLException {
        Objects.requireNonNull(snapshot, "snapshot");
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SESSION)) {
            JdbcValues.bindSessionKey(statement, 1, snapshot.key());
            statement.setLong(4, snapshot.version());
            JdbcValues.setNullableString(statement, 5, snapshot.tipEntryId());
            JdbcValues.setNullableString(statement, 6, snapshot.activeRunId());
            JdbcValues.setNullableString(statement, 7, snapshot.title());
            statement.setString(8, codec.encodeMetadata(snapshot.metadata()));
            statement.setLong(9, snapshot.createdAt().toEpochMilli());
            statement.setLong(10, snapshot.updatedAt().toEpochMilli());
            JdbcValues.setNullableInstantMs(statement, 11, snapshot.archivedAt());
            statement.executeUpdate();
        }
    }

    /** Reads a session header without acquiring a row lock. */
    public Optional<SessionSnapshot> find(Connection connection, SessionKey key)
            throws SQLException {
        return select(connection, key, false);
    }

    /** Reads and optionally row-locks a session header as the first lock in the store hierarchy. */
    public Optional<SessionSnapshot> lock(Connection connection, SessionKey key, boolean forUpdate)
            throws SQLException {
        return select(connection, key, forUpdate);
    }

    /** Updates mutable header columns inside the caller's transaction after acquiring the row lock. */
    public void updateHeader(Connection connection, SessionSnapshot snapshot) throws SQLException {
        Objects.requireNonNull(snapshot, "snapshot");
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_HEADER)) {
            statement.setLong(1, snapshot.version());
            JdbcValues.setNullableString(statement, 2, snapshot.tipEntryId());
            JdbcValues.setNullableString(statement, 3, snapshot.activeRunId());
            JdbcValues.setNullableString(statement, 4, snapshot.title());
            statement.setString(5, codec.encodeMetadata(snapshot.metadata()));
            statement.setLong(6, snapshot.updatedAt().toEpochMilli());
            JdbcValues.setNullableInstantMs(statement, 7, snapshot.archivedAt());
            JdbcValues.bindSessionKey(statement, 8, snapshot.key());
            if (statement.executeUpdate() != 1) {
                throw new SessionConflictException(
                        snapshot.sessionId(),
                        "Session row disappeared during header update: " + snapshot.sessionId());
            }
        }
    }

    /** Deletes a session row; composite {@code ON DELETE CASCADE} FKs remove all dependent rows. */
    public int delete(Connection connection, SessionKey key) throws SQLException {
        Objects.requireNonNull(key, "key");
        try (PreparedStatement statement = connection.prepareStatement(DELETE_SESSION)) {
            JdbcValues.bindSessionKey(statement, 1, key);
            return statement.executeUpdate();
        }
    }

    /** Maps a {@code ja_session} result row into an immutable {@link SessionSnapshot}. */
    public SessionSnapshot mapRow(ResultSet row) throws SQLException {
        return new SessionSnapshot(
                JdbcValues.readSessionKey(row),
                row.getLong("version"),
                row.getString("tip_entry_id"),
                row.getString("active_run_id"),
                row.getString("title"),
                codec.decodeMetadata(JdbcValues.readLargeText(row, "metadata_json")),
                JdbcValues.getInstantMs(row, "created_at_ms"),
                JdbcValues.getInstantMs(row, "updated_at_ms"),
                JdbcValues.getNullableInstantMs(row, "archived_at_ms"));
    }

    private Optional<SessionSnapshot> select(
            Connection connection, SessionKey key, boolean forUpdate) throws SQLException {
        Objects.requireNonNull(key, "key");
        String sql = forUpdate ? SELECT_BY_KEY_FOR_UPDATE : SELECT_BY_KEY;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcValues.bindSessionKey(statement, 1, key);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(mapRow(rows)) : Optional.empty();
            }
        }
    }
}
