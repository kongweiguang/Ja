/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.BatchClosureValidator;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.PostToolCheckpoint;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * DDD repository adapter which persists tenant-partitioned session aggregates, runs, approval
 * transactions, and attachments with relational transactions and optimistic compare-and-set.
 *
 * <p>Every statement is scoped by the full {@link SessionKey} identity so equal session, run,
 * batch, approval, or attachment ids in different tenants or users can never observe or mutate each
 * other's rows. Consistent row-lock ordering is {@code ja_session -> ja_session_run ->
 * ja_approval_batch -> ja_approval_request ORDER BY call_index}. The store borrows and returns JDBC
 * connections and never closes the injected {@link DataSource}.
 *
 * @author kongweiguang
 */
public final class JdbcSessionStore implements SessionStore {
    private static final String SESSION_COLUMNS =
            "id, tenant_id, user_id, version, tip_entry_id, title, metadata_json, "
                    + "created_at_ms, updated_at_ms";
    private static final String ENTRY_COLUMNS =
            "tenant_id, user_id, id, session_id, parent_id, revision, entry_type, payload_json, "
                    + "created_at_ms";
    private static final String RUN_COLUMNS =
            "tenant_id, user_id, session_id, run_id, run_state, run_version, "
                    + "first_entry_id, final_entry_id, turn_count, usage_json, active_duration_ms, "
                    + "output_contract_id, output_contract_fingerprint, parent_session_id, "
                    + "parent_run_id, subrun_depth, error_code, error_message, created_at_ms, "
                    + "updated_at_ms, completed_at_ms, execution_owner, execution_generation, "
                    + "execution_lease_expires_at_ms";
    private static final String BATCH_COLUMNS =
            "tenant_id, user_id, session_id, batch_id, run_id, turn_index, assistant_entry_id, "
                    + "expected_session_version, expected_tip_entry_id, batch_state, batch_version, "
                    + "policy_revision, frozen_batch_json, continuation_json, claim_id, claimed_at_ms, "
                    + "created_at_ms, updated_at_ms, completed_at_ms, lease_expires_at_ms";
    private static final String REQUEST_COLUMNS =
            "tenant_id, user_id, session_id, approval_id, batch_id, call_index, tool_call_id, "
                    + "tool_name, expected_session_version, argument_summary_json, request_reason, "
                    + "approval_status, decision, decision_reason, decided_by, created_at_ms, "
                    + "expires_at_ms, decided_at_ms, updated_at_ms";

    private static final String SELECT_SESSION =
            "SELECT " + SESSION_COLUMNS
                    + " FROM ja_session WHERE tenant_id = ? AND user_id = ? AND id = ?";
    private static final String SELECT_SESSION_FOR_UPDATE = SELECT_SESSION + " FOR UPDATE";
    private static final String INSERT_SESSION =
            "INSERT INTO ja_session (id, tenant_id, user_id, version, tip_entry_id, title, "
                    + "metadata_json, created_at_ms, updated_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_ENTRY =
            "INSERT INTO ja_session_entry (tenant_id, user_id, id, session_id, parent_id, revision, "
                    + "entry_type, payload_json, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_OPERATION =
            "INSERT INTO ja_session_operation (tenant_id, user_id, session_id, operation_key, "
                    + "run_id, created_at_ms) VALUES (?, ?, ?, ?, ?, ?)";
    private static final String INSERT_RUN =
            "INSERT INTO ja_session_run (tenant_id, user_id, session_id, run_id, run_state, "
                    + "run_version, first_entry_id, final_entry_id, turn_count, usage_json, "
                    + "active_duration_ms, output_contract_id, output_contract_fingerprint, "
                    + "parent_session_id, parent_run_id, subrun_depth, error_code, error_message, "
                    + "created_at_ms, updated_at_ms, completed_at_ms, execution_owner, "
                    + "execution_generation, execution_lease_expires_at_ms) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_RUN =
            "SELECT " + RUN_COLUMNS
                    + " FROM ja_session_run WHERE tenant_id = ? AND user_id = ? "
                    + "AND session_id = ? AND run_id = ?";
    private static final String SELECT_RUN_FOR_UPDATE = SELECT_RUN + " FOR UPDATE";
    private static final String SELECT_SESSION_RUNS =
            "SELECT " + RUN_COLUMNS + " FROM ja_session_run "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "ORDER BY created_at_ms ASC, run_id ASC";
    private static final String SELECT_CHILD_RUNS =
            "SELECT " + RUN_COLUMNS + " FROM ja_session_run "
                    + "WHERE tenant_id = ? AND user_id = ? AND parent_session_id = ? "
                    + "AND parent_run_id = ? ORDER BY created_at_ms ASC, run_id ASC";
    private static final String SELECT_ACTIVE_RUN =
            "SELECT run_id FROM ja_session_run "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_state IN ('ACCEPTED', 'RUNNING', 'COMPACTING') LIMIT 1";
    private static final long MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024;
    private static final String INSERT_ATTACHMENT =
            "INSERT INTO ja_session_attachment (tenant_id, user_id, session_id, attachment_id, "
                    + "entry_id, block_index, modality, mime_type, file_name, size_bytes, sha256, "
                    + "content_data, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_ATTACHMENT =
            "SELECT tenant_id, user_id, session_id, attachment_id, modality, mime_type, file_name, "
                    + "size_bytes, sha256, content_data "
                    + "FROM ja_session_attachment WHERE tenant_id = ? AND user_id = ? "
                    + "AND session_id = ? AND attachment_id = ?";
    private static final String INSERT_BATCH =
            "INSERT INTO ja_approval_batch (tenant_id, user_id, session_id, batch_id, run_id, "
                    + "turn_index, assistant_entry_id, expected_session_version, "
                    + "expected_tip_entry_id, batch_state, batch_version, policy_revision, "
                    + "frozen_batch_json, continuation_json, claim_id, claimed_at_ms, "
                    + "created_at_ms, updated_at_ms, completed_at_ms, lease_expires_at_ms) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_BATCH =
            "SELECT " + BATCH_COLUMNS + " FROM ja_approval_batch "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ?";
    private static final String SELECT_BATCH_FOR_UPDATE = SELECT_BATCH + " FOR UPDATE";
    private static final String SELECT_OPEN_BATCH =
            "SELECT " + BATCH_COLUMNS + " FROM ja_approval_batch "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND batch_state IN ('WAITING', 'READY', 'EXECUTING', 'OUTCOME_UNKNOWN') "
                    + "ORDER BY created_at_ms ASC, batch_id ASC LIMIT 1";
    private static final String INSERT_REQUEST =
            "INSERT INTO ja_approval_request (tenant_id, user_id, session_id, approval_id, "
                    + "batch_id, call_index, tool_call_id, tool_name, expected_session_version, "
                    + "argument_summary_json, request_reason, approval_status, decision, "
                    + "decision_reason, decided_by, created_at_ms, expires_at_ms, decided_at_ms, "
                    + "updated_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String CAS_APPEND =
            "UPDATE ja_session SET version = version + ?, tip_entry_id = ?, updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND id = ? AND version = ?";
    private static final String CAS_TIP =
            "UPDATE ja_session SET version = version + 1, tip_entry_id = ?, updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND id = ? AND version = ?";
    private static final String CAS_METADATA =
            "UPDATE ja_session SET version = version + 1, title = ?, metadata_json = ?, "
                    + "updated_at_ms = ? WHERE tenant_id = ? AND user_id = ? AND id = ? AND version = ?";
    private static final String UPDATE_RUN_FULL =
            "UPDATE ja_session_run SET run_state = ?, run_version = ?, first_entry_id = ?, "
                    + "final_entry_id = ?, turn_count = ?, usage_json = ?, active_duration_ms = ?, "
                    + "output_contract_id = ?, output_contract_fingerprint = ?, "
                    + "parent_session_id = ?, parent_run_id = ?, subrun_depth = ?, error_code = ?, "
                    + "error_message = ?, created_at_ms = ?, updated_at_ms = ?, completed_at_ms = ?, "
                    + "execution_owner = ?, execution_generation = ?, execution_lease_expires_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ?";

    private final DataSource dataSource;
    private final JdbcSessionCodec codec;
    private final JdbcApprovalCodec approvalCodec;

    /** Creates a store with the default Jackson JSON codec; call {@link JdbcSessionSchema#install(DataSource)} first. */
    public JdbcSessionStore(DataSource dataSource) {
        this(dataSource, new JacksonJsonCodec());
    }

