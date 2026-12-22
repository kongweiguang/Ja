/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc.suspension;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.DueSuspensionCursor;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcValues;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * JDBC DAO for unified {@code ja_suspension} batches and {@code ja_suspension_item} rows covering
 * tool approvals, user input, and child waits.
 *
 * <p>Accepts a caller-owned {@link Connection} and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcSuspensionDao {
    private static final String SELECT_BATCH_COLUMNS =
            "tenant_id, user_id, session_id, run_id, batch_id, revision, suspension_state, "
                    + "created_at_ms, ready_at_ms";

    private static final String SELECT_ITEM_COLUMNS =
            "item_id, ordinal, intent_id, request_json, expires_at_ms, item_state, "
                    + "answer_json, actor, operation_key, decided_at_ms";

    private static final String INSERT_BATCH =
            "INSERT INTO ja_suspension ("
                    + "tenant_id, user_id, session_id, run_id, batch_id, revision, "
                    + "suspension_state, created_at_ms, updated_at_ms, ready_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String UPDATE_BATCH =
            "UPDATE ja_suspension SET revision = ?, suspension_state = ?, updated_at_ms = ?, "
                    + "ready_at_ms = ? WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ?";

    private static final String INSERT_ITEM =
            "INSERT INTO ja_suspension_item ("
                    + "tenant_id, user_id, session_id, run_id, batch_id, item_id, ordinal, "
                    + "intent_id, item_kind, item_state, expires_at_ms, request_json, answer_json, "
                    + "actor, operation_key, created_at_ms, decided_at_ms, updated_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String UPDATE_ITEM =
            "UPDATE ja_suspension_item SET item_state = ?, answer_json = ?, actor = ?, "
                    + "operation_key = ?, decided_at_ms = ?, updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ? AND item_id = ?";

    private static final String SELECT_BATCH_BY_ID =
            "SELECT " + SELECT_BATCH_COLUMNS + " FROM ja_suspension "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ?";

    private static final String SELECT_BATCH_BY_ID_FOR_UPDATE =
            SELECT_BATCH_BY_ID + " FOR UPDATE";

    private static final String SELECT_OPEN_BATCH =
            "SELECT " + SELECT_BATCH_COLUMNS + " FROM ja_suspension "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                    + "AND suspension_state IN ('OPEN', 'READY') "
                    + "ORDER BY created_at_ms ASC, batch_id ASC LIMIT 1";

    private static final String SELECT_OPEN_BATCH_FOR_UPDATE =
            "SELECT " + SELECT_BATCH_COLUMNS + " FROM ja_suspension "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                    + "AND suspension_state IN ('OPEN', 'READY') "
                    + "ORDER BY created_at_ms ASC, batch_id ASC LIMIT 1 FOR UPDATE";

    private static final String SELECT_ALL_OPEN_BATCHES =
            "SELECT " + SELECT_BATCH_COLUMNS + " FROM ja_suspension "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                    + "AND suspension_state IN ('OPEN', 'READY') "
                    + "ORDER BY created_at_ms ASC, batch_id ASC";

    private static final String SELECT_ALL_OPEN_BATCHES_FOR_UPDATE =
            SELECT_ALL_OPEN_BATCHES + " FOR UPDATE";

    private static final String SELECT_ITEMS_BY_BATCH =
            "SELECT " + SELECT_ITEM_COLUMNS + " FROM ja_suspension_item "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ? "
                    + "ORDER BY ordinal ASC";

    private static final String SELECT_ITEMS_BY_BATCH_FOR_UPDATE =
            SELECT_ITEMS_BY_BATCH + " FOR UPDATE";

    private static final String EXISTS_CLAIMABLE_FOR_RUN =
            "SELECT 1 FROM ja_suspension s "
                    + "WHERE s.tenant_id = ? AND s.user_id = ? AND s.session_id = ? AND s.run_id = ? "
                    + "AND s.suspension_state IN ('READY', 'CANCELLED') "
                    + "AND NOT EXISTS ("
                    + "SELECT 1 FROM ja_suspension s2 "
                    + "WHERE s2.tenant_id = s.tenant_id AND s2.user_id = s.user_id "
                    + "AND s2.session_id = s.session_id AND s2.run_id = s.run_id "
                    + "AND s2.suspension_state = 'OPEN') "
                    + "LIMIT 1";

    private static final String EXISTS_NON_TERMINAL_FOR_SESSION =
            "SELECT 1 FROM ja_suspension "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND suspension_state IN ('OPEN', 'READY') LIMIT 1";

    private static final String DUE_SELECT_BASE =
            "SELECT i.tenant_id, i.user_id, i.session_id, i.run_id, i.batch_id, "
                    + "i.item_id, i.ordinal, i.intent_id, i.request_json, "
                    + "i.expires_at_ms, i.item_state, i.answer_json, i.actor, "
                    + "i.operation_key, i.decided_at_ms "
                    + "FROM ja_suspension_item i "
                    + "INNER JOIN ja_suspension s "
                    + "ON s.tenant_id = i.tenant_id AND s.user_id = i.user_id "
                    + "AND s.session_id = i.session_id AND s.run_id = i.run_id "
                    + "AND s.batch_id = i.batch_id "
                    + "WHERE s.suspension_state = 'OPEN' "
                    + "AND i.item_state = 'PENDING' "
                    + "AND i.expires_at_ms IS NOT NULL "
                    + "AND i.expires_at_ms <= ? ";

    private static final String DUE_ORDER =
            "ORDER BY i.item_id ASC, i.tenant_id ASC, i.user_id ASC, i.session_id ASC, "
                    + "i.run_id ASC, i.batch_id ASC LIMIT ?";

    private static final String SELECT_DUE =
            DUE_SELECT_BASE + DUE_ORDER;

    private static final String SELECT_DUE_AFTER =
            DUE_SELECT_BASE
                    + "AND (i.item_id > ? "
                    + "OR (i.item_id = ? AND i.tenant_id > ?) "
                    + "OR (i.item_id = ? AND i.tenant_id = ? AND i.user_id > ?) "
                    + "OR (i.item_id = ? AND i.tenant_id = ? AND i.user_id = ? "
                    + "AND i.session_id > ?) "
                    + "OR (i.item_id = ? AND i.tenant_id = ? AND i.user_id = ? "
                    + "AND i.session_id = ? AND i.run_id > ?) "
                    + "OR (i.item_id = ? AND i.tenant_id = ? AND i.user_id = ? "
                    + "AND i.session_id = ? AND i.run_id = ? AND i.batch_id > ?)) "
                    + DUE_ORDER;

    private final JdbcCodec codec;

    /** Creates a suspension DAO backed by the shared JSON codec adapter. */
    public JdbcSuspensionDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Inserts a new suspension batch and all of its items inside the caller's transaction. */
    public void insertBatch(Connection connection, SuspensionBatch batch, Instant now)
            throws SQLException {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(now, "now");
        try (PreparedStatement insertBatch = connection.prepareStatement(INSERT_BATCH)) {
            JdbcValues.bindRunKey(insertBatch, 1, batch.run());
            insertBatch.setString(5, batch.batchId());
            insertBatch.setLong(6, batch.revision());
            insertBatch.setString(7, batch.state().name());
            insertBatch.setLong(8, batch.createdAt().toEpochMilli());
            insertBatch.setLong(9, now.toEpochMilli());
            JdbcValues.setNullableInstantMs(insertBatch, 10, batch.readyAt());
            insertBatch.executeUpdate();
        }
        try (PreparedStatement insertItem = connection.prepareStatement(INSERT_ITEM)) {
            for (SuspensionItem item : batch.items()) {
                JdbcValues.bindRunKey(insertItem, 1, batch.run());
                insertItem.setString(5, batch.batchId());
                insertItem.setString(6, item.itemId());
                insertItem.setInt(7, item.ordinal());
                JdbcValues.setNullableString(insertItem, 8, item.intentId());
                insertItem.setString(9, item.kind().name());
                insertItem.setString(10, item.state().name());
                JdbcValues.setNullableInstantMs(insertItem, 11, item.effectiveExpiresAt());
                insertItem.setString(12, codec.encodeSuspensionRequest(item.request()));
                JdbcValues.setNullableString(
                        insertItem,
                        13,
                        item.answer() == null ? null : codec.encodeSuspensionAnswer(item.answer()));
                JdbcValues.setNullableString(insertItem, 14, item.actor());
                JdbcValues.setNullableString(insertItem, 15, item.operationKey());
                insertItem.setLong(16, batch.createdAt().toEpochMilli());
                JdbcValues.setNullableInstantMs(insertItem, 17, item.decidedAt());
                insertItem.setLong(18, now.toEpochMilli());
                insertItem.executeUpdate();
            }
        }
    }

    /** Updates batch revision, lifecycle state, and ready timestamp. */
    public void updateBatch(Connection connection, SuspensionBatch batch, Instant now)
            throws SQLException {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(now, "now");
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_BATCH)) {
            statement.setLong(1, batch.revision());
            statement.setString(2, batch.state().name());
            statement.setLong(3, now.toEpochMilli());
            JdbcValues.setNullableInstantMs(statement, 4, batch.readyAt());
            JdbcValues.bindRunKey(statement, 5, batch.run());
            statement.setString(9, batch.batchId());
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException(
                        "Suspension batch disappeared during update: " + batch.batchId());
            }
        }
    }

    /** Updates a single suspension item's state, answer, actor, operation key, and timestamp. */
    public void updateItem(
            Connection connection,
            RunKey runKey,
            String batchId,
            SuspensionItem item,
            Instant now) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(now, "now");
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_ITEM)) {
            statement.setString(1, item.state().name());
            JdbcValues.setNullableString(
                    statement,
                    2,
                    item.answer() == null ? null : codec.encodeSuspensionAnswer(item.answer()));
            JdbcValues.setNullableString(statement, 3, item.actor());
            JdbcValues.setNullableString(statement, 4, item.operationKey());
            JdbcValues.setNullableInstantMs(statement, 5, item.decidedAt());
            statement.setLong(6, now.toEpochMilli());
            JdbcValues.bindRunKey(statement, 7, runKey);
            statement.setString(11, batchId);
            statement.setString(12, item.itemId());
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException(
                        "Suspension item disappeared during update: " + item.itemId());
            }
        }
    }

    /** Finds the run's currently open ({@code OPEN} or {@code READY}) suspension batch. */
    public Optional<SuspensionBatch> findOpen(
            Connection connection, RunKey runKey, boolean forUpdate) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        String sql = forUpdate ? SELECT_OPEN_BATCH_FOR_UPDATE : SELECT_OPEN_BATCH;
        BatchHeader header;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                header = readHeader(rows);
            }
        }
        return Optional.of(hydrate(connection, header, forUpdate));
    }

    /** Finds all non-terminal ({@code OPEN} or {@code READY}) batches belonging to one run. */
    public List<SuspensionBatch> findOpenOrReadyForRun(
            Connection connection, RunKey runKey, boolean forUpdate) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        String sql = forUpdate ? SELECT_ALL_OPEN_BATCHES_FOR_UPDATE : SELECT_ALL_OPEN_BATCHES;
        List<BatchHeader> headers = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    headers.add(readHeader(rows));
                }
            }
        }
        List<SuspensionBatch> batches = new ArrayList<>(headers.size());
        for (BatchHeader header : headers) {
            batches.add(hydrate(connection, header, forUpdate));
        }
        return List.copyOf(batches);
    }

    /** Finds one suspension batch by run and batch identity in any lifecycle state. */
    public Optional<SuspensionBatch> findBatch(
            Connection connection, RunKey runKey, String batchId, boolean forUpdate)
            throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        String sql = forUpdate ? SELECT_BATCH_BY_ID_FOR_UPDATE : SELECT_BATCH_BY_ID;
        BatchHeader header;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            statement.setString(5, batchId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                header = readHeader(rows);
            }
        }
        return Optional.of(hydrate(connection, header, forUpdate));
    }

    /**
     * Returns {@code true} when {@code runKey} has at least one {@code READY} or {@code CANCELLED}
     * suspension batch and no remaining {@code OPEN} batch.
     */
    public boolean hasClaimableSuspension(Connection connection, RunKey runKey) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        try (PreparedStatement statement = connection.prepareStatement(EXISTS_CLAIMABLE_FOR_RUN)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /** Returns {@code true} when the session has any non-terminal ({@code OPEN}/{@code READY}) batch. */
    public boolean hasNonTerminalSuspension(Connection connection, SessionKey sessionKey)
            throws SQLException {
        Objects.requireNonNull(sessionKey, "sessionKey");
        try (PreparedStatement statement = connection.prepareStatement(EXISTS_NON_TERMINAL_FOR_SESSION)) {
            JdbcValues.bindSessionKey(statement, 1, sessionKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /**
     * Scans overdue pending items inside {@code OPEN} batches ordered deterministically by
     * {@code (item_id, tenant_id, user_id, session_id, run_id, batch_id)} with composite keyset
     * pagination so colliding local item IDs across partitions never skip rows.
     */
    public List<DueSuspension> findDue(
            Connection connection, Instant now, int limit, DueSuspensionCursor after)
            throws SQLException {
        Objects.requireNonNull(now, "now");
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        String sql = after == null ? SELECT_DUE : SELECT_DUE_AFTER;
        List<DueSuspension> due = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, now.toEpochMilli());
            if (after == null) {
                statement.setInt(2, limit);
            } else {
                statement.setString(2, after.itemId());
                statement.setString(3, after.itemId());
                statement.setString(4, after.tenantId());
                statement.setString(5, after.itemId());
                statement.setString(6, after.tenantId());
                statement.setString(7, after.userId());
                statement.setString(8, after.itemId());
                statement.setString(9, after.tenantId());
                statement.setString(10, after.userId());
                statement.setString(11, after.sessionId());
                statement.setString(12, after.itemId());
                statement.setString(13, after.tenantId());
                statement.setString(14, after.userId());
                statement.setString(15, after.sessionId());
                statement.setString(16, after.runId());
                statement.setString(17, after.itemId());
                statement.setString(18, after.tenantId());
                statement.setString(19, after.userId());
                statement.setString(20, after.sessionId());
                statement.setString(21, after.runId());
                statement.setString(22, after.batchId());
                statement.setInt(23, limit);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    RunKey runKey = JdbcValues.readRunKey(rows);
                    String batchId = rows.getString("batch_id");
                    SuspensionItem item = readItem(rows);
                    due.add(new DueSuspension(runKey, batchId, item));
                }
            }
        }
        return List.copyOf(due);
    }

    private SuspensionBatch hydrate(Connection connection, BatchHeader header, boolean forUpdate)
            throws SQLException {
        String sql = forUpdate ? SELECT_ITEMS_BY_BATCH_FOR_UPDATE : SELECT_ITEMS_BY_BATCH;
        List<SuspensionItem> items = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcValues.bindRunKey(statement, 1, header.runKey());
            statement.setString(5, header.batchId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    items.add(readItem(rows));
                }
            }
        }
        return new SuspensionBatch(
                header.batchId(),
                header.runKey(),
                header.revision(),
                header.state(),
                items,
                header.createdAt(),
                header.readyAt());
    }

    private static BatchHeader readHeader(ResultSet row) throws SQLException {
        return new BatchHeader(
                JdbcValues.readRunKey(row),
                row.getString("batch_id"),
                row.getLong("revision"),
                SuspensionState.valueOf(row.getString("suspension_state")),
                JdbcValues.getInstantMs(row, "created_at_ms"),
                JdbcValues.getNullableInstantMs(row, "ready_at_ms"));
    }

    private SuspensionItem readItem(ResultSet row) throws SQLException {
        String answerJson = JdbcValues.readLargeText(row, "answer_json");
        SuspensionAnswer answer = answerJson == null ? null : codec.decodeSuspensionAnswer(answerJson);
        return new SuspensionItem(
                row.getString("item_id"),
                row.getInt("ordinal"),
                row.getString("intent_id"),
                codec.decodeSuspensionRequest(JdbcValues.readLargeText(row, "request_json")),
                JdbcValues.getNullableInstantMs(row, "expires_at_ms"),
                ItemState.valueOf(row.getString("item_state")),
                answer,
                row.getString("actor"),
                row.getString("operation_key"),
                JdbcValues.getNullableInstantMs(row, "decided_at_ms"));
    }

    /** Lightweight header projection fetched before hydrating child items in ordinal order. */
    private record BatchHeader(
            RunKey runKey,
            String batchId,
            long revision,
            SuspensionState state,
            Instant createdAt,
            Instant readyAt) {
    }
}
