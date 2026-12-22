/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc.journal;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcValues;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * JDBC DAO for the milestone-only {@code ja_run_event} durable journal.
 *
 * <p>Assigns strictly monotonic 1-based {@code event_cursor} values inside the caller's locked
 * transaction and rejects streaming token deltas so durable storage never accumulates transient
 * token traffic. Accepts a caller-owned {@link Connection} and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcJournalDao {
    private static final Set<String> FORBIDDEN_DELTA_TOKENS = Set.of(
            "delta",
            "token_delta",
            "token.delta",
            "text_delta",
            "text.delta",
            "thinking_delta",
            "thinking.delta",
            "message_delta",
            "message.delta");

    private static final String SELECT_HIGH_WATERMARK =
            "SELECT COALESCE(MAX(event_cursor), 0) FROM ja_run_event "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ?";

    private static final String INSERT_EVENT =
            "INSERT INTO ja_run_event ("
                    + "tenant_id, user_id, session_id, run_id, event_cursor, event_type, "
                    + "entry_id, payload_json, created_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SELECT_AFTER =
            "SELECT tenant_id, user_id, session_id, run_id, event_cursor, event_type, "
                    + "entry_id, payload_json, created_at_ms FROM ja_run_event "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                    + "AND event_cursor > ? "
                    + "ORDER BY event_cursor ASC LIMIT ?";

    private final JdbcCodec codec;

    /** Creates a journal DAO backed by the shared JSON codec adapter. */
    public JdbcJournalDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /**
     * Appends milestone drafts atomically inside the caller's locked transaction, returning both
     * the new high watermark cursor and the exact {@link JournalEvent} rows appended in order.
     */
    public AppendResult append(
            Connection connection,
            RunKey runKey,
            List<JournalEventDraft> drafts,
            Instant createdAt) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(drafts, "drafts");
        Objects.requireNonNull(createdAt, "createdAt");
        long cursor = highWatermark(connection, runKey);
        if (drafts.isEmpty()) {
            return new AppendResult(cursor, List.of());
        }
        for (JournalEventDraft draft : drafts) {
            Objects.requireNonNull(draft, "journal event draft");
            rejectTokenDelta(draft.eventType());
        }
        long createdAtMs = createdAt.toEpochMilli();
        Instant persistedAt = Instant.ofEpochMilli(createdAtMs);
        List<JournalEvent> appended = new ArrayList<>(drafts.size());
        try (PreparedStatement statement = connection.prepareStatement(INSERT_EVENT)) {
            for (JournalEventDraft draft : drafts) {
                cursor = Math.addExact(cursor, 1L);
                JdbcValues.bindRunKey(statement, 1, runKey);
                statement.setLong(5, cursor);
                statement.setString(6, draft.eventType());
                JdbcValues.setNullableString(statement, 7, draft.entryId());
                statement.setString(8, codec.encodeJsonObject(draft.payload()));
                statement.setLong(9, createdAtMs);
                statement.executeUpdate();
                appended.add(new JournalEvent(
                        runKey,
                        cursor,
                        draft.eventType(),
                        draft.entryId(),
                        draft.payload(),
                        persistedAt));
            }
        }
        return new AppendResult(cursor, List.copyOf(appended));
    }

    /** Outcome of one journal append containing the updated watermark and exact appended rows. */
    public record AppendResult(long highWatermark, List<JournalEvent> appendedEvents) {
        /** Defensively snapshots the appended events list so callers cannot mutate it. */
        public AppendResult {
            appendedEvents = appendedEvents == null ? List.of() : List.copyOf(appendedEvents);
        }
    }

    /** Reads up to {@code limit} milestone events strictly after {@code afterCursor} in cursor order. */
    public List<JournalEvent> readAfter(
            Connection connection, RunKey runKey, long afterCursor, int limit) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        if (afterCursor < 0L) {
            throw JaException.invalidArgument("afterCursor cannot be negative");
        }
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        List<JournalEvent> events = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_AFTER)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            statement.setLong(5, afterCursor);
            statement.setInt(6, limit);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    events.add(new JournalEvent(
                            JdbcValues.readRunKey(rows),
                            rows.getLong("event_cursor"),
                            rows.getString("event_type"),
                            rows.getString("entry_id"),
                            codec.decodeJsonObject(JdbcValues.readLargeText(rows, "payload_json")),
                            JdbcValues.getInstantMs(rows, "created_at_ms")));
                }
            }
        }
        return List.copyOf(events);
    }

    /** Returns the highest persisted journal cursor for {@code runKey}, or {@code 0L} when absent. */
    public long highWatermark(Connection connection, RunKey runKey) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_HIGH_WATERMARK)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }

    /** Rejects transient streaming delta event types so only durable milestones are persisted. */
    private static void rejectTokenDelta(String eventType) {
        String normalized = eventType.toLowerCase(Locale.ROOT);
        for (String forbidden : FORBIDDEN_DELTA_TOKENS) {
            if (normalized.equals(forbidden) || normalized.endsWith("." + forbidden)
                    || normalized.endsWith("_" + forbidden)) {
                throw JaException.invalidArgument(
                        "Streaming delta events must not be persisted to ja_run_event: "
                                + eventType);
            }
        }
    }
}