    /** Creates a store with an explicit JSON codec and a host-owned data source. */
    public JdbcSessionStore(DataSource dataSource, JsonCodec codec) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        JsonCodec supplied = Objects.requireNonNull(codec, "codec");
        this.codec = new JdbcSessionCodec(supplied);
        this.approvalCodec = new JdbcApprovalCodec(supplied);
    }

    /** Creates a version-zero header inside one tenant partition, rejecting duplicate identities. */
    @Override
    public SessionSnapshot createSession(SessionKey key, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(metadata, "metadata");
        Instant now = now();
        SessionSnapshot snapshot = new SessionSnapshot(key, 0L, null, title, metadata, now, now);
        try {
            return JdbcTransactions.execute(dataSource, "create session", connection -> {
                insertSessionHeader(connection, snapshot);
                return snapshot;
            });
        } catch (SessionStorageException error) {
            if (JdbcTransactions.isDuplicateKey(error)) {
                long actualVersion = findSession(key)
                        .map(SessionSnapshot::version)
                        .orElse(0L);
                throw new SessionConflictException(key.sessionId(), 0L, actualVersion);
            }
            throw error;
        }
    }

    /** Finds a header by its full tenant-scoped identity without exposing a nullable domain snapshot. */
    @Override
    public Optional<SessionSnapshot> findSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        try (Connection connection = dataSource.getConnection()) {
            return Optional.ofNullable(findSession(connection, key, false));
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
                    SessionSnapshot snapshot = codec.snapshotFrom(rows);
                    if (!snapshot.key().tenantId().equals(normalizedTenant)
                            || !snapshot.key().userId().equals(normalizedUser)) {
                        throw identityMismatch(
                                "session listing",
                                new SessionKey(normalizedTenant, normalizedUser, snapshot.sessionId()),
                                snapshot.key());
                    }
                    snapshots.add(snapshot);
                }
                return List.copyOf(snapshots);
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("list sessions", error);
        }
    }

    /** Deletes only the addressed tenant's children and header atomically; absent identity is a no-op. */
    @Override
    public void deleteSession(SessionKey key) {
        Objects.requireNonNull(key, "key");
        JdbcTransactions.execute(dataSource, "delete session", connection -> {
            SessionSnapshot current = findSession(connection, key, true);
            if (current == null) {
                return null;
            }
            requireNoOpenBatch(connection, key);
            executeScopedIdentityUpdate(
                    connection,
                    "DELETE FROM ja_session_operation "
                            + "WHERE tenant_id = ? AND user_id = ? AND session_id = ?",
                    key,
                    key.sessionId());
            executeScopedIdentityUpdate(
                    connection,
                    "DELETE FROM ja_session_entry "
                            + "WHERE tenant_id = ? AND user_id = ? AND session_id = ?",
                    key,
                    key.sessionId());
            executeScopedIdentityUpdate(
                    connection,
                    "DELETE FROM ja_session WHERE tenant_id = ? AND user_id = ? AND id = ?",
                    key,
                    key.sessionId());
            return null;
        });
    }

    /** Appends a complete linear batch while holding the session row lock and checking both CAS values. */
    @Override
    public SessionSnapshot appendEntries(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries) {
        return appendEntriesInternal(
                key, expectedVersion, expectedTipEntryId, entries, null, null, false);
    }

    /** Appends entries after resolving the current token for a legacy owner-id call. */
    @Override
    public SessionSnapshot appendEntriesOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            String ownerId) {
        return appendEntriesInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                entries,
                expectedRunId,
                requireOwnership(key, expectedRunId, ownerId),
                true);
    }

    /** Appends entries only under the exact current owner-and-generation fence. */
    @Override
    public SessionSnapshot appendEntriesOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            RunOwnership ownership) {
        return appendEntriesInternal(
                key, expectedVersion, expectedTipEntryId, entries, expectedRunId, ownership, true);
    }

    /** Commits one optionally fenced entry append while holding session and run row locks. */
    private SessionSnapshot appendEntriesInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String expectedRunId,
            RunOwnership ownership,
            boolean fenced) {
        Objects.requireNonNull(key, "key");
        try {
            return JdbcTransactions.execute(dataSource, "append session entries", connection -> {
                SessionSnapshot current = requireSession(connection, key, true);
                if (fenced) {
                    lockOwnedRun(connection, key, expectedRunId);
                    verifyRunOwnership(
                            connection, key, findRunRow(connection, key, expectedRunId), ownership);
                }
                requireNoOpenBatch(connection, key);
                Objects.requireNonNull(entries, "newEntries");
                verifyVersion(current, expectedVersion);
                verifyTip(current, expectedTipEntryId, expectedVersion);
                if (entries.isEmpty()) {
                    return current;
                }
                List<SessionEntry> batch = validateBatch(connection, key, current, entries);
                insertEntries(connection, key, batch);
                return commitAppendCas(connection, key, current, expectedVersion, batch);
            });
        } catch (SessionStorageException error) {
            // Some drivers may report a unique revision race before the header CAS can be attempted.
            if (JdbcTransactions.isDuplicateKey(error)) {
                SessionSnapshot actual = findSession(key)
                        .orElseThrow(() -> new SessionNotFoundException(key.sessionId()));
                verifyVersion(actual, expectedVersion);
                verifyTip(actual, expectedTipEntryId, expectedVersion);
            }
            throw error;
        }
    }

    /**
     * Appends entries and binds an idempotency operation in one JDBC transaction.
     *
     * <p>The session header row is locked first, then the operation key is checked before any
     * open-batch guard or optimistic-lock validation so retries of an already committed operation
     * return the current snapshot without appending entries or advancing the version.
     */
    @Override
    public OperationAppendResult appendEntriesWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            List<SessionEntry> entries,
            String operationKey,
            String proposedRunId) {
        Objects.requireNonNull(key, "key");
        try {
            return JdbcTransactions.execute(dataSource, "append session entries with operation", connection -> {
                SessionSnapshot current = requireSession(connection, key, true);
                Objects.requireNonNull(entries, "newEntries");
                String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
                String validRunId = OperationKeys.requireValidRunId(proposedRunId);
                Optional<String> existing = findRunId(connection, key, validOperationKey);
                if (existing.isPresent()) {
                    return new OperationAppendResult(current, existing.get(), true);
                }
                requireNoOpenBatch(connection, key);
                verifyVersion(current, expectedVersion);
                verifyTip(current, expectedTipEntryId, expectedVersion);
                if (entries.isEmpty()) {
                    insertOperation(connection, key, validOperationKey, validRunId);
                    return new OperationAppendResult(current, validRunId, false);
                }
                List<SessionEntry> batch = validateBatch(connection, key, current, entries);
                insertEntries(connection, key, batch);
                insertOperation(connection, key, validOperationKey, validRunId);
                SessionSnapshot updated = commitAppendCas(connection, key, current, expectedVersion, batch);
                return new OperationAppendResult(updated, validRunId, false);
            });
        } catch (SessionStorageException error) {
            // A driver without effective row-lock semantics can still race on the operation primary key.
            if (JdbcTransactions.isDuplicateKey(error)) {
                Optional<String> existing = findRunIdByOperationKey(key, operationKey);
                if (existing.isPresent()) {
                    SessionSnapshot current = findSession(key)
                            .orElseThrow(() -> new SessionNotFoundException(key.sessionId()));
                    return new OperationAppendResult(current, existing.get(), true);
                }
            }
            throw error;
        }
    }

    /** Moves only the active tip to an entry in the same tenant-scoped session, preserving branches. */
    @Override
    public SessionSnapshot switchTip(SessionKey key, long expectedVersion, String targetEntryId) {
        Objects.requireNonNull(key, "key");
        return JdbcTransactions.execute(dataSource, "switch session tip", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            requireNoOpenBatch(connection, key);
            verifyVersion(current, expectedVersion);
            Objects.requireNonNull(targetEntryId, "targetEntryId");
            if (!entryExists(connection, key, targetEntryId)) {
                throw JaException.invalidArgument("Unknown target entry: " + targetEntryId);
            }
            if (targetEntryId.equals(current.tipEntryId())) {
                return current;
            }
            long updatedAt = System.currentTimeMillis();
            try (PreparedStatement statement = connection.prepareStatement(CAS_TIP)) {
                statement.setString(1, targetEntryId);
                statement.setLong(2, updatedAt);
                statement.setString(3, key.tenantId());
                statement.setString(4, key.userId());
                statement.setString(5, key.sessionId());
                statement.setLong(6, expectedVersion);
                if (statement.executeUpdate() != 1) {
                    throw casConflict(connection, key, expectedVersion, current.version());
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
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
        Objects.requireNonNull(key, "key");
        return JdbcTransactions.execute(dataSource, "update session metadata", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            requireNoOpenBatch(connection, key);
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
                statement.setString(4, key.tenantId());
                statement.setString(5, key.userId());
                statement.setString(6, key.sessionId());
                statement.setLong(7, expectedVersion);
                if (statement.executeUpdate() != 1) {
                    throw casConflict(connection, key, expectedVersion, current.version());
                }
            }
            return updated;
        });
    }

    /** Loads all branches in revision/append order after requiring the owning tenant session to exist. */
    @Override
    public List<SessionEntry> loadEntries(SessionKey key) {
        Objects.requireNonNull(key, "key");
        String sql = "SELECT " + ENTRY_COLUMNS + " FROM ja_session_entry "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                + "ORDER BY revision ASC, id ASC";
        try (Connection connection = dataSource.getConnection()) {
            requireSession(connection, key, false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, key.tenantId());
                statement.setString(2, key.userId());
                statement.setString(3, key.sessionId());
                try (ResultSet rows = statement.executeQuery()) {
                    List<SessionEntry> entries = new ArrayList<>();
                    while (rows.next()) {
                        if (!key.tenantId().equals(rows.getString("tenant_id"))
                                || !key.userId().equals(rows.getString("user_id"))
                                || !key.sessionId().equals(rows.getString("session_id"))) {
                            throw new SessionStorageException(
                                    "Database identity mismatch while loading session entries for "
                                            + key,
                                    null);
                        }
                        SessionEntry entry = codec.entryFrom(rows);
                        if (!key.sessionId().equals(entry.sessionId())) {
                            throw new SessionStorageException(
                                    "Database identity mismatch while loading session entry "
                                            + entry.id(),
                                    null);
                        }
                        entries.add(entry);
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
    public Optional<String> findRunIdByOperationKey(SessionKey key, String operationKey) {
        Objects.requireNonNull(key, "key");
        try (Connection connection = dataSource.getConnection()) {
            requireSession(connection, key, false);
            Objects.requireNonNull(operationKey, "operationKey");
            return findRunId(connection, key, operationKey);
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find session operation", error);
        }
    }

    /** Records an operation once under the session lock, rejecting reuse by a different run. */
    @Override
    public void recordRunOperation(SessionKey key, String operationKey, String runId) {
        Objects.requireNonNull(key, "key");
        try {
            JdbcTransactions.execute(dataSource, "record session operation", connection -> {
                requireSession(connection, key, true);
                String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
                String validRunId = OperationKeys.requireValidRunId(runId);
                recordOperationBinding(connection, key, validOperationKey, validRunId);
                return null;
            });
        } catch (SessionStorageException error) {
            // A driver without effective row-lock semantics can still race on the primary key.
            if (JdbcTransactions.isDuplicateKey(error)
                    && operationKey != null
                    && runId != null) {
                String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
                String validRunId = OperationKeys.requireValidRunId(runId);
                Optional<String> existing = findRunIdByOperationKey(key, validOperationKey);
                if (existing.isPresent()) {
                    if (existing.get().equals(validRunId)) {
                        return;
                    }
                    throw operationConflict(key.sessionId(), validOperationKey, existing.get());
                }
            }
            throw error;
        }
    }

    /** Records the internal completion marker while keeping the reserved namespace closed to callers. */
    @Override
    public void recordCompletedOperation(SessionKey key, String operationKey, String runId) {
        Objects.requireNonNull(key, "key");
        try {
            JdbcTransactions.execute(dataSource, "record completed session operation", connection -> {
                requireSession(connection, key, true);
                String completedKey = OperationKeys.completedKey(operationKey);
                String validRunId = OperationKeys.requireValidRunId(runId);
                recordOperationBinding(connection, key, completedKey, validRunId);
                return null;
            });
        } catch (SessionStorageException error) {
            if (JdbcTransactions.isDuplicateKey(error)
                    && operationKey != null
                    && runId != null) {
                String completedKey = OperationKeys.completedKey(operationKey);
                String validRunId = OperationKeys.requireValidRunId(runId);
                Optional<String> existing = findRunIdByOperationKey(key, completedKey);
                if (existing.isPresent()) {
                    if (existing.get().equals(validRunId)) {
                        return;
                    }
                    throw operationConflict(key.sessionId(), completedKey, existing.get());
                }
            }
            throw error;
        }
    }

    /** Appends an entry batch and stores its attachments atomically with session compare-and-set. */
    @Override
    public SessionSnapshot appendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch) {
        return appendBatchInternal(key, expectedVersion, expectedTipEntryId, batch, null, null, false);
    }

    /** Appends an attachment batch after resolving a legacy owner-id call. */
    @Override
    public SessionSnapshot appendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            String ownerId) {
        return appendBatchInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                batch,
                expectedRunId,
                requireOwnership(key, expectedRunId, ownerId),
                true);
    }

    /** Appends an attachment batch only under the exact owner-and-generation fence. */
    @Override
    public SessionSnapshot appendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            RunOwnership ownership) {
        return appendBatchInternal(
                key, expectedVersion, expectedTipEntryId, batch, expectedRunId, ownership, true);
    }

    /** Commits entries and attachment bodies under one optional execution fence. */
    private SessionSnapshot appendBatchInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String expectedRunId,
            RunOwnership ownership,
            boolean fenced) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batch, "batch");
        return JdbcTransactions.execute(dataSource, "append session batch", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            if (fenced) {
                lockOwnedRun(connection, key, expectedRunId);
                verifyRunOwnership(
                        connection, key, findRunRow(connection, key, expectedRunId), ownership);
            }
            requireNoOpenBatch(connection, key);
            verifyVersion(current, expectedVersion);
            verifyTip(current, expectedTipEntryId, expectedVersion);
            List<SessionEntry> entries = prepareBatchEntries(connection, key, current, batch);
            if (entries.isEmpty()) {
                return current;
            }
            insertEntries(connection, key, entries);
            insertAttachments(connection, key, entries, batch.attachments());
            return commitAppendCas(connection, key, current, expectedVersion, entries);
        });
    }

    /** Atomically appends an entry batch, stores attachments, and binds an operation key. */
    @Override
    public OperationAppendResult appendBatchWithOperation(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch batch,
            String operationKey,
            String proposedRunId) {
        Objects.requireNonNull(key, "key");
        return JdbcTransactions.execute(dataSource, "append session batch with operation", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            Objects.requireNonNull(batch, "batch");
            String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
            String validRunId = OperationKeys.requireValidRunId(proposedRunId);
            Optional<String> existing = findRunId(connection, key, validOperationKey);
            if (existing.isPresent()) {
                return new OperationAppendResult(current, existing.get(), true);
            }
            requireNoOpenBatch(connection, key);
            verifyVersion(current, expectedVersion);
            verifyTip(current, expectedTipEntryId, expectedVersion);
            List<SessionEntry> entries = prepareBatchEntries(connection, key, current, batch);
            if (entries.isEmpty()) {
                insertOperation(connection, key, validOperationKey, validRunId);
                return new OperationAppendResult(current, validRunId, false);
            }
            insertEntries(connection, key, entries);
            insertAttachments(connection, key, entries, batch.attachments());
            insertOperation(connection, key, validOperationKey, validRunId);
            SessionSnapshot updated = commitAppendCas(connection, key, current, expectedVersion, entries);
            return new OperationAppendResult(updated, validRunId, false);
        });
    }

    /** Finds one attachment by full tenant-scoped identity with a bounded binary stream read. */
    @Override
    public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(attachmentId, "attachmentId");
        try (Connection connection = dataSource.getConnection()) {
            return findAttachment(connection, key, attachmentId);
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find attachment", error);
        }
    }

    /** Reads one attachment through the caller's connection so pending queue refs resolve atomically. */
    private Optional<StoredAttachment> findAttachment(
            Connection connection, SessionKey key, String attachmentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ATTACHMENT)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, attachmentId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                try {
                    if (!key.tenantId().equals(row.getString("tenant_id"))
                            || !key.userId().equals(row.getString("user_id"))
                            || !key.sessionId().equals(row.getString("session_id"))
                            || !attachmentId.equals(row.getString("attachment_id"))) {
                        throw new SessionStorageException(
                                "Database identity mismatch while loading attachment "
                                        + attachmentId,
                                null);
                    }
                    long sizeBytes = row.getLong("size_bytes");
                    String fileName = row.getString("file_name");
                    AttachmentRef reference = new AttachmentRef(
                            row.getString("attachment_id"),
                            MediaModality.valueOf(row.getString("modality")),
                            row.getString("mime_type"),
                            fileName,
                            sizeBytes,
                            row.getString("sha256"));
                    byte[] content = readBoundedContent(row, sizeBytes);
                    verifyAttachmentDigest(reference, content);
                    return Optional.of(new StoredAttachment(reference, content));
                } catch (SessionStorageException error) {
                    throw error;
                } catch (RuntimeException error) {
                    throw new SessionStorageException("Cannot map attachment row", error);
                }
            }
        }
    }

    /** Finds one durable run lifecycle record by full tenant-scoped session and run identity. */
    @Override
    public Optional<StoredRun> findRun(SessionKey key, String runId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(runId, "runId");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_RUN)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, runId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                StoredRun run = runFrom(row);
                requireExactSessionKey(key, run.sessionKey(), "find run");
                return Optional.of(run);
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find run", error);
        }
    }

    /** Lists all durable runs owned by one session, ordered by creation time then run identity. */
    @Override
    public List<StoredRun> listRuns(SessionKey key) {
        Objects.requireNonNull(key, "key");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_SESSION_RUNS)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet rows = statement.executeQuery()) {
                List<StoredRun> runs = new ArrayList<>();
                while (rows.next()) {
                    StoredRun run = runFrom(rows);
                    requireExactSessionKey(key, run.sessionKey(), "list runs");
                    runs.add(run);
                }
                return List.copyOf(runs);
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("list runs", error);
        }
    }

    /** Lists child runs matching the parent partition, session identity, and parent run identity. */
    @Override
    public List<StoredRun> findChildRuns(SessionKey parentKey, String parentRunId) {
        Objects.requireNonNull(parentKey, "parentKey");
        Objects.requireNonNull(parentRunId, "parentRunId");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_CHILD_RUNS)) {
            statement.setString(1, parentKey.tenantId());
            statement.setString(2, parentKey.userId());
            statement.setString(3, parentKey.sessionId());
            statement.setString(4, parentRunId);
            try (ResultSet rows = statement.executeQuery()) {
                List<StoredRun> runs = new ArrayList<>();
                while (rows.next()) {
                    StoredRun run = runFrom(rows);
                    if (!parentKey.tenantId().equals(run.sessionKey().tenantId())
                            || !parentKey.userId().equals(run.sessionKey().userId())
                            || !parentKey.sessionId().equals(run.parentSessionId())) {
                        throw new SessionStorageException(
                                "Database identity mismatch while listing child runs for "
                                        + parentKey,
                                null);
                    }
                    runs.add(run);
                }
                return List.copyOf(runs);
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find child runs", error);
        }
    }

    /** Atomically starts a run by appending entries, attachments, operation binding, and run record. */
    @Override
    public OperationAppendResult startRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey) {
        return startRunInternal(
                key, expectedVersion, expectedTipEntryId, initialBatch, run, operationKey, null, null);
    }

    /** Starts a run with a durable owner and the store's default absolute lease. */
    @Override
    public OperationAppendResult startRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId) {
        Instant now = now();
        return startRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                initialBatch,
                run,
                operationKey,
                ownerId,
                now.plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Starts a run with an explicit absolute ownership lease deadline. */
    @Override
    public OperationAppendResult startRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt) {
        return startRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                initialBatch,
                run,
                operationKey,
                ownerId,
                leaseExpiresAt);
    }

    /** Commits initial entries, attachments, operation binding, run record, and ownership atomically. */
    private OperationAppendResult startRunInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch initialBatch,
            StoredRun run,
            String operationKey,
            String ownerId,
            Instant leaseExpiresAt) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(initialBatch, "initialBatch");
        Objects.requireNonNull(run, "run");
        return JdbcTransactions.execute(dataSource, "start run", connection -> {
            // Child runs lock the parent session first so durable child admission and parent
            // lifecycle mutations serialize across independent runtimes.
            String parentSessionId = run.parentSessionId();
            if (parentSessionId != null
                    && !parentSessionId.isBlank()
                    && !parentSessionId.equals(key.sessionId())) {
                findSession(
                        connection,
                        new SessionKey(key.tenantId(), key.userId(), parentSessionId),
                        true);
            }
            SessionSnapshot current = requireSession(connection, key, true);
            String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
            String runId = OperationKeys.requireValidRunId(run.runId());
            Optional<String> existing = findRunId(connection, key, validOperationKey);
            if (existing.isPresent()) {
                StoredRun existingRun = findRunRow(connection, key, existing.get());
                return new OperationAppendResult(
                        current,
                        existing.get(),
                        true,
                        existingRun == null ? null : existingRun.executionOwnership());
            }
            requireNoActiveRun(connection, key);
            requireNoOpenBatch(connection, key);
            if (!key.equals(run.sessionKey())) {
                throw JaException.invalidArgument("Run sessionKey must match the target session");
            }
            if (findRunRow(connection, key, runId) != null) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Run id '" + runId + "' already exists for this session");
            }
            verifyVersion(current, expectedVersion);
            verifyTip(current, expectedTipEntryId, expectedVersion);
            List<SessionEntry> entries = prepareBatchEntries(connection, key, current, initialBatch);
            if (!entries.isEmpty()) {
                insertEntries(connection, key, entries);
                insertAttachments(connection, key, entries, initialBatch.attachments());
            }
            StoredRun ownedRun = ownerId == null
                    ? run
                    : run.withExecutionOwnership(RunOwnership.first(ownerId, leaseExpiresAt));
            insertRun(connection, key, ownedRun);
            insertOperation(connection, key, validOperationKey, runId);
            SessionSnapshot updated = entries.isEmpty()
                    ? current
                    : commitAppendCas(connection, key, current, expectedVersion, entries);
            return new OperationAppendResult(
                    updated, runId, false, ownedRun.executionOwnership());
        });
    }

    /** Atomically finishes a run, appends final entries/attachments, and records completion markers. */
    @Override
    public SessionSnapshot finishRun(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                null);
    }

    /** Finishes a run after resolving the current token for a legacy owner-id call. */
    @Override
    public SessionSnapshot finishRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            String ownerId) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                requireOwnership(key, terminalRun.runId(), ownerId));
    }

    /** Finishes a run only under the exact current owner-and-generation fence. */
    @Override
    public SessionSnapshot finishRunOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            RunOwnership ownership) {
        return finishRunInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                finalBatch,
                terminalRun,
                operationKey,
                ownership);
    }

    /** Commits terminal entries, attachments, completion marker, run record, and fence atomically. */
    private SessionSnapshot finishRunInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            EntryBatch finalBatch,
            StoredRun terminalRun,
            String operationKey,
            RunOwnership ownership) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(finalBatch, "finalBatch");
        Objects.requireNonNull(terminalRun, "terminalRun");
        return JdbcTransactions.execute(dataSource, "finish run", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            String validOperationKey = OperationKeys.requireValidOperationKey(operationKey);
            String completedKey = OperationKeys.completedKey(validOperationKey);
            String runId = OperationKeys.requireValidRunId(terminalRun.runId());
            if (!lockRunRow(connection, key, runId)) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Run id '" + runId + "' does not exist for this session");
            }
            StoredRun existingRun = findRunRow(connection, key, runId);
            Optional<String> completed = findRunId(connection, key, completedKey);
            if (completed.isPresent()) {
                if (completed.get().equals(runId)) {
                    return current;
                }
                throw new SessionConflictException(
                        key.sessionId(),
                        "Completed operation key '" + completedKey
                                + "' is bound to another run");
            }
            requireNoOpenBatch(connection, key);
            verifyRunOwnership(connection, key, existingRun, ownership);
            if (!key.equals(terminalRun.sessionKey())) {
                throw JaException.invalidArgument("Run sessionKey must match the target session");
            }
            if (!terminalRun.state().isTerminal()) {
                throw JaException.invalidArgument("Terminal run record must be in a terminal state");
            }
            Optional<String> existingPublic = findRunId(connection, key, validOperationKey);
            if (existingPublic.isPresent() && !existingPublic.get().equals(runId)) {
                throw operationConflict(key.sessionId(), validOperationKey, existingPublic.get());
            }
            verifyVersion(current, expectedVersion);
            verifyTip(current, expectedTipEntryId, expectedVersion);
            List<SessionEntry> entries = prepareBatchEntries(connection, key, current, finalBatch);
            if (!entries.isEmpty()) {
                insertEntries(connection, key, entries);
                insertAttachments(connection, key, entries, finalBatch.attachments());
            }
            recordOperationBinding(connection, key, completedKey, runId);
            updateRunFull(
                    connection,
                    key,
                    terminalRun.withExecutionOwnership(existingRun.executionOwnership()));
            return entries.isEmpty()
                    ? current
                    : commitAppendCas(connection, key, current, current.version(), entries);
        });
    }

    /**
     * Atomically admits a child under the parent row lock and publishes its complete prepared aggregate.
     *
     * <p>The active-count predicate is evaluated after {@code SELECT ... FOR UPDATE} on the parent
     * session. Independent stores therefore cannot both observe the final free slot, and the child
     * header, entries, attachments, initial run, operation binding, and ownership commit or roll back
     * together.
     */
    @Override
    public Optional<OperationAppendResult> admitChildRun(ChildRunAdmission admission) {
        Objects.requireNonNull(admission, "admission");
        return JdbcTransactions.execute(dataSource, "admit child run", connection -> {
            SessionKey parentKey = admission.parentKey();
            requireSession(connection, parentKey, true);
            String countSql = "SELECT COUNT(*) FROM ja_session_run "
                    + "WHERE tenant_id = ? AND user_id = ? AND parent_session_id = ? "
                    + "AND parent_run_id = ? AND run_state IN "
                    + "('ACCEPTED', 'RUNNING', 'WAITING_APPROVAL', 'CANCEL_REQUESTED')";
            long active;
            try (PreparedStatement statement = connection.prepareStatement(countSql)) {
                statement.setString(1, parentKey.tenantId());
                statement.setString(2, parentKey.userId());
                statement.setString(3, parentKey.sessionId());
                statement.setString(4, admission.parentRunId());
                try (ResultSet row = statement.executeQuery()) {
                    row.next();
                    active = row.getLong(1);
                }
            }
            if (active >= admission.maxConcurrentChildren()) {
                return Optional.empty();
            }
            SessionKey childKey = admission.childKey();
            SessionSnapshot existing = findSession(connection, childKey, false);
            if (existing != null) {
                throw new SessionConflictException(
                        childKey.sessionId(), 0L, existing.version());
            }
            insertSessionHeader(connection, admission.snapshot());
            insertEntries(connection, childKey, admission.entries());
            insertAttachments(
                    connection, childKey, admission.entries(), admission.attachments());
            insertRun(connection, childKey, admission.initialRun());
            insertOperation(
                    connection,
                    childKey,
                    admission.operationKey(),
                    admission.initialRun().runId());
            return Optional.of(new OperationAppendResult(
                    admission.snapshot(),
                    admission.initialRun().runId(),
                    false,
                    admission.initialRun().executionOwnership()));
        });
    }

    /** Atomically creates a child session with a frozen initial context seed and attachments. */
    @Override
    public SessionSnapshot createSeededSession(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments) {
        Objects.requireNonNull(childKey, "childKey");
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(seed, "seed");
        Objects.requireNonNull(attachments, "attachments");
        seed.validateTargetSession(childKey);
        List<StoredAttachment> attachmentCopies = List.copyOf(attachments);
        try {
            return JdbcTransactions.execute(dataSource, "create seeded session", connection -> {
                // Serialize child admission against the durable parent session row when the parent
                // exists; seeds derived from historical metadata remain valid without a parent row.
                if (!seed.sourceSessionKey().equals(childKey)) {
                    findSession(connection, seed.sourceSessionKey(), true);
                }
                SessionSnapshot existing = findSession(connection, childKey, false);
                if (existing != null) {
                    throw new SessionConflictException(
                            childKey.sessionId(), 0L, existing.version());
                }
                Instant now = now();
                List<SessionEntry> entries = new ArrayList<>();
                List<StoredAttachment> effectiveAttachments = new ArrayList<>(attachmentCopies);
                Map<String, AttachmentLocation> attachmentLocations = new LinkedHashMap<>();
                Set<String> consumedAttachmentIds = new HashSet<>();
                String parentId = null;
                long revision = 0L;
                Instant entryTime = seed.capturedAt();
                for (Message message : seed.messages()) {
                    revision++;
                    String id = "seed-" + UUID.randomUUID();
                    JsonObject payload = MessageCodec.toJson(message, content -> {
                        StoredAttachment matched = matchSeedAttachment(
                                content,
                                attachmentCopies,
                                consumedAttachmentIds,
                                effectiveAttachments);
                        consumedAttachmentIds.add(matched.reference().attachmentId());
                        return matched.reference();
                    });
                    recordAttachmentLocations(id, payload, attachmentLocations);
                    entries.add(new SessionEntry(
                            id,
                            childKey.sessionId(),
                            parentId,
                            revision,
                            EntryType.MESSAGE,
                            payload,
                            entryTime));
                    parentId = id;
                }
                revision++;
                String sourceId = "seed-" + UUID.randomUUID();
                JsonObject sourceRecord = JsonObject.builder()
                        .put("kind", "initial_context_seed")
                        .put("parentSessionId", seed.sourceSessionKey().sessionId())
                        .put("parentRunId", seed.parentRunId())
                        .put("sourceSessionVersion", seed.sourceSessionVersion())
                        .put(
                                "sourceTipEntryId",
                                seed.sourceTipEntryId() == null
                                        ? JsonNull.INSTANCE
                                        : new JsonString(seed.sourceTipEntryId()))
                        .put("depth", seed.depth())
                        .put("capturedAt", seed.capturedAt().toString())
                        .build();
                entries.add(new SessionEntry(
                        sourceId,
                        childKey.sessionId(),
                        parentId,
                        revision,
                        EntryType.CUSTOM,
                        sourceRecord,
                        entryTime));
                for (StoredAttachment attachment : attachmentCopies) {
                    if (!attachmentLocations.containsKey(attachment.reference().attachmentId())) {
                        throw JaException.invalidAttachment(
                                "Passed attachment is not referenced by seeded entries: "
                                        + attachment.reference().attachmentId());
                    }
                }
                SessionSnapshot snapshot = new SessionSnapshot(
                        childKey, revision, sourceId, title, metadata, now, now);
                insertSessionHeader(connection, snapshot);
                insertEntries(connection, childKey, entries);
                insertSeededAttachments(
                        connection, childKey, effectiveAttachments, attachmentLocations);
                return snapshot;
            });
        } catch (SessionStorageException error) {
            if (JdbcTransactions.isDuplicateKey(error)) {
                Optional<SessionSnapshot> existing = findSession(childKey);
                if (existing.isPresent()) {
                    throw new SessionConflictException(
                            childKey.sessionId(), 0L, existing.get().version());
                }
            }
            throw error;
        }
    }

    /** Finds the session's current non-terminal approval batch, if any. */
    @Override
    public Optional<StoredApprovalBatch> findOpenBatch(SessionKey key) {
        Objects.requireNonNull(key, "key");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_OPEN_BATCH)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                BatchRecord batch = batchRecordFrom(row, key);
                return Optional.of(storedBatchFrom(connection, key, batch));
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find open approval batch", error);
        }
    }

    /** Finds one approval batch by full session and batch identity in any state. */
    @Override
    public Optional<StoredApprovalBatch> findBatch(SessionKey key, String batchId) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_BATCH)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, batchId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                BatchRecord batch = batchRecordFrom(row, key);
                return Optional.of(storedBatchFrom(connection, key, batch));
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find approval batch", error);
        }
    }

    /** Atomically appends the assistant entry and freezes the suspended tool batch. */
    @Override
    public SessionSnapshot suspendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch) {
        return suspendBatchInternal(
                key, expectedVersion, expectedTipEntryId, assistantEntry, batch, null, false);
    }

    /** Suspends a batch after resolving the current token for a legacy owner-id call. */
    @Override
    public SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            String ownerId) {
        String runId = batch.continuation().runId();
        return suspendBatchInternal(
                key,
                expectedVersion,
                expectedTipEntryId,
                assistantEntry,
                batch,
                requireOwnership(key, runId, ownerId),
                true);
    }

    /** Suspends a batch only under the exact current owner-and-generation fence. */
    @Override
    public SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            RunOwnership ownership) {
        return suspendBatchInternal(
                key, expectedVersion, expectedTipEntryId, assistantEntry, batch, ownership, true);
    }

    /** Commits the assistant entry and frozen batch under one optional execution fence. */
    private SessionSnapshot suspendBatchInternal(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            RunOwnership ownership,
            boolean fenced) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(assistantEntry, "assistantEntry");
        Objects.requireNonNull(batch, "batch");
        return JdbcTransactions.execute(dataSource, "suspend approval batch", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            if (fenced) {
                String runId = batch.continuation().runId();
                lockOwnedRun(connection, key, runId);
                verifyRunOwnership(
                        connection, key, findRunRow(connection, key, runId), ownership);
            }
            requireNoOpenBatch(connection, key);
            if (!batch.sessionKey().equals(key)) {
                throw JaException.invalidArgument(
                        "Approval batch sessionKey does not match the session");
            }
            if (!assistantEntry.id().equals(batch.assistantEntryId())) {
                throw JaException.invalidArgument(
                        "Approval batch assistantEntryId does not match the assistant entry");
            }
            if (batch.expectedSessionVersion() != expectedVersion + 1L) {
                throw JaException.invalidArgument(
                        "Approval batch expectedSessionVersion must match the post-append version");
            }
            if (!Objects.equals(batch.expectedTipEntryId(), assistantEntry.id())) {
                throw JaException.invalidArgument(
                        "Approval batch expectedTipEntryId must match the assistant entry id");
            }
            verifyVersion(current, expectedVersion);
            verifyTip(current, expectedTipEntryId, expectedVersion);
            List<SessionEntry> entries = validateBatch(connection, key, current, List.of(assistantEntry));
            QueueAttachmentCollector queueAttachments = new QueueAttachmentCollector();
            String frozenBatchJson = approvalCodec.writeSuspendedBatch(batch, queueAttachments);
            String continuationJson = approvalCodec.writeContinuation(
                    batch.continuation(), queueAttachments);
            long nowMillis = System.currentTimeMillis();
            insertEntries(connection, key, entries);
            insertAttachments(connection, key, entries, queueAttachments.attachments());
            ensureRunForSuspend(connection, key, batch, assistantEntry, nowMillis);
            insertApprovalBatch(connection, key, batch, frozenBatchJson, continuationJson);
            insertApprovalRequests(connection, key, batch);
            return commitAppendCas(connection, key, current, expectedVersion, entries);
        });
    }

    /** Records one approval decision atomically with idempotency, conflict, and expiry rules. */
    @Override
    public DecisionWriteResult recordDecision(
            SessionKey key,
            ApprovalSubmission submission,
            String decidedBy,
            Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(submission, "submission");
        Instant nowMillis = Objects.requireNonNull(now, "now").truncatedTo(ChronoUnit.MILLIS);
        return JdbcTransactions.execute(dataSource, "record approval decision", connection -> {
            requireSession(connection, key, true);
            String validDecidedBy = requireIdentity(decidedBy, "decidedBy");
            String batchId = findBatchIdForApproval(connection, key, submission.approvalId());
            if (batchId == null) {
                throw JaException.approvalConflict(
                        "Unknown approval '" + submission.approvalId() + "'");
            }
            BatchRecord unlocked = loadBatchRow(connection, key, batchId, false);
            if (unlocked == null) {
                throw JaException.approvalConflict("Approval batch not found: " + batchId);
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, batchId, true);
            if (batch == null) {
                throw JaException.approvalConflict("Approval batch not found: " + batchId);
            }
            if (batch.state() == ApprovalBatchStatus.CANCELLED) {
                throw JaException.approvalConflict(
                        "Approval batch '" + batchId + "' is cancelled");
            }
            if (submission.expectedSessionVersion() != batch.expectedSessionVersion()) {
                throw JaException.approvalConflict(
                        "Approval submission expected session version "
                                + submission.expectedSessionVersion() + " but batch froze at "
                                + batch.expectedSessionVersion());
            }
            List<RequestRecord> requests = loadRequestRecords(connection, key, batch, true);
            RequestRecord target = requests.stream()
                    .filter(record -> record.request().approvalId().equals(submission.approvalId()))
                    .findFirst()
                    .orElseThrow(() -> JaException.approvalConflict(
                            "Unknown approval '" + submission.approvalId() + "'"));
            if (target.status() != ApprovalStatus.PENDING) {
                if (target.status() == ApprovalStatus.CANCELLED) {
                    throw JaException.approvalConflict(
                            "Approval '" + submission.approvalId() + "' was cancelled");
                }
                ApprovalStatus desired = ApprovalStatus.fromDecision(submission.decision());
                if (target.status() == desired) {
                    ApprovalBatchView view = batchView(
                            batch,
                            requests,
                            batch.batchVersion(),
                            nowMillis);
                    return new DecisionWriteResult(
                            view,
                            true,
                            batch.state() == ApprovalBatchStatus.READY);
                }
                throw JaException.approvalConflict(
                        "Approval '" + submission.approvalId()
                                + "' already has a different decision");
            }
            if (batch.state() != ApprovalBatchStatus.WAITING
                    && batch.state() != ApprovalBatchStatus.READY) {
                throw JaException.approvalConflict(
                        "Approval batch '" + batchId + "' is not open for decisions");
            }
            if (submission.decision() != ApprovalDecision.EXPIRED
                    && !nowMillis.isBefore(target.request().expiresAt())) {
                throw JaException.approvalExpired(
                        "Approval '" + submission.approvalId() + "' has expired");
            }
            ApprovalResolution resolution = new ApprovalResolution(
                    submission.approvalId(),
                    submission.decision(),
                    validDecidedBy,
                    submission.reason(),
                    nowMillis);
            String newStatus = ApprovalStatus.fromDecision(submission.decision()).name();
            int requestUpdated = updateRequestDecision(
                    connection,
                    key,
                    batchId,
                    submission.approvalId(),
                    newStatus,
                    submission.decision().name(),
                    resolution.reason(),
                    validDecidedBy,
                    nowMillis.toEpochMilli());
            if (requestUpdated != 1) {
                throw JaException.approvalConflict(
                        "Approval '" + submission.approvalId()
                                + "' changed concurrently or is no longer pending");
            }
            long newBatchVersion = batch.batchVersion() + 1;
            int batchUpdated = updateBatchVersion(
                    connection,
                    key,
                    batchId,
                    batch.batchVersion(),
                    newBatchVersion,
                    nowMillis.toEpochMilli());
            if (batchUpdated != 1) {
                throw JaException.approvalConflict(
                        "Approval batch '" + batchId + "' changed concurrently");
            }
            int pending = countPendingRequests(connection, key, batchId);
            boolean ready = pending == 0;
            if (ready && batch.state() == ApprovalBatchStatus.WAITING) {
                if (markBatchReady(
                                connection,
                                key,
                                batchId,
                                newBatchVersion,
                                nowMillis.toEpochMilli())
                        != 1) {
                    throw JaException.approvalConflict(
                            "Approval batch '" + batchId + "' cannot transition to READY");
                }
            }
            List<RequestRecord> updatedRequests =
                    loadRequestRecords(connection, key, batch, false);
            ApprovalBatchView view =
                    batchView(batch, updatedRequests, newBatchVersion, nowMillis);
            return new DecisionWriteResult(view, false, ready);
        });
    }

    /** Claims a READY batch for execution exactly once using batch-version compare-and-set. */
    @Override
    public Optional<ApprovalClaim> claimReadyBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            String claimId,
            Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(now, "now");
        if (claimId.isBlank()) {
            throw new IllegalArgumentException("claimId cannot be blank");
        }
        if (expectedBatchVersion < 0) {
            return Optional.empty();
        }
        String validBatchId = batchId;
        String validClaimId = claimId;
        Instant nowMillis = now.truncatedTo(ChronoUnit.MILLIS);
        return JdbcTransactions.execute(dataSource, "claim approval batch", connection -> {
            requireSession(connection, key, true);
            BatchRecord unlocked = loadBatchRow(connection, key, validBatchId, false);
            if (unlocked == null) {
                return Optional.empty();
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, validBatchId, true);
            if (batch == null
                    || batch.state() != ApprovalBatchStatus.READY
                    || batch.batchVersion() != expectedBatchVersion) {
                return Optional.empty();
            }
            String claimOwner = claimOwner(validClaimId);
            Instant leaseExpiresAt = claimOwner == null
                    ? null
                    : nowMillis.plus(RunOwnership.DEFAULT_LEASE);
            StoredRun existingRun = findRunRow(connection, key, batch.runId());
            if (existingRun != null && claimOwner != null) {
                RunOwnership current = existingRun.executionOwnership();
                long generation = current == null ? 1L : current.executionGeneration() + 1L;
                updateRunFull(
                        connection,
                        key,
                        existingRun.withExecutionOwnership(
                                new RunOwnership(claimOwner, generation, leaseExpiresAt)));
            }
            int updated = casClaimBatch(
                    connection,
                    key,
                    validBatchId,
                    expectedBatchVersion,
                    validClaimId,
                    nowMillis.toEpochMilli(),
                    leaseExpiresAt);
            if (updated != 1) {
                return Optional.empty();
            }
            updateRunState(
                    connection,
                    key,
                    batch.runId(),
                    RunState.RUNNING.name(),
                    nowMillis.toEpochMilli(),
                    null);
            SuspendedToolBatch suspended =
                    readSuspendedBatch(connection, key, batch);
            List<RequestRecord> requests = loadRequestRecords(connection, key, batch, true);
            List<ApprovalResolution> resolutions = authoritativeResolutions(requests, nowMillis);
            StoredRun claimedRun = findRunRow(connection, key, batch.runId());
            return Optional.of(new ApprovalClaim(
                    validBatchId,
                    validClaimId,
                    expectedBatchVersion + 1,
                    suspended,
                    resolutions,
                    claimedRun == null ? null : claimedRun.executionOwnership()));
        });
    }

    /** Atomically appends tool results and attachments and closes an owned executing batch. */
    @Override
    public SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            EntryBatch toolResultBatch) {
        return completeBatch(key, claim, toolResultBatch, null);
    }

    /** Commits tool results, batch completion, and the advanced post-tool checkpoint atomically. */
    @Override
    public SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            EntryBatch toolResultBatch,
            RunContinuation postToolContinuation) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResultBatch, "toolResultBatch");
        return JdbcTransactions.execute(dataSource, "complete approval batch", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            BatchRecord unlocked = loadBatchRow(connection, key, claim.batchId(), false);
            if (unlocked == null) {
                throw JaException.approvalConflict(
                        "Approval batch not found: " + claim.batchId());
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, claim.batchId(), true);
            if (batch == null) {
                throw JaException.approvalConflict(
                        "Approval batch not found: " + claim.batchId());
            }
            boolean completedSameClaim = batch.state() == ApprovalBatchStatus.COMPLETED
                    && Objects.equals(batch.claimId(), claim.claimId());
            if (!completedSameClaim
                    && (batch.state() != ApprovalBatchStatus.EXECUTING
                            || !Objects.equals(batch.claimId(), claim.claimId())
                            || batch.batchVersion() != claim.batchVersion())) {
                throw JaException.approvalConflict(
                        "Invalid or conflicting approval claim for batch " + claim.batchId());
            }
            List<RequestRecord> requestRecords =
                    loadRequestRecords(connection, key, batch, true);
            List<ApprovalResolution> authoritative = authoritativeResolutions(
                    requestRecords, claimedAt(batch));
            if (!authoritative.equals(claim.resolutions())) {
                throw JaException.invalidArgument(
                        "Approval resolutions do not match durable approval records for batch "
                                + claim.batchId());
            }
            if (completedSameClaim) {
                return current;
            }
            verifyRunOwnership(
                    connection,
                    key,
                    findRunRow(connection, key, batch.runId()),
                    claim.executionOwnership());
            if (current.version() != batch.expectedSessionVersion()) {
                throw JaException.approvalConflict(
                        "Session version does not match the frozen approval batch");
            }
            if (!Objects.equals(current.tipEntryId(), batch.expectedTipEntryId())) {
                throw JaException.approvalConflict(
                        "Session tip does not match the frozen approval batch");
            }
            SuspendedToolBatch suspended = readSuspendedBatch(connection, key, batch);
            BatchClosureValidator.validateCompletion(
                    suspended, authoritative, toolResultBatch.entries(), null);
            long nowMillis = System.currentTimeMillis();
            List<SessionEntry> transactionEntries =
                    new ArrayList<>(toolResultBatch.entries());
            List<StoredAttachment> transactionAttachments =
                    new ArrayList<>(toolResultBatch.attachments());
            if (postToolContinuation != null) {
                if (!batch.runId().equals(postToolContinuation.runId())) {
                    throw JaException.invalidArgument(
                            "Post-tool checkpoint runId does not match the completed batch");
                }
                QueueAttachmentCollector checkpointAttachments = new QueueAttachmentCollector();
                String parentId = transactionEntries.isEmpty()
                        ? batch.expectedTipEntryId()
                        : transactionEntries.getLast().id();
                long revision = current.version() + transactionEntries.size() + 1L;
                transactionEntries.add(PostToolCheckpoint.create(
                        key,
                        postToolContinuation,
                        parentId,
                        revision,
                        Instant.ofEpochMilli(nowMillis),
                        checkpointAttachments));
                transactionAttachments.addAll(checkpointAttachments.attachments());
            }
            EntryBatch transactionBatch =
                    new EntryBatch(transactionEntries, transactionAttachments);
            List<SessionEntry> entries =
                    prepareBatchEntries(connection, key, current, transactionBatch);
            if (!entries.isEmpty()) {
                insertEntries(connection, key, entries);
                insertAttachments(connection, key, entries, transactionAttachments);
            }
            int batchUpdated = completeBatchRow(
                    connection,
                    key,
                    claim.batchId(),
                    claim.claimId(),
                    claim.batchVersion(),
                    nowMillis);
            if (batchUpdated != 1) {
                throw JaException.approvalConflict(
                        "Approval claim for batch '" + claim.batchId()
                                + "' changed concurrently");
            }
            return entries.isEmpty()
                    ? current
                    : commitAppendCas(connection, key, current, current.version(), entries);
        });
    }

    /** Cancels a not-yet-executing batch and appends cancellation entries atomically. */
    @Override
    public SessionSnapshot cancelWaitingBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            List<SessionEntry> cancellationEntries,
            Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(cancellationEntries, "cancellationEntries");
        String validBatchId = batchId;
        Instant nowMillis = Objects.requireNonNull(now, "now").truncatedTo(ChronoUnit.MILLIS);
        return JdbcTransactions.execute(dataSource, "cancel approval batch", connection -> {
            SessionSnapshot current = requireSession(connection, key, true);
            BatchRecord unlocked = loadBatchRow(connection, key, validBatchId, false);
            if (unlocked == null) {
                throw JaException.approvalConflict("Approval batch not found: " + validBatchId);
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, validBatchId, true);
            if (batch == null) {
                throw JaException.approvalConflict("Approval batch not found: " + validBatchId);
            }
            if (batch.state() != ApprovalBatchStatus.WAITING
                    && batch.state() != ApprovalBatchStatus.READY) {
                throw JaException.approvalConflict(
                        "Approval batch '" + validBatchId + "' cannot be cancelled in state "
                                + batch.state());
            }
            if (batch.batchVersion() != expectedBatchVersion) {
                throw JaException.approvalConflict(
                        "Approval batch '" + validBatchId + "' version conflict: expected "
                                + expectedBatchVersion + " but actual is " + batch.batchVersion());
            }
            if (current.version() != batch.expectedSessionVersion()
                    || !Objects.equals(current.tipEntryId(), batch.expectedTipEntryId())) {
                throw JaException.approvalConflict(
                        "Session state does not match the frozen approval batch");
            }
            SuspendedToolBatch suspended = readSuspendedBatch(connection, key, batch);
            BatchClosureValidator.validateCancellation(suspended, cancellationEntries);
            List<SessionEntry> entries = validateBatch(
                    connection, key, current, cancellationEntries);
            cancelPendingRequests(
                    connection, key, validBatchId, nowMillis.toEpochMilli());
            if (!entries.isEmpty()) {
                insertEntries(connection, key, entries);
            }
            int updated = cancelBatchRow(
                    connection,
                    key,
                    validBatchId,
                    expectedBatchVersion,
                    nowMillis.toEpochMilli());
            if (updated != 1) {
                throw JaException.approvalConflict(
                        "Approval batch '" + validBatchId + "' changed concurrently");
            }
            updateRunState(
                    connection,
                    key,
                    batch.runId(),
                    RunState.CANCELLED.name(),
                    nowMillis.toEpochMilli(),
                    nowMillis.toEpochMilli());
            return entries.isEmpty()
                    ? current
                    : commitAppendCas(connection, key, current, current.version(), entries);
        });
    }

    /** Marks an executing batch as having an unconfirmed outcome with an idempotent claim check. */
    @Override
    public void markBatchOutcomeUnknown(
            SessionKey key,
            String batchId,
            String claimId,
            Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        String validBatchId = batchId;
        String validClaimId = claimId;
        Instant nowMillis = Objects.requireNonNull(now, "now").truncatedTo(ChronoUnit.MILLIS);
        JdbcTransactions.execute(dataSource, "mark approval outcome unknown", connection -> {
            requireSession(connection, key, true);
            BatchRecord unlocked = loadBatchRow(connection, key, validBatchId, false);
            if (unlocked == null) {
                throw JaException.approvalConflict("Approval batch not found: " + validBatchId);
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, validBatchId, true);
            if (batch == null) {
                throw JaException.approvalConflict("Approval batch not found: " + validBatchId);
            }
            if (batch.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN) {
                if (Objects.equals(batch.claimId(), validClaimId)) {
                    return null;
                }
                throw JaException.approvalConflict(
                        "Approval batch '" + validBatchId
                                + "' has a different outcome-unknown claim");
            }
            if (batch.state() != ApprovalBatchStatus.EXECUTING
                    || !Objects.equals(batch.claimId(), validClaimId)) {
                throw JaException.approvalConflict(
                        "Approval batch '" + validBatchId + "' is not executing with claim "
                                + validClaimId);
            }
            int updated = markOutcomeUnknownRow(
                    connection,
                    key,
                    validBatchId,
                    validClaimId,
                    batch.batchVersion(),
                    nowMillis.toEpochMilli());
            if (updated != 1) {
                throw JaException.approvalConflict(
                        "Approval batch '" + validBatchId + "' changed concurrently");
            }
            return null;
        });
    }

    /**
     * Atomically transitions a still-expired executing batch claim to OUTCOME_UNKNOWN.
     *
     * <p>Inside one JDBC {@code FOR UPDATE} transaction, re-verifies that the claim lease is
     * STILL expired at {@code now}. If a concurrent heartbeat renewed the lease past {@code now},
     * returns {@code false} and leaves the batch EXECUTING. Only when still expired under the lock
     * does the batch transition to OUTCOME_UNKNOWN and return {@code true}.
     */
    @Override
    public boolean markExpiredBatchOutcomeUnknown(
            SessionKey key,
            String batchId,
            String claimId,
            long expectedGeneration,
            Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(now, "now");
        Instant nowMillis = now.truncatedTo(ChronoUnit.MILLIS);
        return JdbcTransactions.execute(dataSource, "mark expired approval outcome unknown", connection -> {
            requireSession(connection, key, true);
            BatchRecord unlocked = loadBatchRow(connection, key, batchId, false);
            if (unlocked == null) {
                return false;
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, batchId, true);
            if (batch == null
                    || batch.state() != ApprovalBatchStatus.EXECUTING
                    || !Objects.equals(batch.claimId(), claimId)) {
                return false;
            }
            if (expectedGeneration > 0L) {
                StoredRun run = findRunRow(connection, key, batch.runId());
                RunOwnership ownership = run == null ? null : run.executionOwnership();
                if (ownership == null || ownership.executionGeneration() != expectedGeneration) {
                    return false;
                }
            }
            Long leaseExpiresAtMs = batch.leaseExpiresAtMs();
            if (leaseExpiresAtMs == null || nowMillis.toEpochMilli() < leaseExpiresAtMs) {
                // Lease was renewed past now (or never set); do NOT mark unknown.
                return false;
            }
            int updated = markOutcomeUnknownRow(
                    connection,
                    key,
                    batchId,
                    claimId,
                    batch.batchVersion(),
                    nowMillis.toEpochMilli());
            return updated == 1;
        });
    }

    /**
     * Discovers every durable tenant/user partition containing a WAITING approval batch.
     *
     * <p>Partition pagination happens in SQL before one representative session header is loaded per
     * partition. This lets the expiry scheduler reach uncached non-default tenants without scanning
     * or materializing every session tree.
     */
    @Override
    public List<SessionSnapshot> listAllSessions(int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        String partitionSql = "SELECT DISTINCT tenant_id, user_id FROM ja_approval_batch "
                + "WHERE batch_state = 'WAITING' ORDER BY tenant_id, user_id LIMIT ? OFFSET ?";
        String sessionSql = "SELECT " + SESSION_COLUMNS + " FROM ja_session "
                + "WHERE tenant_id = ? AND user_id = ? "
                + "ORDER BY updated_at_ms DESC, id ASC LIMIT 1";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement partitions = connection.prepareStatement(partitionSql)) {
            partitions.setInt(1, limit);
            partitions.setInt(2, offset);
            List<SessionSnapshot> snapshots = new ArrayList<>();
            try (ResultSet rows = partitions.executeQuery()) {
                while (rows.next()) {
                    String tenantId = rows.getString("tenant_id");
                    String userId = rows.getString("user_id");
                    try (PreparedStatement session = connection.prepareStatement(sessionSql)) {
                        session.setString(1, tenantId);
                        session.setString(2, userId);
                        try (ResultSet row = session.executeQuery()) {
                            if (row.next()) {
                                snapshots.add(codec.snapshotFrom(row));
                            }
                        }
                    }
                }
            }
            return List.copyOf(snapshots);
        } catch (SQLException error) {
            throw JdbcTransactions.storage("discover approval partitions", error);
        }
    }

    /** Claims durable execution ownership using the store's default lease. */
    @Override
    public boolean claimRunExecutionOwner(SessionKey key, String runId, String ownerId) {
        Instant now = now();
        return claimRunExecutionOwner(
                key, runId, ownerId, now, now.plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Claims the next execution generation inside one session/run row-lock transaction. */
    @Override
    public boolean claimRunExecutionOwner(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt) {
        return claimRecovery(key, runId, ownerId, now, leaseExpiresAt, false);
    }

    /** Claims a committed post-tool checkpoint using the store's default lease. */
    @Override
    public boolean claimPostToolRecovery(
            SessionKey key, String runId, String ownerId, Instant now) {
        return claimPostToolRecovery(
                key, runId, ownerId, now, now.plus(RunOwnership.DEFAULT_LEASE));
    }

    /** Atomically combines post-tool checkpoint validation and execution ownership acquisition. */
    @Override
    public boolean claimPostToolRecovery(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt) {
        return claimRecovery(key, runId, ownerId, now, leaseExpiresAt, true);
    }

    /** Performs the single durable recovery CAS under the session -> run lock order. */
    private boolean claimRecovery(
            SessionKey key,
            String runId,
            String ownerId,
            Instant now,
            Instant leaseExpiresAt,
            boolean postTool) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt");
        return JdbcTransactions.execute(dataSource, "claim run recovery", connection -> {
            requireSession(connection, key, true);
            if (!lockRunRow(connection, key, runId)) {
                return false;
            }
            StoredRun existing = findRunRow(connection, key, runId);
            if (existing == null
                    || existing.state().isTerminal()
                    || (postTool && existing.state() != RunState.RUNNING)
                    || (postTool && hasOpenBatch(connection, key))
                    || (postTool && !hasPostToolCheckpoint(connection, key, runId))) {
                return false;
            }
            RunOwnership current = existing.executionOwnership();
            if (current != null) {
                // P1-04: For post-tool recovery, require the persisted execution lease to have
                // ACTUALLY expired before allowing takeover. A continuously-renewed lease must
                // never be stolen by a second runtime.
                if (postTool) {
                    boolean leaseExpired = current.leaseExpiresAt() != null
                            && !now.isBefore(current.leaseExpiresAt());
                    if (!leaseExpired) {
                        return false;
                    }
                } else if (!current.isExpiredAt(now)) {
                    return false;
                }
            }
            long generation = current == null ? 1L : current.executionGeneration() + 1L;
            StoredRun claimed = existing.withExecutionOwnership(
                    new RunOwnership(ownerId, generation, leaseExpiresAt), now);
            updateRunFull(connection, key, claimed);
            return true;
        });
    }

    /**
     * Renews a non-terminal run's execution lease under the owner-and-generation fence.
     *
     * <p>Accepts both {@code ACCEPTED} and {@code RUNNING} persisted states. When the persisted
     * state is {@code ACCEPTED}, atomically transitions it to {@code RUNNING} under the same
     * owner+generation predicate — closing the gap where a fresh run is persisted as ACCEPTED but
     * the local handle has already transitioned to RUNNING.
     */
    @Override
    public boolean renewRunExecutionLease(
            SessionKey key,
            String runId,
            String ownerId,
            long generation,
            Instant newLeaseExpiresAt) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(ownerId, "ownerId");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt");
        return JdbcTransactions.execute(dataSource, "renew run execution lease", connection -> {
            requireSession(connection, key, true);
            if (!lockRunRow(connection, key, runId)) {
                return false;
            }
            StoredRun existing = findRunRow(connection, key, runId);
            if (existing == null || existing.state().isTerminal()) {
                return false;
            }
            if (existing.state() != RunState.ACCEPTED && existing.state() != RunState.RUNNING) {
                return false;
            }
            RunOwnership current = existing.executionOwnership();
            if (current == null
                    || !current.executionOwner().equals(ownerId)
                    || current.executionGeneration() != generation) {
                return false;
            }
            boolean wasAccepted = existing.state() == RunState.ACCEPTED;
            String sql = wasAccepted
                    ? "UPDATE ja_session_run SET run_state = 'RUNNING', run_version = run_version + 1, "
                            + "execution_lease_expires_at_ms = ?, updated_at_ms = ? "
                            + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                            + "AND execution_owner = ? AND execution_generation = ? "
                            + "AND run_state = 'ACCEPTED'"
                    : "UPDATE ja_session_run SET execution_lease_expires_at_ms = ?, "
                            + "updated_at_ms = ? "
                            + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                            + "AND execution_owner = ? AND execution_generation = ? "
                            + "AND run_state = 'RUNNING'";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setLong(1, newLeaseExpiresAt.toEpochMilli());
                statement.setLong(2, System.currentTimeMillis());
                statement.setString(3, key.tenantId());
                statement.setString(4, key.userId());
                statement.setString(5, key.sessionId());
                statement.setString(6, runId);
                statement.setString(7, ownerId);
                statement.setLong(8, generation);
                return statement.executeUpdate() == 1;
            }
        });
    }

    /** Returns whether the locked session currently owns an open approval batch. */
    private static boolean hasOpenBatch(Connection connection, SessionKey key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_OPEN_BATCH)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    /** Finds the exact durable post-tool marker without materializing attachment bodies. */
    private boolean hasPostToolCheckpoint(Connection connection, SessionKey key, String runId)
            throws SQLException {
        String sql = "SELECT payload_json FROM ja_session_entry "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND entry_type = 'CUSTOM'";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (!(codec.payloadFromJson(rows.getString("payload_json"))
                            instanceof JsonObject object)) {
                        continue;
                    }
                    JsonValue kind = object.get("kind");
                    JsonValue markerRunId = object.get("runId");
                    if (kind instanceof JsonString kindString
                            && PostToolCheckpoint.KIND.equals(kindString.value())
                            && markerRunId instanceof JsonString runIdString
                            && runId.equals(runIdString.value())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** Renews a batch lease and its matching run-generation lease in one transaction. */
    @Override
    public void renewBatchClaimLease(
            SessionKey key, String batchId, String claimId, Instant newLeaseExpiresAt) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt");
        JdbcTransactions.execute(dataSource, "renew approval lease", connection -> {
            requireSession(connection, key, true);
            BatchRecord unlocked = loadBatchRow(connection, key, batchId, false);
            if (unlocked == null) {
                throw JaException.approvalConflict("Approval batch not found: " + batchId);
            }
            lockRunRow(connection, key, unlocked.runId());
            BatchRecord batch = loadBatchRow(connection, key, batchId, true);
            if (batch == null) {
                throw JaException.approvalConflict("Approval batch not found: " + batchId);
            }
            if (batch.state() == ApprovalBatchStatus.COMPLETED
                    && Objects.equals(batch.claimId(), claimId)) {
                return null;
            }
            if (batch.state() != ApprovalBatchStatus.EXECUTING
                    || !Objects.equals(batch.claimId(), claimId)) {
                throw JaException.approvalConflict(
                        "Approval batch '" + batchId + "' is not executing under claim " + claimId);
            }
            String sql = "UPDATE ja_approval_batch SET lease_expires_at_ms = ?, updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                    + "AND batch_state = 'EXECUTING' AND claim_id = ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setLong(1, newLeaseExpiresAt.toEpochMilli());
                statement.setLong(2, System.currentTimeMillis());
                statement.setString(3, key.tenantId());
                statement.setString(4, key.userId());
                statement.setString(5, key.sessionId());
                statement.setString(6, batchId);
                statement.setString(7, claimId);
                if (statement.executeUpdate() != 1) {
                    throw JaException.approvalConflict("Approval lease changed concurrently");
                }
            }
            String owner = claimOwner(claimId);
            StoredRun run = findRunRow(connection, key, batch.runId());
            RunOwnership ownership = run == null ? null : run.executionOwnership();
            if (ownership != null && ownership.executionOwner().equals(owner)) {
                updateRunLease(connection, key, run.runId(), ownership, newLeaseExpiresAt);
            }
            return null;
        });
    }

    /** Updates only the lease field while predicates fence the exact owner and generation. */
    private static void updateRunLease(
            Connection connection,
            SessionKey key,
            String runId,
            RunOwnership ownership,
            Instant leaseExpiresAt) throws SQLException {
        String sql = "UPDATE ja_session_run SET execution_lease_expires_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                + "AND execution_owner = ? AND execution_generation = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, leaseExpiresAt.toEpochMilli());
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            statement.setString(5, runId);
            statement.setString(6, ownership.executionOwner());
            statement.setLong(7, ownership.executionGeneration());
            if (statement.executeUpdate() != 1) {
                throw new SessionConflictException(
                        key.sessionId(), "Run ownership changed during lease renewal");
            }
        }
    }

    /** Returns the durable batch lease deadline rather than an in-memory heartbeat value. */
    @Override
    public Optional<Instant> findBatchClaimLeaseExpiresAt(SessionKey key, String batchId) {
        return findBatch(key, batchId).map(StoredApprovalBatch::leaseExpiresAt);
    }

    /** Returns due pending approvals in deterministic expiry/session/batch/approval order. */
    @Override
    public List<ExpiredApprovalRef> findExpiredApprovals(
            String tenantId,
            String userId,
            Instant now,
            int limit) {
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        Objects.requireNonNull(now, "now");
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        long nowMillis = now.truncatedTo(ChronoUnit.MILLIS).toEpochMilli();
        String sql = "SELECT r.session_id, r.batch_id, r.approval_id "
                + "FROM ja_approval_request r "
                + "JOIN ja_approval_batch b ON b.tenant_id = r.tenant_id "
                + "AND b.user_id = r.user_id AND b.session_id = r.session_id "
                + "AND b.batch_id = r.batch_id "
                + "WHERE r.tenant_id = ? AND r.user_id = ? "
                + "AND r.approval_status = 'PENDING' AND r.expires_at_ms <= ? "
                + "AND b.batch_state = 'WAITING' "
                + "ORDER BY r.expires_at_ms ASC, r.session_id ASC, r.batch_id ASC, "
                + "r.approval_id ASC LIMIT ?";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, normalizedTenant);
            statement.setString(2, normalizedUser);
            statement.setLong(3, nowMillis);
            statement.setInt(4, limit);
            try (ResultSet rows = statement.executeQuery()) {
                List<ExpiredApprovalRef> refs = new ArrayList<>();
                while (rows.next()) {
                    refs.add(new ExpiredApprovalRef(
                            new SessionKey(
                                    normalizedTenant,
                                    normalizedUser,
                                    rows.getString("session_id")),
                            rows.getString("batch_id"),
                            rows.getString("approval_id")));
                }
                return List.copyOf(refs);
            }
        } catch (SQLException error) {
            throw JdbcTransactions.storage("find expired approvals", error);
        }
    }

    /** Validates a complete batch chain against the locked session snapshot before any write. */
    private List<SessionEntry> validateBatch(
            Connection connection,
            SessionKey key,
            SessionSnapshot current,
            List<SessionEntry> entries) throws SQLException {
        List<SessionEntry> batch = new ArrayList<>(entries);
        Set<String> entryIds = loadEntryIds(connection, key);
        String expectedParentId = current.tipEntryId();
        long expectedRevision = current.version();
        for (SessionEntry entry : batch) {
            expectedRevision++;
            validateEntry(entry, key.sessionId(), expectedParentId, expectedRevision, entryIds);
            expectedParentId = entry.id();
        }
        return batch;
    }

    /** Validates an entry batch and rejects attachments when no entry exists to own them. */
    private List<SessionEntry> prepareBatchEntries(
            Connection connection,
            SessionKey key,
            SessionSnapshot current,
            EntryBatch batch) throws SQLException {
        if (batch.entries().isEmpty()) {
            if (!batch.attachments().isEmpty()) {
                throw JaException.invalidArgument(
                        "Attachment payloads require at least one session entry");
            }
            return List.of();
        }
        return validateBatch(connection, key, current, batch.entries());
    }

    /** Performs the single header CAS matching the exact validated batch size and new tip. */
    private SessionSnapshot commitAppendCas(
            Connection connection,
            SessionKey key,
            SessionSnapshot current,
            long expectedVersion,
            List<SessionEntry> batch) throws SQLException {
        long updatedAt = System.currentTimeMillis();
        String newTip = batch.getLast().id();
        try (PreparedStatement statement = connection.prepareStatement(CAS_APPEND)) {
            statement.setLong(1, batch.size());
            statement.setString(2, newTip);
            statement.setLong(3, updatedAt);
            statement.setString(4, key.tenantId());
            statement.setString(5, key.userId());
            statement.setString(6, key.sessionId());
            statement.setLong(7, expectedVersion);
            if (statement.executeUpdate() != 1) {
                throw casConflict(connection, key, expectedVersion, current.version());
            }
        }
        return new SessionSnapshot(
                current.key(),
                current.version() + batch.size(),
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

    /**
     * Derives authoritative effective resolutions from locked durable approval rows.
     *
     * <p>Callers never supply authoritative decisions: the durable request status and resolution
     * are the only source of truth. An approval that was human-approved but already expired at the
     * recorded claim instant remains audited as APPROVED in its row while execution derives the
     * safe EXPIRED disposition, exactly matching the single-winner claim result.
     */
    private static List<ApprovalResolution> authoritativeResolutions(
            List<RequestRecord> requests, Instant evaluatedAt) {
        List<ApprovalResolution> resolutions = new ArrayList<>(requests.size());
        for (RequestRecord record : requests) {
            ApprovalResolution stored = record.resolution();
            if (stored == null) {
                throw new SessionStorageException(
                        "Approval request is missing a terminal resolution: "
                                + record.request().approvalId(),
                        null);
            }
            if (record.status() == ApprovalStatus.APPROVED
                    && evaluatedAt != null
                    && !evaluatedAt.isBefore(record.request().expiresAt())) {
                resolutions.add(new ApprovalResolution(
                        stored.approvalId(),
                        ApprovalDecision.EXPIRED,
                        "system:expiry",
                        "Approval expired before execution",
                        evaluatedAt));
            } else {
                resolutions.add(stored);
            }
        }
        return List.copyOf(resolutions);
    }

    /** Converts a stored nullable claim timestamp into the evaluation instant for resolutions. */
    private static Instant claimedAt(BatchRecord batch) {
        return batch.claimedAtMs() == null
                ? null
                : Instant.ofEpochMilli(batch.claimedAtMs());
    }

    /** Reads a frozen batch and resolves any externalized pending queue attachment references. */
    private SuspendedToolBatch readSuspendedBatch(
            Connection connection, SessionKey key, BatchRecord batch) {
        return approvalCodec.readSuspendedBatch(
                batch.frozenBatchJson(), attachmentResolver(connection, key));
    }

    /** Builds a session-scoped resolver which verifies metadata and digest before materialization. */
    private AttachmentResolver attachmentResolver(Connection connection, SessionKey key) {
        return reference -> {
            try {
                StoredAttachment stored = findAttachment(
                                connection, key, reference.attachmentId())
                        .orElseThrow(() -> JaException.invalidAttachment(
                                "Attachment not found for session: "
                                        + reference.attachmentId()));
                if (!stored.reference().equals(reference)) {
                    throw new SessionStorageException(
                            "Attachment metadata mismatch for attachment: "
                                    + reference.attachmentId(),
                            null);
                }
                String base64 = Base64.getEncoder().encodeToString(stored.content());
                if (reference.modality() == MediaModality.IMAGE) {
                    return new ImageContent(base64, reference.mimeType());
                }
                String fileName = reference.fileName() == null
                                || reference.fileName().isBlank()
                        ? "attachment"
                        : reference.fileName();
                return new DocumentContent(base64, reference.mimeType(), fileName);
            } catch (SQLException error) {
                throw JdbcTransactions.storage("resolve attachment", error);
            }
        };
    }

    /** Inserts all entry rows with one reusable parameterized statement scoped to the tenant session. */
    private void insertEntries(Connection connection, SessionKey key, List<SessionEntry> entries)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ENTRY)) {
            for (SessionEntry entry : entries) {
                statement.setString(1, key.tenantId());
                statement.setString(2, key.userId());
                statement.setString(3, entry.id());
                statement.setString(4, entry.sessionId());
                statement.setString(5, entry.parentId());
                statement.setLong(6, entry.revision());
                statement.setString(7, entry.type().name());
                statement.setString(8, codec.payloadToJson(entry.payload()));
                statement.setLong(9, entry.createdAt().toEpochMilli());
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

    /** Inserts attachment metadata and binary bodies, deriving entry/block ownership when referenced. */
    private void insertAttachments(
            Connection connection,
            SessionKey key,
            List<SessionEntry> entries,
            List<StoredAttachment> attachments) throws SQLException {
        if (attachments.isEmpty()) {
            return;
        }
        if (entries.isEmpty()) {
            throw JaException.invalidArgument(
                    "Attachment payloads require at least one session entry");
        }
        Map<String, AttachmentRef> incoming = new LinkedHashMap<>();
        Map<String, StoredAttachment> toInsert = new LinkedHashMap<>();
        for (StoredAttachment attachment : attachments) {
            Objects.requireNonNull(attachment, "attachment");
            AttachmentRef reference = attachment.reference();
            AttachmentRef prior = incoming.putIfAbsent(reference.attachmentId(), reference);
            if (prior != null && !prior.equals(reference)) {
                throw JaException.invalidArgument(
                        "Attachment '" + reference.attachmentId()
                                + "' appears with conflicting metadata in one batch");
            }
            AttachmentRef existing =
                    findExistingAttachmentRef(connection, key, reference.attachmentId());
            if (existing != null) {
                if (!existing.equals(reference)) {
                    throw JaException.invalidArgument(
                            "Attachment '" + reference.attachmentId()
                                    + "' already exists with different metadata");
                }
                continue;
            }
            toInsert.putIfAbsent(reference.attachmentId(), attachment);
        }
        if (toInsert.isEmpty()) {
            return;
        }
        Map<String, AttachmentLocation> referenced = new HashMap<>();
        Map<String, Integer> nextBlock = new HashMap<>();
        Set<String> batchAttachmentIds = new HashSet<>(toInsert.keySet());
        for (SessionEntry entry : entries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            if (!(entry.payload() instanceof JsonObject message)
                    || !(message.get("content") instanceof JsonArray content)) {
                continue;
            }
            for (int blockIndex = 0; blockIndex < content.size(); blockIndex++) {
                if (!(content.get(blockIndex) instanceof JsonObject block)) {
                    continue;
                }
                if (!(block.get("type") instanceof JsonString type)
                        || !"attachment".equals(type.value())) {
                    continue;
                }
                if (!(block.get("attachmentId") instanceof JsonString attachmentId)) {
                    continue;
                }
                if (batchAttachmentIds.contains(attachmentId.value())
                        && !referenced.containsKey(attachmentId.value())) {
                    referenced.put(
                            attachmentId.value(),
                            new AttachmentLocation(entry.id(), blockIndex));
                }
            }
            if (content.size() > 0) {
                nextBlock.merge(entry.id(), content.size(), Math::max);
            }
        }
        String fallbackEntryId = entries.getLast().id();
        long createdAt = System.currentTimeMillis();
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ATTACHMENT)) {
            for (StoredAttachment attachment : toInsert.values()) {
                AttachmentRef ref = attachment.reference();
                AttachmentLocation location = referenced.get(ref.attachmentId());
                if (location == null) {
                    int block = nextBlock.getOrDefault(fallbackEntryId, 0);
                    nextBlock.put(fallbackEntryId, block + 1);
                    location = new AttachmentLocation(fallbackEntryId, block);
                }
                statement.setString(1, key.tenantId());
                statement.setString(2, key.userId());
                statement.setString(3, key.sessionId());
                statement.setString(4, ref.attachmentId());
                statement.setString(5, location.entryId());
                statement.setInt(6, location.blockIndex());
                statement.setString(7, ref.modality().name());
                statement.setString(8, ref.mimeType());
                statement.setString(9, ref.fileName());
                statement.setLong(10, ref.sizeBytes());
                statement.setString(11, ref.sha256());
                statement.setBytes(12, attachment.content());
                statement.setLong(13, createdAt);
                statement.addBatch();
            }
            int[] counts = statement.executeBatch();
            for (int count : counts) {
                if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                    throw new SQLException(
                            "Attachment batch insert did not affect exactly one row");
                }
            }
        }
    }

    /**
     * Matches one seeded message attachment to an unused supplied payload or derives a child-scoped
     * stored attachment when the seed references content not present in the explicit copy list.
     */
    private static StoredAttachment matchSeedAttachment(
            AttachmentContent content,
            List<StoredAttachment> supplied,
            Set<String> consumedAttachmentIds,
            List<StoredAttachment> effectiveAttachments) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(content.base64Data());
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment(
                    "Cannot encode seeded attachment with invalid base64 payload", error);
        }
        String digest = sha256Hex(bytes);
        String fileName = content instanceof DocumentContent document
                ? document.fileName()
                : null;
        for (StoredAttachment candidate : supplied) {
            AttachmentRef reference = candidate.reference();
            boolean sameFile = !(content instanceof DocumentContent document)
                    || Objects.equals(reference.fileName(), document.fileName());
            if (consumedAttachmentIds.contains(reference.attachmentId())
                    || reference.modality() != content.modality()
                    || !reference.mimeType().equals(content.mimeType())
                    || !sameFile
                    || reference.sizeBytes() != bytes.length
                    || !reference.sha256().equalsIgnoreCase(digest)
                    || !Arrays.equals(candidate.content(), bytes)) {
                continue;
            }
            return candidate;
        }
        AttachmentRef reference = new AttachmentRef(
                "att-" + UUID.randomUUID(),
                content.modality(),
                content.mimeType(),
                fileName,
                bytes.length,
                digest);
        StoredAttachment derived = new StoredAttachment(reference, bytes);
        effectiveAttachments.add(derived);
        return derived;
    }

    /** Records exact entry/block ownership for every attachment reference encoded into an entry. */
    private static void recordAttachmentLocations(
            String entryId,
            JsonObject payload,
            Map<String, AttachmentLocation> locations) {
        if (!(payload.get("content") instanceof JsonArray content)) {
            return;
        }
        for (int blockIndex = 0; blockIndex < content.size(); blockIndex++) {
            if (!(content.get(blockIndex) instanceof JsonObject block)
                    || !(block.get("type") instanceof JsonString type)
                    || !"attachment".equals(type.value())
                    || !(block.get("attachmentId") instanceof JsonString attachmentId)) {
                continue;
            }
            locations.putIfAbsent(
                    attachmentId.value(), new AttachmentLocation(entryId, blockIndex));
        }
    }

    /** Inserts seeded attachments using only exact encoded entry/block ownership, never a fallback. */
    private void insertSeededAttachments(
            Connection connection,
            SessionKey key,
            List<StoredAttachment> attachments,
            Map<String, AttachmentLocation> locations) throws SQLException {
        if (attachments.isEmpty()) {
            return;
        }
        Map<String, StoredAttachment> toInsert = new LinkedHashMap<>();
        for (StoredAttachment attachment : attachments) {
            Objects.requireNonNull(attachment, "attachment");
            AttachmentRef reference = attachment.reference();
            StoredAttachment prior = toInsert.putIfAbsent(reference.attachmentId(), attachment);
            if (prior != null) {
                if (!prior.reference().equals(reference)) {
                    throw JaException.invalidArgument(
                            "Attachment '" + reference.attachmentId()
                                    + "' appears with conflicting metadata in seeded session");
                }
                continue;
            }
            if (!locations.containsKey(reference.attachmentId())) {
                throw JaException.invalidAttachment(
                        "Passed attachment is not referenced by seeded entries: "
                                + reference.attachmentId());
            }
        }
        long createdAt = System.currentTimeMillis();
        try (PreparedStatement statement = connection.prepareStatement(INSERT_ATTACHMENT)) {
            for (StoredAttachment attachment : toInsert.values()) {
                AttachmentRef ref = attachment.reference();
                AttachmentLocation location = locations.get(ref.attachmentId());
                if (location == null) {
                    throw JaException.invalidAttachment(
                            "Passed attachment is not referenced by seeded entries: "
                                    + ref.attachmentId());
                }
                statement.setString(1, key.tenantId());
                statement.setString(2, key.userId());
                statement.setString(3, key.sessionId());
                statement.setString(4, ref.attachmentId());
                statement.setString(5, location.entryId());
                statement.setInt(6, location.blockIndex());
                statement.setString(7, ref.modality().name());
                statement.setString(8, ref.mimeType());
                statement.setString(9, ref.fileName());
                statement.setLong(10, ref.sizeBytes());
                statement.setString(11, ref.sha256());
                statement.setBytes(12, attachment.content());
                statement.setLong(13, createdAt);
                statement.addBatch();
            }
            int[] counts = statement.executeBatch();
            for (int count : counts) {
                if (count != 1 && count != Statement.SUCCESS_NO_INFO) {
                    throw new SQLException(
                            "Seeded attachment batch insert did not affect exactly one row");
                }
            }
        }
    }

    /** Computes the lowercase SHA-256 hex digest used for attachment integrity checks. */
    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new SessionStorageException("SHA-256 is unavailable", error);
        }
    }

    /** Inserts one operation-to-run binding scoped to the tenant session. */
    private static void insertOperation(
            Connection connection, SessionKey key, String operationKey, String runId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_OPERATION)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, operationKey);
            statement.setString(5, runId);
            statement.setLong(6, System.currentTimeMillis());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Operation insert did not affect exactly one row");
            }
        }
    }

    /** Inserts or verifies an operation-to-run binding, rejecting conflicting rebinding. */
    private static void recordOperationBinding(
            Connection connection, SessionKey key, String operationKey, String runId)
            throws SQLException {
        Optional<String> existing = findRunId(connection, key, operationKey);
        if (existing.isPresent()) {
            if (!existing.get().equals(runId)) {
                throw operationConflict(key.sessionId(), operationKey, existing.get());
            }
            return;
        }
        insertOperation(connection, key, operationKey, runId);
    }

    /** Inserts one session header using the canonical snapshot fields. */
    private void insertSessionHeader(Connection connection, SessionSnapshot snapshot)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_SESSION)) {
            statement.setString(1, snapshot.sessionId());
            statement.setString(2, snapshot.key().tenantId());
            statement.setString(3, snapshot.key().userId());
            statement.setLong(4, snapshot.version());
            statement.setString(5, snapshot.tipEntryId());
            statement.setString(6, snapshot.title());
            statement.setString(7, codec.metadataToJson(snapshot.metadata()));
            statement.setLong(8, snapshot.createdAt().toEpochMilli());
            statement.setLong(9, snapshot.updatedAt().toEpochMilli());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Session header insert did not affect exactly one row");
            }
        }
    }

    /** Inserts one durable run record with all explicit schema columns. */
    private void insertRun(Connection connection, SessionKey key, StoredRun run)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_RUN)) {
            bindRunInsert(statement, key, run);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Run insert did not affect exactly one row");
            }
        }
    }

    /** Binds parameters for one run insert without hiding nullable columns. */
    private void bindRunInsert(PreparedStatement statement, SessionKey key, StoredRun run)
            throws SQLException {
        statement.setString(1, key.tenantId());
        statement.setString(2, key.userId());
        statement.setString(3, key.sessionId());
        statement.setString(4, run.runId());
        statement.setString(5, run.state().name());
        statement.setLong(6, run.version());
        statement.setString(7, run.firstEntryId());
        statement.setString(8, run.finalEntryId());
        statement.setInt(9, run.turns());
        statement.setString(10, approvalCodec.writeUsage(run.totalUsage()));
        statement.setLong(11, run.activeDuration().toMillis());
        statement.setString(12, run.outputContractId());
        statement.setString(13, run.outputContractFingerprint());
        statement.setString(14, run.parentSessionId());
        statement.setString(15, run.parentRunId());
        statement.setInt(16, run.depth());
        statement.setString(17, run.errorCode());
        statement.setString(18, run.errorMessage());
        statement.setLong(19, run.createdAt().toEpochMilli());
        statement.setLong(20, run.updatedAt().toEpochMilli());
        if (run.completedAt() == null) {
            statement.setNull(21, Types.BIGINT);
        } else {
            statement.setLong(21, run.completedAt().toEpochMilli());
        }
        statement.setString(22, run.executionOwner());
        statement.setLong(23, run.executionGeneration());
        if (run.executionLeaseExpiresAt() == null) {
            statement.setNull(24, Types.BIGINT);
        } else {
            statement.setLong(24, run.executionLeaseExpiresAt().toEpochMilli());
        }
    }

    /** Updates every persisted field of one run row to the supplied terminal representation. */
    private void updateRunFull(Connection connection, SessionKey key, StoredRun run)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_RUN_FULL)) {
            statement.setString(1, run.state().name());
            statement.setLong(2, run.version());
            statement.setString(3, run.firstEntryId());
            statement.setString(4, run.finalEntryId());
            statement.setInt(5, run.turns());
            statement.setString(6, approvalCodec.writeUsage(run.totalUsage()));
            statement.setLong(7, run.activeDuration().toMillis());
            statement.setString(8, run.outputContractId());
            statement.setString(9, run.outputContractFingerprint());
            statement.setString(10, run.parentSessionId());
            statement.setString(11, run.parentRunId());
            statement.setInt(12, run.depth());
            statement.setString(13, run.errorCode());
            statement.setString(14, run.errorMessage());
            statement.setLong(15, run.createdAt().toEpochMilli());
            statement.setLong(16, run.updatedAt().toEpochMilli());
            if (run.completedAt() == null) {
                statement.setNull(17, Types.BIGINT);
            } else {
                statement.setLong(17, run.completedAt().toEpochMilli());
            }
            statement.setString(18, run.executionOwner());
            statement.setLong(19, run.executionGeneration());
            if (run.executionLeaseExpiresAt() == null) {
                statement.setNull(20, Types.BIGINT);
            } else {
                statement.setLong(20, run.executionLeaseExpiresAt().toEpochMilli());
            }
            statement.setString(21, key.tenantId());
            statement.setString(22, key.userId());
            statement.setString(23, key.sessionId());
            statement.setString(24, run.runId());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Run update did not affect exactly one row");
            }
        }
    }

    /** Returns one run row or null using the explicit column projection. */
    private StoredRun findRunRow(Connection connection, SessionKey key, String runId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_RUN)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, runId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? runFrom(row) : null;
            }
        }
    }

    /** Locks one existing run row in the required session -> run -> batch lock order. */
    private static boolean lockRunRow(Connection connection, SessionKey key, String runId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT run_id FROM ja_session_run "
                        + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                        + "FOR UPDATE")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, runId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    /** Locks the run named by an owned mutation or fails with a domain conflict. */
    private static void lockOwnedRun(Connection connection, SessionKey key, String runId)
            throws SQLException {
        if (runId == null || !lockRunRow(connection, key, runId)) {
            throw new SessionConflictException(
                    key.sessionId(), "Run id '" + runId + "' does not exist for this session");
        }
    }

    /** Ensures the suspended run row exists and transitions an existing row to WAITING_APPROVAL. */
    private void ensureRunForSuspend(
            Connection connection,
            SessionKey key,
            SuspendedToolBatch batch,
            SessionEntry assistantEntry,
            long nowMillis) throws SQLException {
        RunContinuation continuation = batch.continuation();
        String runId = continuation.runId();
        if (lockRunRow(connection, key, runId)) {
            updateRunState(
                    connection,
                    key,
                    runId,
                    RunState.WAITING_APPROVAL.name(),
                    nowMillis,
                    null);
            return;
        }
        String firstEntryId = continuation.firstEntryId() == null
                ? assistantEntry.id()
                : continuation.firstEntryId();
        Instant now = Instant.ofEpochMilli(nowMillis);
        StoredRun run = new StoredRun(
                key,
                runId,
                RunState.WAITING_APPROVAL,
                0L,
                firstEntryId,
                null,
                continuation.turnIndex(),
                continuation.totalUsage(),
                continuation.activeDuration(),
                continuation.outputContractId(),
                continuation.outputContractFingerprint(),
                null,
                null,
                continuation.subRunDepth(),
                null,
                null,
                now,
                now,
                null);
        insertRun(connection, key, run);
    }

    /** Updates a run's state, increments its version, and optionally records terminal completion time. */
    private static void updateRunState(
            Connection connection,
            SessionKey key,
            String runId,
            String state,
            long updatedAtMs,
            Long completedAtMs) throws SQLException {
        String sql = completedAtMs == null
                ? "UPDATE ja_session_run SET run_state = ?, run_version = run_version + 1, "
                        + "updated_at_ms = ? WHERE tenant_id = ? AND user_id = ? "
                        + "AND session_id = ? AND run_id = ?"
                : "UPDATE ja_session_run SET run_state = ?, run_version = run_version + 1, "
                        + "updated_at_ms = ?, completed_at_ms = ? WHERE tenant_id = ? "
                        + "AND user_id = ? AND session_id = ? AND run_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            statement.setString(index++, state);
            statement.setLong(index++, updatedAtMs);
            if (completedAtMs != null) {
                statement.setLong(index++, completedAtMs);
            }
            statement.setString(index++, key.tenantId());
            statement.setString(index++, key.userId());
            statement.setString(index++, key.sessionId());
            statement.setString(index, runId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Run state update did not affect exactly one row");
            }
        }
    }

    /** Reads a run row into the immutable domain record. */
    private StoredRun runFrom(ResultSet row) throws SQLException {
        try {
            Long completedAt = nullableLong(row, "completed_at_ms");
            return new StoredRun(
                    new SessionKey(
                            row.getString("tenant_id"),
                            row.getString("user_id"),
                            row.getString("session_id")),
                    row.getString("run_id"),
                    RunState.valueOf(row.getString("run_state")),
                    row.getLong("run_version"),
                    row.getString("first_entry_id"),
                    row.getString("final_entry_id"),
                    row.getInt("turn_count"),
                    approvalCodec.readUsage(row.getString("usage_json")),
                    Duration.ofMillis(row.getLong("active_duration_ms")),
                    row.getString("output_contract_id"),
                    row.getString("output_contract_fingerprint"),
                    row.getString("parent_session_id"),
                    row.getString("parent_run_id"),
                    row.getInt("subrun_depth"),
                    row.getString("error_code"),
                    row.getString("error_message"),
                    Instant.ofEpochMilli(row.getLong("created_at_ms")),
                    Instant.ofEpochMilli(row.getLong("updated_at_ms")),
                    completedAt == null ? null : Instant.ofEpochMilli(completedAt),
                    row.getString("execution_owner"),
                    row.getLong("execution_generation"),
                    nullableInstant(row, "execution_lease_expires_at_ms"));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot map run row", error);
        }
    }

    /** Inserts one approval batch row in WAITING state with pre-encoded JSON payloads. */
    private void insertApprovalBatch(
            Connection connection,
            SessionKey key,
            SuspendedToolBatch batch,
            String frozenBatchJson,
            String continuationJson)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_BATCH)) {
            int turnIndex = batch.approvals().isEmpty()
                    ? batch.continuation().turnIndex()
                    : batch.approvals().getFirst().turnIndex();
            long createdAt = batch.createdAt().toEpochMilli();
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, batch.batchId());
            statement.setString(5, batch.continuation().runId());
            statement.setInt(6, turnIndex);
            statement.setString(7, batch.assistantEntryId());
            statement.setLong(8, batch.expectedSessionVersion());
            statement.setString(9, batch.expectedTipEntryId());
            statement.setString(10, ApprovalBatchStatus.WAITING.name());
            statement.setLong(11, 0L);
            statement.setString(12, batch.policyRevision());
            statement.setString(13, frozenBatchJson);
            statement.setString(14, continuationJson);
            statement.setNull(15, Types.VARCHAR);
            statement.setNull(16, Types.BIGINT);
            statement.setLong(17, createdAt);
            statement.setLong(18, createdAt);
            statement.setNull(19, Types.BIGINT);
            statement.setNull(20, Types.BIGINT);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Approval batch insert did not affect exactly one row");
            }
        }
    }

    /** Inserts all pending approval request rows derived from the frozen batch approvals in order. */
    private void insertApprovalRequests(
            Connection connection, SessionKey key, SuspendedToolBatch batch)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INSERT_REQUEST)) {
            for (ApprovalRequest request : batch.approvals()) {
                long createdAt = request.createdAt().toEpochMilli();
                statement.setString(1, key.tenantId());
                statement.setString(2, key.userId());
                statement.setString(3, key.sessionId());
                statement.setString(4, request.approvalId());
                statement.setString(5, batch.batchId());
                statement.setInt(6, request.callIndex());
                statement.setString(7, request.toolCallId());
                statement.setString(8, request.toolName());
                statement.setLong(9, request.expectedSessionVersion());
                statement.setString(10, approvalCodec.writeArgumentSummary(request.argumentSummary()));
                statement.setString(11, request.reason());
                statement.setString(12, ApprovalStatus.PENDING.name());
                statement.setNull(13, Types.VARCHAR);
                statement.setNull(14, Types.VARCHAR);
                statement.setNull(15, Types.VARCHAR);
                statement.setLong(16, createdAt);
                statement.setLong(17, request.expiresAt().toEpochMilli());
                statement.setNull(18, Types.BIGINT);
                statement.setLong(19, createdAt);
                if (statement.executeUpdate() != 1) {
                    throw new SQLException(
                            "Approval request insert did not affect exactly one row");
                }
            }
        }
    }

    /** Reads one batch row from the explicit column projection and verifies exact session identity. */
    private static BatchRecord batchRecordFrom(ResultSet row, SessionKey expectedKey)
            throws SQLException {
        try {
            if (!expectedKey.tenantId().equals(row.getString("tenant_id"))
                    || !expectedKey.userId().equals(row.getString("user_id"))
                    || !expectedKey.sessionId().equals(row.getString("session_id"))) {
                throw new SessionStorageException(
                        "Database identity mismatch while loading approval batch", null);
            }
            return new BatchRecord(
                    row.getString("batch_id"),
                    row.getString("run_id"),
                    row.getInt("turn_index"),
                    row.getString("assistant_entry_id"),
                    row.getLong("expected_session_version"),
                    row.getString("expected_tip_entry_id"),
                    ApprovalBatchStatus.valueOf(row.getString("batch_state")),
                    row.getLong("batch_version"),
                    row.getString("policy_revision"),
                    row.getString("frozen_batch_json"),
                    row.getString("continuation_json"),
                    row.getString("claim_id"),
                    nullableLong(row, "claimed_at_ms"),
                    row.getLong("created_at_ms"),
                    row.getLong("updated_at_ms"),
                    nullableLong(row, "completed_at_ms"),
                    nullableLong(row, "lease_expires_at_ms"));
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot map approval batch row", error);
        }
    }

    /** Loads one tenant-scoped batch row with an optional FOR UPDATE row lock. */
    private static BatchRecord loadBatchRow(
            Connection connection, SessionKey key, String batchId, boolean forUpdate)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                forUpdate ? SELECT_BATCH_FOR_UPDATE : SELECT_BATCH)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, batchId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? batchRecordFrom(row, key) : null;
            }
        }
    }

    /** Builds the complete stored batch with frozen plan and approval views. */
    private StoredApprovalBatch storedBatchFrom(
            Connection connection, SessionKey key, BatchRecord batch) throws SQLException {
        SuspendedToolBatch suspended = readSuspendedBatch(connection, key, batch);
        List<ApprovalView> views = loadRequestRecords(connection, key, batch, false).stream()
                .map(RequestRecord::view)
                .toList();
        Instant leaseExpiresAt = batch.leaseExpiresAtMs() == null
                ? null
                : Instant.ofEpochMilli(batch.leaseExpiresAtMs());
        return new StoredApprovalBatch(
                suspended,
                batch.state(),
                batch.batchVersion(),
                views,
                batch.claimId(),
                leaseExpiresAt);
    }

    /** Loads approval request rows ordered by call_index, optionally locking them in that order. */
    private List<RequestRecord> loadRequestRecords(
            Connection connection, SessionKey key, BatchRecord batch, boolean forUpdate)
            throws SQLException {
        String sql = "SELECT " + REQUEST_COLUMNS + " FROM ja_approval_request "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "ORDER BY call_index ASC" + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, batch.batchId());
            try (ResultSet rows = statement.executeQuery()) {
                List<RequestRecord> records = new ArrayList<>();
                while (rows.next()) {
                    records.add(requestRecordFrom(rows, batch, key));
                }
                return List.copyOf(records);
            }
        }
    }

    /** Maps one approval request row together with its status and optional resolution. */
    private RequestRecord requestRecordFrom(
            ResultSet row, BatchRecord batch, SessionKey expectedKey) {
        try {
            if (!expectedKey.tenantId().equals(row.getString("tenant_id"))
                    || !expectedKey.userId().equals(row.getString("user_id"))
                    || !expectedKey.sessionId().equals(row.getString("session_id"))) {
                throw new SessionStorageException(
                        "Database identity mismatch while loading approval request", null);
            }
            String approvalId = row.getString("approval_id");
            String batchId = row.getString("batch_id");
            ApprovalRequest request = new ApprovalRequest(
                    approvalId,
                    batchId,
                    new SessionKey(
                            row.getString("tenant_id"),
                            row.getString("user_id"),
                            row.getString("session_id")),
                    batch.runId(),
                    batch.turnIndex(),
                    row.getInt("call_index"),
                    row.getString("tool_call_id"),
                    row.getString("tool_name"),
                    approvalCodec.readArgumentSummary(row.getString("argument_summary_json")),
                    row.getString("request_reason"),
                    row.getLong("expected_session_version"),
                    batch.expectedTipEntryId(),
                    Instant.ofEpochMilli(row.getLong("created_at_ms")),
                    Instant.ofEpochMilli(row.getLong("expires_at_ms")));
            ApprovalStatus status = ApprovalStatus.valueOf(row.getString("approval_status"));
            ApprovalResolution resolution = null;
            if (status != ApprovalStatus.PENDING && status != ApprovalStatus.CANCELLED) {
                String decision = row.getString("decision");
                Long decidedAt = nullableLong(row, "decided_at_ms");
                if (decision == null || decidedAt == null) {
                    throw new SessionStorageException(
                            "Decision approval row is missing resolution fields: " + approvalId,
                            null);
                }
                resolution = new ApprovalResolution(
                        approvalId,
                        ApprovalDecision.valueOf(decision),
                        row.getString("decided_by"),
                        row.getString("decision_reason"),
                        Instant.ofEpochMilli(decidedAt));
            }
            return new RequestRecord(request, new ApprovalView(request, status, resolution));
        } catch (SessionStorageException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SessionStorageException("Cannot map approval request row", error);
        } catch (SQLException error) {
            throw new SessionStorageException("Cannot read approval request row", error);
        }
    }

    /** Builds one approval batch view from current batch metadata and ordered request records. */
    private static ApprovalBatchView batchView(
            BatchRecord batch,
            List<RequestRecord> requests,
            long batchVersion,
            Instant serverTime) {
        List<ApprovalView> views = requests.stream().map(RequestRecord::view).toList();
        return new ApprovalBatchView(
                batch.batchId(),
                batch.runId(),
                batchVersion,
                batch.expectedSessionVersion(),
                views,
                serverTime);
    }

    /** Finds the owning batch id for an approval scoped by the full session identity. */
    private static String findBatchIdForApproval(
            Connection connection, SessionKey key, String approvalId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT batch_id FROM ja_approval_request "
                        + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                        + "AND approval_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, approvalId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? row.getString("batch_id") : null;
            }
        }
    }

    /** Executes the pending-status compare-and-set update for one approval request. */
    private static int updateRequestDecision(
            Connection connection,
            SessionKey key,
            String batchId,
            String approvalId,
            String status,
            String decision,
            String decisionReason,
            String decidedBy,
            long nowMillis) throws SQLException {
        String sql = "UPDATE ja_approval_request SET approval_status = ?, decision = ?, "
                + "decision_reason = ?, decided_by = ?, decided_at_ms = ?, updated_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND approval_id = ? "
                + "AND batch_id = ? AND approval_status = 'PENDING'";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, status);
            statement.setString(2, decision);
            statement.setString(3, decisionReason);
            statement.setString(4, decidedBy);
            statement.setLong(5, nowMillis);
            statement.setLong(6, nowMillis);
            statement.setString(7, key.tenantId());
            statement.setString(8, key.userId());
            statement.setString(9, key.sessionId());
            statement.setString(10, approvalId);
            statement.setString(11, batchId);
            return statement.executeUpdate();
        }
    }

    /** Advances one batch version with an optimistic predicate and checks affected rows. */
    private static int updateBatchVersion(
            Connection connection,
            SessionKey key,
            String batchId,
            long expectedVersion,
            long newVersion,
            long nowMillis) throws SQLException {
        String sql = "UPDATE ja_approval_batch SET batch_version = ?, updated_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND batch_version = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, newVersion);
            statement.setLong(2, nowMillis);
            statement.setString(3, key.tenantId());
            statement.setString(4, key.userId());
            statement.setString(5, key.sessionId());
            statement.setString(6, batchId);
            statement.setLong(7, expectedVersion);
            return statement.executeUpdate();
        }
    }

    /** Transitions a WAITING batch to READY once no pending approvals remain. */
    private static int markBatchReady(
            Connection connection,
            SessionKey key,
            String batchId,
            long batchVersion,
            long nowMillis) throws SQLException {
        String sql = "UPDATE ja_approval_batch SET batch_state = 'READY', updated_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND batch_state = 'WAITING' AND batch_version = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            statement.setString(5, batchId);
            statement.setLong(6, batchVersion);
            return statement.executeUpdate();
        }
    }

    /** Counts remaining pending approvals for one tenant-scoped batch. */
    private static int countPendingRequests(
            Connection connection, SessionKey key, String batchId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM ja_approval_request "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND approval_status = 'PENDING'";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, batchId);
            try (ResultSet row = statement.executeQuery()) {
                row.next();
                return row.getInt(1);
            }
        }
    }

    /** Executes the single-winner READY -> EXECUTING batch CAS from the blueprint. */
    private static int casClaimBatch(
            Connection connection,
            SessionKey key,
            String batchId,
            long expectedVersion,
            String claimId,
            long nowMillis,
            Instant leaseExpiresAt) throws SQLException {
        String sql = "UPDATE ja_approval_batch SET batch_state = 'EXECUTING', claim_id = ?, "
                + "claimed_at_ms = ?, lease_expires_at_ms = ?, "
                + "batch_version = batch_version + 1, updated_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND batch_state = 'READY' AND batch_version = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, claimId);
            statement.setLong(2, nowMillis);
            if (leaseExpiresAt == null) {
                statement.setNull(3, Types.BIGINT);
            } else {
                statement.setLong(3, leaseExpiresAt.toEpochMilli());
            }
            statement.setLong(4, nowMillis);
            statement.setString(5, key.tenantId());
            statement.setString(6, key.userId());
            statement.setString(7, key.sessionId());
            statement.setString(8, batchId);
            statement.setLong(9, expectedVersion);
            return statement.executeUpdate();
        }
    }

    /** Extracts a runtime owner from structured claim ids, returning null for legacy synthetic ids. */
    private static String claimOwner(String claimId) {
        if (claimId == null || !claimId.startsWith("claim:")) {
            return null;
        }
        int separator = claimId.indexOf(':', "claim:".length());
        return separator > "claim:".length()
                ? claimId.substring("claim:".length(), separator)
                : null;
    }

    /** Marks an owned EXECUTING batch COMPLETED while preserving claim identity and bumping version. */
    private static int completeBatchRow(
            Connection connection,
            SessionKey key,
            String batchId,
            String claimId,
            long expectedVersion,
            long nowMillis) throws SQLException {
        String sql = "UPDATE ja_approval_batch SET batch_state = 'COMPLETED', "
                + "batch_version = batch_version + 1, updated_at_ms = ?, completed_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND batch_state = 'EXECUTING' AND batch_version = ? AND claim_id = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.setLong(2, nowMillis);
            statement.setString(3, key.tenantId());
            statement.setString(4, key.userId());
            statement.setString(5, key.sessionId());
            statement.setString(6, batchId);
            statement.setLong(7, expectedVersion);
            statement.setString(8, claimId);
            return statement.executeUpdate();
        }
    }

    /** Cancels all still-pending approval requests while preserving decided audit resolutions. */
    private static void cancelPendingRequests(
            Connection connection, SessionKey key, String batchId, long nowMillis)
            throws SQLException {
        String sql = "UPDATE ja_approval_request SET approval_status = 'CANCELLED', "
                + "updated_at_ms = ? WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                + "AND batch_id = ? AND approval_status = 'PENDING'";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            statement.setString(5, batchId);
            statement.executeUpdate();
        }
    }

    /** Cancels a WAITING or READY batch with version compare-and-set. */
    private static int cancelBatchRow(
            Connection connection,
            SessionKey key,
            String batchId,
            long expectedVersion,
            long nowMillis) throws SQLException {
        String sql = "UPDATE ja_approval_batch SET batch_state = 'CANCELLED', "
                + "batch_version = batch_version + 1, updated_at_ms = ?, completed_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND batch_state IN ('WAITING', 'READY') AND batch_version = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.setLong(2, nowMillis);
            statement.setString(3, key.tenantId());
            statement.setString(4, key.userId());
            statement.setString(5, key.sessionId());
            statement.setString(6, batchId);
            statement.setLong(7, expectedVersion);
            return statement.executeUpdate();
        }
    }

    /** Transitions an executing batch to OUTCOME_UNKNOWN while preserving claim id. */
    private static int markOutcomeUnknownRow(
            Connection connection,
            SessionKey key,
            String batchId,
            String claimId,
            long expectedVersion,
            long nowMillis) throws SQLException {
        String sql = "UPDATE ja_approval_batch SET batch_state = 'OUTCOME_UNKNOWN', "
                + "batch_version = batch_version + 1, updated_at_ms = ? "
                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND batch_id = ? "
                + "AND batch_state = 'EXECUTING' AND claim_id = ? AND batch_version = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, nowMillis);
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            statement.setString(5, batchId);
            statement.setString(6, claimId);
            statement.setLong(7, expectedVersion);
            return statement.executeUpdate();
        }
    }

    /** Rejects any direct session mutation while an open approval batch exists. */
    private static void requireNoOpenBatch(Connection connection, SessionKey key)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT batch_id FROM ja_approval_batch "
                        + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                        + "AND batch_state IN ('WAITING', 'READY', 'EXECUTING', 'OUTCOME_UNKNOWN') "
                        + "LIMIT 1")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    throw JaException.approvalConflict(
                            "Session '" + key.sessionId()
                                    + "' owns an open approval batch: " + row.getString(1));
                }
            }
        }
    }

    /** Reads at most the declared content length with a strict 25 MiB allocation and stream ceiling. */
    private static byte[] readBoundedContent(ResultSet row, long expectedSize) throws SQLException {
        if (expectedSize < 0 || expectedSize > MAX_ATTACHMENT_BYTES) {
            throw new SessionStorageException(
                    "Attachment size is outside supported range: " + expectedSize, null);
        }
        long readLimit = Math.min(expectedSize, MAX_ATTACHMENT_BYTES) + 1;
        try (InputStream stream = row.getBinaryStream("content_data")) {
            if (stream == null) {
                throw new SessionStorageException("Attachment content stream is null", null);
            }
            ByteArrayOutputStream content = new ByteArrayOutputStream(
                    (int) Math.min(expectedSize, 8192L));
            byte[] buffer = new byte[8192];
            long total = 0;
            while (total < readLimit) {
                int remaining = (int) Math.min(buffer.length, readLimit - total);
                int read = stream.read(buffer, 0, remaining);
                if (read == -1) {
                    break;
                }
                total += read;
                if (total > expectedSize) {
                    throw new SessionStorageException(
                            "Attachment content exceeds declared size: " + expectedSize, null);
                }
                content.write(buffer, 0, read);
            }
            if (total != expectedSize) {
                throw new SessionStorageException(
                        "Attachment content size mismatch: expected " + expectedSize
                                + " but was " + total,
                        null);
            }
            return content.toByteArray();
        } catch (java.io.IOException error) {
            throw new SessionStorageException("Cannot read attachment content stream", error);
        }
    }

    /** Verifies materialized attachment bytes match the stored digest before returning them. */
    private static void verifyAttachmentDigest(AttachmentRef reference, byte[] content) {
        String actualDigest = sha256Hex(content);
        if (!actualDigest.equalsIgnoreCase(reference.sha256())) {
            throw new SessionStorageException(
                    "Attachment '" + reference.attachmentId()
                            + "' failed SHA-256 integrity verification",
                    null);
        }
    }

    /** Rejects a new run start while this session already owns a durable active run. */
    private static void requireNoActiveRun(Connection connection, SessionKey key)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ACTIVE_RUN)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    throw new SessionBusyException(key.sessionId());
                }
            }
        }
    }

    /** Enforces exact domain-key equality on a fetched row as defense against collation collapse. */
    private static void requireExactSessionKey(
            SessionKey expected, SessionKey actual, String action) {
        if (!expected.equals(actual)) {
            throw identityMismatch(action, expected, actual);
        }
    }

    /** Builds a consistent storage diagnostic when a database row violates exact identity semantics. */
    private static SessionStorageException identityMismatch(
            String action, SessionKey expected, SessionKey actual) {
        return new SessionStorageException(
                "Database identity mismatch during " + action + ": expected " + expected
                        + " but found " + actual,
                null);
    }

    /** Validates a non-null, non-blank persisted identifier. */
    private static String requireIdentity(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw JaException.invalidArgument(name + " cannot be blank");
        }
        if (value.length() > 128) {
            throw JaException.invalidArgument(name + " exceeds maximum length of 128");
        }
        return value;
    }

    /** Returns the current header or the exact domain missing-session failure. */
    private SessionSnapshot requireSession(Connection connection, SessionKey key, boolean forUpdate)
            throws SQLException {
        Objects.requireNonNull(key, "key");
        SessionSnapshot snapshot = findSession(connection, key, forUpdate);
        if (snapshot == null) {
            throw new SessionNotFoundException(key.sessionId());
        }
        return snapshot;
    }

    /** Reads a header by full identity with an optional row lock using only explicit columns. */
    private SessionSnapshot findSession(Connection connection, SessionKey key, boolean forUpdate)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                forUpdate ? SELECT_SESSION_FOR_UPDATE : SELECT_SESSION)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                SessionSnapshot snapshot = codec.snapshotFrom(row);
                requireExactSessionKey(key, snapshot.key(), "find session");
                return snapshot;
            }
        }
    }

    /** Loads the entry ids of exactly one tenant-scoped session for duplicate-identity validation. */
    private static Set<String> loadEntryIds(Connection connection, SessionKey key) throws SQLException {
        Set<String> ids = new HashSet<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM ja_session_entry "
                        + "WHERE tenant_id = ? AND user_id = ? AND session_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getString("id"));
                }
            }
        }
        return ids;
    }

    /** Checks target ownership within the same tenant-scoped session before a branch switch. */
    private static boolean entryExists(Connection connection, SessionKey key, String entryId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM ja_session_entry "
                        + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, entryId);
            try (ResultSet row = statement.executeQuery()) {
                return row.next();
            }
        }
    }

    /** Reads one operation binding scoped to the full tenant session identity. */
    private static Optional<String> findRunId(
            Connection connection, SessionKey key, String operationKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT operation_key, run_id FROM ja_session_operation "
                        + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                        + "AND operation_key = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, operationKey);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                if (!operationKey.equals(row.getString("operation_key"))) {
                    throw new SessionStorageException(
                            "Database identity mismatch while loading operation key", null);
                }
                return Optional.of(row.getString("run_id"));
            }
        }
    }

    /** Reads existing attachment metadata for conflict validation without loading binary content. */
    private static AttachmentRef findExistingAttachmentRef(
            Connection connection, SessionKey key, String attachmentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT attachment_id, modality, mime_type, file_name, size_bytes, sha256 "
                        + "FROM ja_session_attachment WHERE tenant_id = ? AND user_id = ? "
                        + "AND session_id = ? AND attachment_id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            statement.setString(4, attachmentId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                return new AttachmentRef(
                        row.getString("attachment_id"),
                        MediaModality.valueOf(row.getString("modality")),
                        row.getString("mime_type"),
                        row.getString("file_name"),
                        row.getLong("size_bytes"),
                        row.getString("sha256"));
            }
        }
    }

    /** Executes one tenant-scoped delete/update statement with three identity parameters. */
    private static void executeScopedIdentityUpdate(
            Connection connection, String sql, SessionKey key, String thirdIdentity)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, thirdIdentity);
            statement.executeUpdate();
        }
    }

    /** Resolves a current token for legacy owner-id calls; the transaction revalidates its generation. */
    private RunOwnership requireOwnership(SessionKey key, String runId, String ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        StoredRun run = findRun(key, runId)
                .orElseThrow(() -> new SessionConflictException(
                        key.sessionId(), "Run id '" + runId + "' does not exist for this session"));
        RunOwnership current = run.executionOwnership();
        if (current == null || !current.executionOwner().equals(ownerId)) {
            throw new SessionConflictException(
                    key.sessionId(), "Run '" + runId + "' is not owned by runtime " + ownerId);
        }
        return current;
    }

    /**
     * Verifies owner, generation, lifecycle, and active-run fencing while the run row is locked.
     *
     * <p>Lease expiration controls acquisition of the next generation; every mutation still checks
     * the exact generation so a stale runtime cannot write even after another owner has taken over.
     */
    private static void verifyRunOwnership(
            Connection connection,
            SessionKey key,
            StoredRun existing,
            RunOwnership ownership) throws SQLException {
        if (existing == null) {
            throw new SessionConflictException(
                    key.sessionId(), "Run record does not exist for ownership fencing");
        }
        if (existing.state().isTerminal()) {
            throw new SessionConflictException(
                    key.sessionId(), "Run '" + existing.runId() + "' is already terminal");
        }
        RunOwnership recorded = existing.executionOwnership();
        if (recorded == null) {
            if (ownership != null) {
                throw new SessionConflictException(
                        key.sessionId(), "Run '" + existing.runId() + "' has no execution owner");
            }
        } else if (ownership == null || !recorded.matches(ownership)) {
            throw new SessionConflictException(
                    key.sessionId(),
                    "Run '" + existing.runId() + "' is fenced by a different execution generation");
        }
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ACTIVE_RUN)) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                if (row.next() && !existing.runId().equals(row.getString("run_id"))) {
                    throw new SessionConflictException(
                            key.sessionId(),
                            "Run '" + existing.runId() + "' is not the active durable run");
                }
            }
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
            Connection connection, SessionKey key, long expectedVersion, long fallbackActualVersion)
            throws SQLException {
        long actualVersion = fallbackActualVersion;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT version FROM ja_session "
                        + "WHERE tenant_id = ? AND user_id = ? AND id = ?")) {
            statement.setString(1, key.tenantId());
            statement.setString(2, key.userId());
            statement.setString(3, key.sessionId());
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    actualVersion = row.getLong("version");
                }
            }
        }
        return new SessionConflictException(key.sessionId(), expectedVersion, actualVersion);
    }

    /** Creates the exact non-version conflict used for conflicting idempotency-key reuse. */
    private static SessionConflictException operationConflict(
            String sessionId, String operationKey, String existingRunId) {
        return new SessionConflictException(
                sessionId,
                "Operation key '" + operationKey + "' is already bound to run '" + existingRunId + "'");
    }

    /** Reads a nullable millisecond timestamp column. */
    private static Instant nullableInstant(ResultSet row, String column) throws SQLException {
        Long value = nullableLong(row, column);
        return value == null ? null : Instant.ofEpochMilli(value);
    }

    /** Reads a nullable BIGINT column using wasNull to distinguish SQL null from zero. */
    private static Long nullableLong(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    /** Returns the current UTC instant at the schema's millisecond precision. */
    private static Instant now() {
        return Instant.ofEpochMilli(System.currentTimeMillis());
    }

    /** Normalizes nullable partition values exactly like {@link SessionKey}. */
    private static String normalize(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }

    /**
     * Attachment writer which collects pending queue attachment bodies for the suspension transaction.
     *
     * <p>The same batch is encoded into both the frozen batch JSON and the continuation JSON using
     * one collector, so identical queue payloads reuse one durable reference and one stored row
     * instead of duplicating binary columns or losing the link between both stored representations.
     */
    private static final class QueueAttachmentCollector implements AttachmentWriter {
        private final Map<String, AttachmentRef> references = new LinkedHashMap<>();
        private final Map<String, StoredAttachment> attachments = new LinkedHashMap<>();

        @Override
        public AttachmentRef write(AttachmentContent content) {
            Objects.requireNonNull(content, "content");
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(content.base64Data());
            } catch (IllegalArgumentException error) {
                throw JaException.invalidAttachment(
                        "Cannot encode pending queue attachment with invalid base64 payload",
                        error);
            }
            if (bytes.length > MAX_ATTACHMENT_BYTES) {
                throw JaException.invalidAttachment(
                        "Pending queue attachment exceeds supported size: " + bytes.length);
            }
            String digest = sha256Hex(bytes);
            String fileName = content instanceof DocumentContent document
                    ? document.fileName()
                    : null;
            String key = content.modality().name()
                    + "|" + content.mimeType()
                    + "|" + (fileName == null ? "" : fileName)
                    + "|" + bytes.length
                    + "|" + digest;
            AttachmentRef existing = references.get(key);
            if (existing != null) {
                return existing;
            }
            AttachmentRef reference = new AttachmentRef(
                    "att-" + UUID.randomUUID(),
                    content.modality(),
                    content.mimeType(),
                    fileName,
                    bytes.length,
                    digest);
            references.put(key, reference);
            attachments.put(
                    reference.attachmentId(),
                    new StoredAttachment(reference, bytes));
            return reference;
        }

        /** Returns every distinct pending queue attachment collected so far. */
        List<StoredAttachment> attachments() {
            return List.copyOf(attachments.values());
        }
    }

    /** Attachment entry/block location derived from message payload references or batch fallback. */
    private record AttachmentLocation(String entryId, int blockIndex) {
    }

    /** Immutable batch row projection before frozen JSON decoding. */
    private record BatchRecord(
            String batchId,
            String runId,
            int turnIndex,
            String assistantEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            ApprovalBatchStatus state,
            long batchVersion,
            String policyRevision,
            String frozenBatchJson,
            String continuationJson,
            String claimId,
            Long claimedAtMs,
            long createdAtMs,
            long updatedAtMs,
            Long completedAtMs,
            Long leaseExpiresAtMs) {
    }

    /** Approval request row paired with its current safe view. */
    private record RequestRecord(ApprovalRequest request, ApprovalView view) {
        private ApprovalStatus status() {
            return view.status();
        }

        private ApprovalResolution resolution() {
            return view.resolution();
        }
    }
}
