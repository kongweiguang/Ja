/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc.execution;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcValues;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * JDBC DAO for the single-row-per-run {@code ja_checkpoint} table.
 *
 * <p>Uses portable update-then-insert under the caller's {@code ja_session -> ja_run} row lock so
 * H2, PostgreSQL, and MySQL share identical SQL with zero dialect-specific upsert branches.
 * Accepts a caller-owned {@link Connection} and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcCheckpointDao {
    private static final String SELECT_CHECKPOINT =
            "SELECT payload_json FROM ja_checkpoint "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ?";

    private static final String UPDATE_CHECKPOINT =
            "UPDATE ja_checkpoint SET revision = ?, expected_tip_entry_id = ?, turn_index = ?, "
                    + "assistant_entry_id = ?, batch_id = ?, payload_json = ?, updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ?";

    private static final String INSERT_CHECKPOINT =
            "INSERT INTO ja_checkpoint ("
                    + "tenant_id, user_id, session_id, run_id, revision, expected_tip_entry_id, "
                    + "turn_index, assistant_entry_id, batch_id, payload_json, updated_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String DELETE_CHECKPOINT =
            "DELETE FROM ja_checkpoint "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ?";

    private final JdbcCodec codec;

    /** Creates a checkpoint DAO backed by the shared JSON codec adapter. */
    public JdbcCheckpointDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Replaces or inserts the single latest durable checkpoint for {@code checkpoint.key()}. */
    public void upsert(Connection connection, RunCheckpoint checkpoint, Instant now)
            throws SQLException {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(now, "now");
        String payloadJson = codec.encodeCheckpoint(checkpoint);
        try (PreparedStatement update = connection.prepareStatement(UPDATE_CHECKPOINT)) {
            update.setLong(1, checkpoint.revision());
            JdbcValues.setNullableString(update, 2, checkpoint.expectedTipEntryId());
            update.setInt(3, checkpoint.turnIndex());
            JdbcValues.setNullableString(update, 4, checkpoint.assistantEntryId());
            JdbcValues.setNullableString(update, 5, checkpoint.batchId());
            update.setString(6, payloadJson);
            update.setLong(7, now.toEpochMilli());
            JdbcValues.bindRunKey(update, 8, checkpoint.key());
            if (update.executeUpdate() > 0) {
                return;
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(INSERT_CHECKPOINT)) {
            JdbcValues.bindRunKey(insert, 1, checkpoint.key());
            insert.setLong(5, checkpoint.revision());
            JdbcValues.setNullableString(insert, 6, checkpoint.expectedTipEntryId());
            insert.setInt(7, checkpoint.turnIndex());
            JdbcValues.setNullableString(insert, 8, checkpoint.assistantEntryId());
            JdbcValues.setNullableString(insert, 9, checkpoint.batchId());
            insert.setString(10, payloadJson);
            insert.setLong(11, now.toEpochMilli());
            insert.executeUpdate();
        }
    }

    /** Reads the latest durable checkpoint for {@code runKey}, if present. */
    public Optional<RunCheckpoint> find(Connection connection, RunKey runKey) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_CHECKPOINT)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(codec.decodeCheckpoint(
                        JdbcValues.readLargeText(rows, "payload_json")));
            }
        }
    }

    /** Deletes the checkpoint row when a run terminates. */
    public void delete(Connection connection, RunKey runKey) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        try (PreparedStatement statement = connection.prepareStatement(DELETE_CHECKPOINT)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            statement.executeUpdate();
        }
    }
}
