/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/**
 * DDD repository adapter which persists session aggregates with relational transactions and optimistic CAS.
 *
 * <p>The store owns only borrowed JDBC connections and transactions. It never closes the injected
 * {@link DataSource}; schema installation is deliberately available through {@link JdbcSessionSchema}.
 *
 * @author kongweiguang
 */
public final class JdbcSessionStore implements SessionStore {
    private static final String SESSION_COLUMNS =
            "id, tenant_id, user_id, version, tip_entry_id, title, metadata_json, "
                    + "created_at_ms, updated_at_ms";
    private static final String ENTRY_COLUMNS =
            "id, session_id, parent_id, revision, entry_type, payload_json, created_at_ms";
    private static final String SELECT_SESSION =
            "SELECT " + SESSION_COLUMNS + " FROM ja_session WHERE id = ?";
    private static final String SELECT_SESSION_FOR_UPDATE = SELECT_SESSION + " FOR UPDATE";
    private static final String INSERT_SESSION =
            "INSERT INTO ja_session (id, tenant_id, user_id, version, tip_entry_id, title, "
                    + "metadata_json, created_at_ms, updated_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_ENTRY =
            "INSERT INTO ja_session_entry (id, session_id, parent_id, revision, entry_type, "
                    + "payload_json, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_OPERATION =
            "INSERT INTO ja_session_operation (session_id, operation_key, run_id, created_at_ms) "
                    + "VALUES (?, ?, ?, ?)";
    private static final String CAS_APPEND =
            "UPDATE ja_session SET version = version + ?, tip_entry_id = ?, updated_at_ms = ? "
                    + "WHERE id = ? AND version = ?";
    private static final String CAS_TIP =
            "UPDATE ja_session SET version = version + 1, tip_entry_id = ?, updated_at_ms = ? "
                    + "WHERE id = ? AND version = ?";
    private static final String CAS_METADATA =
            "UPDATE ja_session SET version = version + 1, title = ?, metadata_json = ?, "
                    + "updated_at_ms = ? WHERE id = ? AND version = ?";

    private final DataSource dataSource;
    private final JdbcSessionCodec codec;

    /** Creates a store with the default Jackson JSON codec; call {@link JdbcSessionSchema#install(DataSource)} first. */
    public JdbcSessionStore(DataSource dataSource) {
        this(dataSource, new JacksonJsonCodec());
    }

