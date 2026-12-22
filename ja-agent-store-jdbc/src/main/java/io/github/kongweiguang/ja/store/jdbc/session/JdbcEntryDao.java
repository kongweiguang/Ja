/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc.session;

import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionReadView;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.store.jdbc.JdbcValues;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * JDBC DAO for append-only {@code ja_entry} tree nodes and compaction-bounded active-path reads.
 *
 * <p>Accepts a caller-owned {@link Connection} and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcEntryDao {
    private static final String SELECT_COLUMNS =
            "entry_id, session_id, parent_id, revision, entry_kind, payload_json, created_at_ms";

    private static final String INSERT_ENTRY =
            "INSERT INTO ja_entry ("
                    + "tenant_id, user_id, session_id, entry_id, parent_id, revision, "
                    + "entry_kind, payload_json, created_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SELECT_BY_ID =
            "SELECT " + SELECT_COLUMNS
                    + " FROM ja_entry WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND entry_id = ?";

    private static final String SELECT_ALL_BY_SESSION =
            "SELECT " + SELECT_COLUMNS
                    + " FROM ja_entry WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "ORDER BY revision ASC";

    private final JdbcCodec codec;

    /** Creates an entry DAO backed by the shared JSON codec adapter. */
    public JdbcEntryDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Inserts validated append-only entries in order inside the caller's transaction. */
    public void insertEntries(
            Connection connection, SessionKey key, List<SessionEntry> entries) throws SQLException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ENTRY)) {
            for (SessionEntry entry : entries) {
                JdbcValues.bindSessionKey(statement, 1, key);
                statement.setString(4, entry.id());
                JdbcValues.setNullableString(statement, 5, entry.parentId());
                statement.setLong(6, entry.revision());
                statement.setString(7, entry.type().name());
                statement.setString(8, codec.encodeJsonValue(entry.payload()));
                statement.setLong(9, entry.createdAt().toEpochMilli());
                statement.executeUpdate();
            }
        }
    }

    /** Fetches one entry by primary key without scanning sibling branches. */
    public Optional<SessionEntry> findById(
            Connection connection, SessionKey key, String entryId) throws SQLException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(entryId, "entryId");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_BY_ID)) {
            JdbcValues.bindSessionKey(statement, 1, key);
            statement.setString(4, entryId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(mapRow(rows)) : Optional.empty();
            }
        }
    }

    /** Returns {@code true} when an entry id already exists in the given session partition. */
    public boolean exists(Connection connection, SessionKey key, String entryId)
            throws SQLException {
        return findById(connection, key, entryId).isPresent();
    }

    /** Loads the complete session tree including dead branches in ascending revision order. */
    public List<SessionEntry> readTree(Connection connection, SessionKey key) throws SQLException {
        Objects.requireNonNull(key, "key");
        List<SessionEntry> entries = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ALL_BY_SESSION)) {
            JdbcValues.bindSessionKey(statement, 1, key);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    entries.add(mapRow(rows));
                }
            }
        }
        return List.copyOf(entries);
    }

    /**
     * Walks parent pointers backwards from {@code session.tipEntryId()} and stops immediately at
     * the effective compaction boundary so dead branches and pre-compaction history are never read.
     */
    public SessionReadView readActive(Connection connection, SessionSnapshot session)
            throws SQLException {
        Objects.requireNonNull(session, "session");
        String tipId = session.tipEntryId();
        if (tipId == null) {
            return new SessionReadView(session, null, List.of(), session.version());
        }
        List<SessionEntry> reversed = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        List<PendingCompaction> pendingCompactions = new ArrayList<>();
        String currentId = tipId;
        while (currentId != null) {
            if (!visited.add(currentId)) {
                throw JaException.protocolError(
                        "Cycle detected at session entry: " + currentId);
            }
            SessionEntry entry = findById(connection, session.key(), currentId)
                    .orElseThrow(() -> JaException.protocolError(
                            "Missing session entry on active path: " + tipId));
            int currentIdx = reversed.size();
            reversed.add(entry);

            for (PendingCompaction pending : pendingCompactions) {
                if (pending.payload.firstKeptEntryId().equals(entry.id())) {
                    return buildReadView(
                            session, pending.payload, reversed, pending.reversedIndex, currentIdx);
                }
            }

            if (entry.type() == EntryType.COMPACTION) {
                CompactionPayload payload = CompactionPayload.fromJson(entry.payload());
                if (payload.firstKeptEntryId().equals(entry.id())) {
                    return buildReadView(
                            session, payload, reversed, currentIdx, currentIdx - 1);
                }
                pendingCompactions.add(new PendingCompaction(currentIdx, payload));
            }
            currentId = entry.parentId();
        }

        if (!pendingCompactions.isEmpty()) {
            PendingCompaction fallback = pendingCompactions.getFirst();
            return buildReadView(
                    session,
                    fallback.payload,
                    reversed,
                    fallback.reversedIndex,
                    fallback.reversedIndex - 1);
        }

        Collections.reverse(reversed);
        return new SessionReadView(session, null, List.copyOf(reversed), session.version());
    }

    /** Builds a root-to-tip active slice from {@code inclusiveOldestIdx} down to tip, skipping the boundary node. */
    private static SessionReadView buildReadView(
            SessionSnapshot session,
            CompactionPayload boundary,
            List<SessionEntry> reversed,
            int compactionReversedIdx,
            int inclusiveOldestReversedIdx) {
        List<SessionEntry> active = new ArrayList<>(Math.max(0, inclusiveOldestReversedIdx + 1));
        for (int idx = inclusiveOldestReversedIdx; idx >= 0; idx--) {
            if (idx != compactionReversedIdx) {
                active.add(reversed.get(idx));
            }
        }
        return new SessionReadView(session, boundary, List.copyOf(active), session.version());
    }

    private SessionEntry mapRow(ResultSet row) throws SQLException {
        return new SessionEntry(
                row.getString("entry_id"),
                row.getString("session_id"),
                row.getString("parent_id"),
                row.getLong("revision"),
                EntryType.valueOf(row.getString("entry_kind")),
                codec.decodeJsonValue(JdbcValues.readLargeText(row, "payload_json")),
                JdbcValues.getInstantMs(row, "created_at_ms"));
    }

    /** Tracks a newer compaction node while searching backward for its {@code firstKeptEntryId}. */
    private record PendingCompaction(int reversedIndex, CompactionPayload payload) {
    }
}