    /** Creates a store with an explicit JSON codec and a host-owned data source. */
    public JdbcSessionStore(DataSource dataSource, JsonCodec codec) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.codec = new JdbcSessionCodec(Objects.requireNonNull(codec, "codec"));
    }

    /** Creates a version-zero header, translating a duplicate global identity to the SPI conflict. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Instant now = now();
        SessionSnapshot snapshot = new SessionSnapshot(key, 0L, null, title, metadata, now, now);
        try {
            return JdbcTransactions.execute(dataSource, "create session", connection -> {
                try (PreparedStatement statement = connection.prepareStatement(INSERT_SESSION)) {
                    statement.setString(1, snapshot.sessionId());
                    statement.setString(2, snapshot.key().tenantId());
                    statement.setString(3, snapshot.key().userId());
                    statement.setLong(4, snapshot.version());
                    statement.setString(5, null);
                    statement.setString(6, snapshot.title());
                    statement.setString(7, codec.metadataToJson(snapshot.metadata()));
                    statement.setLong(8, snapshot.createdAt().toEpochMilli());
                    statement.setLong(9, snapshot.updatedAt().toEpochMilli());
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("Session header insert did not affect exactly one row");
                    }
                }
                return snapshot;
            });
        } catch (SessionStorageException error) {
            if (JdbcTransactions.isDuplicateKey(error)) {
                long actualVersion = findSession(key.sessionId())
                        .map(SessionSnapshot::version)
                        .orElse(0L);
                throw new SessionConflictException(key.sessionId(), 0L, actualVersion);
            }
            throw error;
        }
    }

    /** Finds a header by its global identity without exposing a nullable domain snapshot. */
    @Override
    public Optional<SessionSnapshot> findSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        try (Connection connection = dataSource.getConnection()) {
            return Optional.ofNullable(findSession(connection, sessionId));
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find session", error);
        }
    }

    /** Lists one normalized tenant/user partition in descending update order with stable id tie-breaking. */
    @Override
    public List<SessionSnapshot> listSessions(String tenantId, String userId, int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        String sql = "SELECT " + SESSION_COLUMNS + " FROM ja_session "
                + "WHERE tenant_id = ? AND user_id = ? "
                + "ORDER BY updated_at_ms DESC, id ASC LIMIT ? OFFSET ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, normalizedTenant);
            statement.setString(2, normalizedUser);
            statement.setInt(3, limit);
            statement.setInt(4, offset);
            try (ResultSet rows = statement.executeQuery()) {
                List<SessionSnapshot> snapshots = new ArrayList<>();
                while (rows.next()) {
                    snapshots.add(codec.snapshotFrom(rows));
                }
                return List.copyOf(snapshots);
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("list sessions", error);
        }
    }

    /** Deletes children and the header atomically; deleting an absent identity remains a no-op. */
    @Override
    public void deleteSession(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        JdbcTransactions.execute(dataSource, "delete session", connection -> {
            executeUpdate(connection, "DELETE FROM ja_session_operation WHERE session_id = ?", sessionId);
            executeUpdate(connection, "DELETE FROM ja_session_entry WHERE session_id = ?", sessionId);
            executeUpdate(connection, "DELETE FROM ja_session WHERE id = ?", sessionId);
            return null;
        });
    }

    /** Appends a complete linear batch while holding the session row lock and checking both CAS values. */
    @Override
    public SessionSnapshot appendEntries(
            String sessionId,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        Objects.requireNonNull(sessionId, "sessionId");
        try {
            return JdbcTransactions.execute(dataSource, "append session entries", connection -> {
                SessionSnapshot current = requireSession(connection, sessionId, true);
                Objects.requireNonNull(entries, "newEntries");
                verifyVersion(current, expectedVersion);
                verifyTip(current, expectedTipEntryId, expectedVersion);
                if (entries.isEmpty()) {
                    return current;
                }
                return appendBatch(connection, current, expectedVersion, entries);
            });
        } catch (SessionStorageException error) {
            // Some drivers may report a unique revision race before the header CAS can be attempted.
            if (JdbcTransactions.isDuplicateKey(error)) {
                SessionSnapshot actual = findSession(sessionId)
                        .orElseThrow(() -> new SessionNotFoundException(sessionId));
                verifyVersion(actual, expectedVersion);
                verifyTip(actual, expectedTipEntryId, expectedVersion);
            }
            throw error;
        }
    }

    /** Moves only the active tip to an entry in the same session, preserving every historical branch. */
    @Override
    public SessionSnapshot switchTip(String sessionId, long expectedVersion, String targetEntryId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return JdbcTransactions.execute(dataSource, "switch session tip", connection -> {
            SessionSnapshot current = requireSession(connection, sessionId, true);
            verifyVersion(current, expectedVersion);
            Objects.requireNonNull(targetEntryId, "targetEntryId");
            if (!entryExists(connection, sessionId, targetEntryId)) {
                throw JaException.invalidArgument("Unknown target entry: " + targetEntryId);
            }
            if (targetEntryId.equals(current.tipEntryId())) {
                return current;
            }
            long updatedAt = System.currentTimeMillis();
            try (PreparedStatement statement = connection.prepareStatement(CAS_TIP)) {
                statement.setString(1, targetEntryId);
                statement.setLong(2, updatedAt);
                statement.setString(3, sessionId);
                statement.setLong(4, expectedVersion);
                if (statement.executeUpdate() != 1) {
                    throw casConflict(connection, sessionId, expectedVersion, current.version());
                }
            }
            return new SessionSnapshot(
                    current.key(),
                    current.version() + 1,
                    targetEntryId,
                    current.title(),
                    current.metadata(),
                    current.createdAt(),
                    Instant.ofEpochMilli(updatedAt));
        });
    }

    /** Replaces mutable header data with one version increment and no change to tree history. */
    @Override
    public SessionSnapshot updateMetadata(
            String sessionId, long expectedVersion, String title, Map<String, String> metadata) {
        Objects.requireNonNull(sessionId, "sessionId");
        return JdbcTransactions.execute(dataSource, "update session metadata", connection -> {
            SessionSnapshot current = requireSession(connection, sessionId, true);
            verifyVersion(current, expectedVersion);
            Objects.requireNonNull(metadata, "metadata");
            long updatedAt = System.currentTimeMillis();
            SessionSnapshot updated = new SessionSnapshot(
                    current.key(),
                    current.version() + 1,
                    current.tipEntryId(),
                    title,
                    metadata,
                    current.createdAt(),
                    Instant.ofEpochMilli(updatedAt));
            try (PreparedStatement statement = connection.prepareStatement(CAS_METADATA)) {
                statement.setString(1, updated.title());
                statement.setString(2, codec.metadataToJson(updated.metadata()));
                statement.setLong(3, updatedAt);
                statement.setString(4, sessionId);
                statement.setLong(5, expectedVersion);
                if (statement.executeUpdate() != 1) {
                    throw casConflict(connection, sessionId, expectedVersion, current.version());
                }
            }
            return updated;
        });
    }

    /** Loads all branches in revision/append order after requiring the owning session to exist. */
    @Override
    public List<SessionEntry> loadEntries(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        String sql = "SELECT " + ENTRY_COLUMNS + " FROM ja_session_entry "
                + "WHERE session_id = ? ORDER BY revision ASC, id ASC";
        try (Connection connection = dataSource.getConnection()) {
            requireSession(connection, sessionId, false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<SessionEntry> entries = new ArrayList<>();
                    while (rows.next()) {
                        entries.add(codec.entryFrom(rows));
                    }
                    return List.copyOf(entries);
                }
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("load session entries", error);
        }
    }

    /** Finds an idempotency binding only after applying the SPI's required-session check. */
    @Override
    public Optional<String> findRunIdByOperationKey(String sessionId, String operationKey) {
        Objects.requireNonNull(sessionId, "sessionId");
        try (Connection connection = dataSource.getConnection()) {
            requireSession(connection, sessionId, false);
            Objects.requireNonNull(operationKey, "operationKey");
            return findRunId(connection, sessionId, operationKey);
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find session operation", error);
        }
    }

    /** Records an operation once under the session lock, rejecting reuse by a different run. */
    @Override
    public void recordRunOperation(String sessionId, String operationKey, String runId) {
        Objects.requireNonNull(sessionId, "sessionId");
        try {
            JdbcTransactions.execute(dataSource, "record session operation", connection -> {
                requireSession(connection, sessionId, true);
                Objects.requireNonNull(operationKey, "operationKey");
                Objects.requireNonNull(runId, "runId");
                Optional<String> existing = findRunId(connection, sessionId, operationKey);
                if (existing.isPresent()) {
                    if (!existing.get().equals(runId)) {
                        throw operationConflict(sessionId, operationKey, existing.get());
                    }
                    return null;
                }
                try (PreparedStatement statement = connection.prepareStatement(INSERT_OPERATION)) {
                    statement.setString(1, sessionId);
                    statement.setString(2, operationKey);
                    statement.setString(3, runId);
                    statement.setLong(4, System.currentTimeMillis());
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("Operation insert did not affect exactly one row");
                    }
                }
                return null;
            });
        } catch (SessionStorageException error) {
            // A driver without effective row-lock semantics can still race on the primary key.
            if (operationKey != null && runId != null && JdbcTransactions.isDuplicateKey(error)) {
                Optional<String> existing = findRunIdByOperationKey(sessionId, operationKey);
                if (existing.isPresent()) {
                    if (existing.get().equals(runId)) {
                        return;
                    }
                    throw operationConflict(sessionId, operationKey, existing.get());
                }
            }
            throw error;
        }
    }

    /** Validates and inserts a non-empty batch, then performs one atomic version/tip CAS update. */
    private SessionSnapshot appendBatch(
            Connection connection,
            SessionSnapshot current,
            long expectedVersion,
            List<SessionEntry> entries) throws SQLException {
        String sessionId = current.sessionId();
        List<SessionEntry> batch = new ArrayList<>(entries);
        Set<String> entryIds = loadEntryIds(connection, sessionId);
        String expectedParentId = current.tipEntryId();
        long expectedRevision = current.version();
        for (SessionEntry entry : batch) {
            expectedRevision++;
            validateEntry(entry, sessionId, expectedParentId, expectedRevision, entryIds);
            expectedParentId = entry.id();
        }
        insertEntries(connection, batch);
        long updatedAt = System.currentTimeMillis();
        String newTip = batch.getLast().id();
        try (PreparedStatement statement = connection.prepareStatement(CAS_APPEND)) {
            // SessionState advances once per entry, including every element of a batch.
            statement.setLong(1, batch.size());
            statement.setString(2, newTip);
            statement.setLong(3, updatedAt);
            statement.setString(4, sessionId);
            statement.setLong(5, expectedVersion);
            if (statement.executeUpdate() != 1) {
                throw casConflict(connection, sessionId, expectedVersion, current.version());
            }
        }
        return new SessionSnapshot(
                current.key(),
                expectedRevision,
                newTip,
                current.title(),
                current.metadata(),
                current.createdAt(),
                Instant.ofEpochMilli(updatedAt));
    }

    /** Checks identity, revision, parent linkage, and per-session id uniqueness in SPI order. */
    private static void validateEntry(
            SessionEntry entry,
            String sessionId,
            String expectedParentId,
            long expectedRevision,
            Set<String> entryIds) {
        Objects.requireNonNull(entry, "entry");
        if (!sessionId.equals(entry.sessionId())) {
            throw JaException.invalidArgument("Entry sessionId does not match the target session");
        }
        if (entry.revision() != expectedRevision) {
            throw JaException.invalidArgument(
                    "Entry revision must be " + expectedRevision + " but was " + entry.revision());
        }
        if (!Objects.equals(expectedParentId, entry.parentId())) {
            throw JaException.invalidArgument("Entry parentId does not continue the current tip");
        }
        if (!entryIds.add(entry.id())) {
            throw JaException.invalidArgument("Duplicate session entry id: " + entry.id());
        }
    }

    /** Inserts all entry rows with one reusable parameterized statement. */
    private void insertEntries(Connection connection, List<SessionEntry> entries) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ENTRY)) {
            for (SessionEntry entry : entries) {
                statement.setString(1, entry.id());
                statement.setString(2, entry.sessionId());
                statement.setString(3, entry.parentId());
                statement.setLong(4, entry.revision());
                statement.setString(5, entry.type().name());
                statement.setString(6, codec.payloadToJson(entry.payload()));
                statement.setLong(7, entry.createdAt().toEpochMilli());
                statement.addBatch();
            }
            int[] counts = statement.executeBatch();
            for (int count : counts) {
                if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                    throw new SQLException("Session entry batch insert did not affect exactly one row");
                }
            }
        }
    }

    /** Returns the current header or the exact domain missing-session failure. */
    private SessionSnapshot requireSession(Connection connection, String sessionId, boolean forUpdate)
            throws SQLException {
        Objects.requireNonNull(sessionId, "sessionId");
        SessionSnapshot snapshot = findSession(connection, sessionId, forUpdate);
        if (snapshot == null) {
            throw new SessionNotFoundException(sessionId);
        }
        return snapshot;
    }

    /** Reads a header with an optional row lock using only explicit columns. */
    private SessionSnapshot findSession(Connection connection, String sessionId) throws SQLException {
        return findSession(connection, sessionId, false);
    }

    /** Reads a header with an optional row lock using only explicit columns. */
    private SessionSnapshot findSession(Connection connection, String sessionId, boolean forUpdate)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                forUpdate ? SELECT_SESSION_FOR_UPDATE : SELECT_SESSION)) {
            statement.setString(1, sessionId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? codec.snapshotFrom(row) : null;
            }
        }
    }

    /** Loads the ids used by the same duplicate-identity rule as the in-memory state machine. */
    private static Set<String> loadEntryIds(Connection connection, String sessionId) throws SQLException {
        Set<String> ids = new HashSet<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM ja_session_entry WHERE session_id = ?")) {
            statement.setString(1, sessionId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getString("id"));
                }
            }
        }
        return ids;
    }

    /** Checks target ownership as well as existence before allowing a branch switch. */
    private static boolean entryExists(Connection connection, String sessionId, String entryId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM ja_session_entry WHERE session_id = ? AND id = ?")) {
            statement.setString(1, sessionId);
            statement.setString(2, entryId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    /** Reads one operation binding without changing the aggregate version. */
    private static Optional<String> findRunId(
            Connection connection, String sessionId, String operationKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT run_id FROM ja_session_operation WHERE session_id = ? AND operation_key = ?")) {
            statement.setString(1, sessionId);
            statement.setString(2, operationKey);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? Optional.of(row.getString("run_id")) : Optional.empty();
            }
        }
    }

    /** Executes a fixed one-parameter delete statement. */
    private static void executeUpdate(Connection connection, String sql, String value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, value);
            statement.executeUpdate();
        }
    }

    /** Applies the SPI version-first conflict rule. */
    private static void verifyVersion(SessionSnapshot current, long expectedVersion) {
        if (current.version() != expectedVersion) {
            throw new SessionConflictException(
                    current.sessionId(), expectedVersion, current.version());
        }
    }

    /** Applies the SPI tip conflict rule after the version check. */
    private static void verifyTip(
            SessionSnapshot current, String expectedTipEntryId, long expectedVersion) {
        if (!Objects.equals(expectedTipEntryId, current.tipEntryId())) {
            throw new SessionConflictException(
                    current.sessionId(),
                    expectedVersion,
                    current.version(),
                    "Session tip conflict: expected " + expectedTipEntryId + " but actual is "
                            + current.tipEntryId(),
                    null);
        }
    }

    /** Reads the actual version after a failed CAS so the domain conflict never reports stale diagnostics. */
    private static SessionConflictException casConflict(
            Connection connection, String sessionId, long expectedVersion, long fallbackActualVersion)
            throws SQLException {
        long actualVersion = fallbackActualVersion;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT version FROM ja_session WHERE id = ?")) {
            statement.setString(1, sessionId);
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    actualVersion = row.getLong("version");
                }
            }
        }
        return new SessionConflictException(sessionId, expectedVersion, actualVersion);
    }

    /** Creates the exact non-version conflict used for conflicting idempotency-key reuse. */
    private static SessionConflictException operationConflict(
            String sessionId, String operationKey, String existingRunId) {
        return new SessionConflictException(
                sessionId,
                "Operation key '" + operationKey + "' is already bound to run '" + existingRunId + "'");
    }

    /** Returns the current UTC instant at the schema's millisecond precision. */
    private static Instant now() {
        return Instant.ofEpochMilli(System.currentTimeMillis());
    }

    /** Normalizes nullable partition values exactly like {@link SessionKey}. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
