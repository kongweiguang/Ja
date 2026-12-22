/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc.execution;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcValues;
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
 * JDBC DAO for durable {@code ja_run} lifecycle rows and {@code ja_operation} idempotency bindings.
 *
 * <p>Preserves raw {@code generation} values even when {@code owner_id} and {@code lease_until_ms}
 * are cleared during suspension or {@code OUTCOME_UNKNOWN} transitions so subsequent claims always
 * advance the fencing token monotonically. Accepts a caller-owned {@link Connection} and never
 * commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcRunDao {
    private static final String SELECT_RUN_COLUMNS =
            "tenant_id, user_id, session_id, run_id, run_state, execution_phase, run_revision, "
                    + "owner_id, generation, lease_until_ms, first_entry_id, final_entry_id, "
                    + "parent_session_id, parent_run_id, subrun_depth, output_contract_id, "
                    + "output_contract_fingerprint, profile_json, accounting_json, "
                    + "terminal_result_json, error_code, error_message, "
                    + "created_at_ms, updated_at_ms, completed_at_ms";

    private static final String SELECT_OPERATION =
            "SELECT request_fingerprint, run_id FROM ja_operation "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND operation_key = ?";

    private static final String INSERT_OPERATION =
            "INSERT INTO ja_operation ("
                    + "tenant_id, user_id, session_id, operation_key, request_fingerprint, "
                    + "run_id, created_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?)";

    private static final String INSERT_RUN =
            "INSERT INTO ja_run ("
                    + "tenant_id, user_id, session_id, run_id, run_state, execution_phase, "
                    + "run_revision, owner_id, generation, lease_until_ms, first_entry_id, "
                    + "final_entry_id, parent_session_id, parent_run_id, subrun_depth, "
                    + "output_contract_id, output_contract_fingerprint, profile_json, "
                    + "accounting_json, terminal_result_json, error_code, error_message, "
                    + "created_at_ms, updated_at_ms, completed_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String UPDATE_RUN =
            "UPDATE ja_run SET run_state = ?, execution_phase = ?, run_revision = ?, "
                    + "owner_id = ?, generation = ?, lease_until_ms = ?, first_entry_id = ?, "
                    + "final_entry_id = ?, accounting_json = ?, terminal_result_json = ?, "
                    + "error_code = ?, error_message = ?, updated_at_ms = ?, completed_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ?";

    private static final String SELECT_RUN_BY_KEY =
            "SELECT " + SELECT_RUN_COLUMNS
                    + " FROM ja_run WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ?";

    private static final String SELECT_RUN_BY_KEY_FOR_UPDATE =
            SELECT_RUN_BY_KEY + " FOR UPDATE";

    private static final String SELECT_RUNS_BY_SESSION =
            "SELECT " + SELECT_RUN_COLUMNS
                    + " FROM ja_run WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "ORDER BY created_at_ms ASC, run_id ASC";

    private static final String SELECT_CHILDREN =
            "SELECT " + SELECT_RUN_COLUMNS
                    + " FROM ja_run WHERE tenant_id = ? AND user_id = ? "
                    + "AND parent_session_id = ? AND parent_run_id = ? "
                    + "ORDER BY created_at_ms ASC, run_id ASC";

    private static final String COUNT_ACTIVE_CHILDREN =
            "SELECT COUNT(*) FROM ja_run WHERE tenant_id = ? AND user_id = ? "
                    + "AND parent_session_id = ? AND parent_run_id = ? "
                    + "AND run_state IN ('ACCEPTED', 'RUNNING', 'SUSPENDED', "
                    + "'OUTCOME_UNKNOWN', 'CANCEL_REQUESTED')";

    private static final String EXISTS_NON_TERMINAL_RUN =
            "SELECT 1 FROM ja_run WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_state NOT IN ('COMPLETED', 'CANCELLED', 'FAILED') LIMIT 1";

    private static final String RENEW_LEASE =
            "UPDATE ja_run SET lease_until_ms = ?, updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                    + "AND owner_id = ? AND generation = ? "
                    + "AND (lease_until_ms IS NOT NULL AND lease_until_ms > ?) "
                    + "AND run_state NOT IN ('COMPLETED', 'CANCELLED', 'FAILED')";

    private static final String SELECT_RECOVERABLE =
            "SELECT " + SELECT_RUN_COLUMNS + " FROM ja_run r "
                    + "WHERE (r.lease_until_ms IS NULL OR r.lease_until_ms <= ?) "
                    + "AND (r.run_state IN ('ACCEPTED', 'RUNNING', 'CANCEL_REQUESTED') "
                    + "OR (r.run_state = 'SUSPENDED' AND EXISTS ("
                    + "SELECT 1 FROM ja_suspension s "
                    + "WHERE s.tenant_id = r.tenant_id AND s.user_id = r.user_id "
                    + "AND s.session_id = r.session_id AND s.run_id = r.run_id "
                    + "AND s.suspension_state IN ('READY', 'CANCELLED')) "
                    + "AND NOT EXISTS ("
                    + "SELECT 1 FROM ja_suspension s2 "
                    + "WHERE s2.tenant_id = r.tenant_id AND s2.user_id = r.user_id "
                    + "AND s2.session_id = r.session_id AND s2.run_id = r.run_id "
                    + "AND s2.suspension_state = 'OPEN'))) "
                    + "ORDER BY r.run_id ASC LIMIT ?";

    private static final String SELECT_RECOVERABLE_AFTER =
            "SELECT " + SELECT_RUN_COLUMNS + " FROM ja_run r "
                    + "WHERE r.run_id > ? "
                    + "AND (r.lease_until_ms IS NULL OR r.lease_until_ms <= ?) "
                    + "AND (r.run_state IN ('ACCEPTED', 'RUNNING', 'CANCEL_REQUESTED') "
                    + "OR (r.run_state = 'SUSPENDED' AND EXISTS ("
                    + "SELECT 1 FROM ja_suspension s "
                    + "WHERE s.tenant_id = r.tenant_id AND s.user_id = r.user_id "
                    + "AND s.session_id = r.session_id AND s.run_id = r.run_id "
                    + "AND s.suspension_state IN ('READY', 'CANCELLED')) "
                    + "AND NOT EXISTS ("
                    + "SELECT 1 FROM ja_suspension s2 "
                    + "WHERE s2.tenant_id = r.tenant_id AND s2.user_id = r.user_id "
                    + "AND s2.session_id = r.session_id AND s2.run_id = r.run_id "
                    + "AND s2.suspension_state = 'OPEN'))) "
                    + "ORDER BY r.run_id ASC LIMIT ?";

    private final JdbcCodec codec;

    /** Creates a run DAO backed by the shared JSON codec adapter. */
    public JdbcRunDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Looks up an idempotency operation binding within one session partition. */
    public Optional<OperationBinding> findOperation(
            Connection connection, SessionKey sessionKey, String operationKey) throws SQLException {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(operationKey, "operationKey");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_OPERATION)) {
            JdbcValues.bindSessionKey(statement, 1, sessionKey);
            statement.setString(4, operationKey);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(new OperationBinding(
                        rows.getString("request_fingerprint"),
                        rows.getString("run_id")));
            }
        }
    }

    /** Inserts an idempotency operation binding inside the caller's transaction. */
    public void insertOperation(
            Connection connection,
            SessionKey sessionKey,
            String operationKey,
            String requestFingerprint,
            String runId,
            Instant now) throws SQLException {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(requestFingerprint, "requestFingerprint");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(now, "now");
        try (PreparedStatement statement = connection.prepareStatement(INSERT_OPERATION)) {
            JdbcValues.bindSessionKey(statement, 1, sessionKey);
            statement.setString(4, operationKey);
            statement.setString(5, requestFingerprint);
            statement.setString(6, runId);
            statement.setLong(7, now.toEpochMilli());
            statement.executeUpdate();
        }
    }

    /** Inserts a newly admitted durable run row, requiring non-null {@code first_entry_id}. */
    public void insertRun(Connection connection, StoredRun run) throws SQLException {
        Objects.requireNonNull(run, "run");
        if (run.firstEntryId() == null) {
            throw JaException.invalidArgument(
                    "Run '" + run.runId() + "' requires a non-null firstEntryId for JDBC storage");
        }
        try (PreparedStatement statement = connection.prepareStatement(INSERT_RUN)) {
            JdbcValues.bindRunKey(statement, 1, run.key());
            statement.setString(5, run.state().name());
            statement.setString(6, run.phase().name());
            statement.setLong(7, run.revision());
            ExecutionFence fence = run.fence();
            JdbcValues.setNullableString(statement, 8, fence == null ? null : fence.ownerId());
            statement.setLong(9, fence == null ? 0L : fence.generation());
            JdbcValues.setNullableInstantMs(statement, 10, fence == null ? null : fence.leaseUntil());
            statement.setString(11, run.firstEntryId());
            JdbcValues.setNullableString(statement, 12, run.finalEntryId());
            JdbcValues.setNullableString(statement, 13, run.parentSessionId());
            JdbcValues.setNullableString(statement, 14, run.parentRunId());
            statement.setInt(15, run.subrunDepth());
            JdbcValues.setNullableString(statement, 16, run.outputContractId());
            JdbcValues.setNullableString(statement, 17, run.outputContractFingerprint());
            statement.setString(18, codec.encodeRunProfile(run.profile()));
            statement.setString(19, codec.encodeRunAccounting(run.accounting()));
            JdbcValues.setNullableString(
                    statement,
                    20,
                    run.terminalResultJson() == null
                            ? null
                            : codec.encodeJsonObject(run.terminalResultJson()));
            JdbcValues.setNullableString(statement, 21, run.errorCode());
            JdbcValues.setNullableString(statement, 22, run.errorMessage());
            statement.setLong(23, run.createdAt().toEpochMilli());
            statement.setLong(24, run.updatedAt().toEpochMilli());
            JdbcValues.setNullableInstantMs(statement, 25, run.completedAt());
            statement.executeUpdate();
        }
    }

    /** Updates mutable run columns while preserving the monotonic fencing {@code generation}. */
    public void updateRun(Connection connection, StoredRun run, long generation) throws SQLException {
        Objects.requireNonNull(run, "run");
        if (run.firstEntryId() == null) {
            throw JaException.invalidArgument(
                    "Run '" + run.runId() + "' requires a non-null firstEntryId for JDBC storage");
        }
        ExecutionFence fence = run.fence();
        // Never allow a caller-supplied fence (for example a restart resolution token) to regress
        // the monotonic fencing generation counter stored on ja_run.
        long persistedGeneration = Math.max(generation, fence == null ? 0L : fence.generation());
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_RUN)) {
            statement.setString(1, run.state().name());
            statement.setString(2, run.phase().name());
            statement.setLong(3, run.revision());
            JdbcValues.setNullableString(statement, 4, fence == null ? null : fence.ownerId());
            statement.setLong(5, persistedGeneration);
            JdbcValues.setNullableInstantMs(statement, 6, fence == null ? null : fence.leaseUntil());
            statement.setString(7, run.firstEntryId());
            JdbcValues.setNullableString(statement, 8, run.finalEntryId());
            statement.setString(9, codec.encodeRunAccounting(run.accounting()));
            JdbcValues.setNullableString(
                    statement,
                    10,
                    run.terminalResultJson() == null
                            ? null
                            : codec.encodeJsonObject(run.terminalResultJson()));
            JdbcValues.setNullableString(statement, 11, run.errorCode());
            JdbcValues.setNullableString(statement, 12, run.errorMessage());
            statement.setLong(13, run.updatedAt().toEpochMilli());
            JdbcValues.setNullableInstantMs(statement, 14, run.completedAt());
            JdbcValues.bindRunKey(statement, 15, run.key());
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException("Run row disappeared during update: " + run.runId());
            }
        }
    }

    /** Reads one run without locking. */
    public Optional<StoredRun> findRun(Connection connection, RunKey runKey) throws SQLException {
        return selectRunRecord(connection, runKey, false).map(RunRecord::run);
    }

    /** Reads and optionally locks one run row, exposing its raw monotonic generation counter. */
    public Optional<RunRecord> lockRun(Connection connection, RunKey runKey, boolean forUpdate)
            throws SQLException {
        return selectRunRecord(connection, runKey, forUpdate);
    }

    /** Lists all runs belonging to a session in deterministic creation-time then run-id order. */
    public List<StoredRun> listRuns(Connection connection, SessionKey sessionKey)
            throws SQLException {
        Objects.requireNonNull(sessionKey, "sessionKey");
        List<StoredRun> runs = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_RUNS_BY_SESSION)) {
            JdbcValues.bindSessionKey(statement, 1, sessionKey);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    runs.add(mapRecord(rows).run());
                }
            }
        }
        return List.copyOf(runs);
    }

    /** Lists child runs spawned by {@code parentRun} in deterministic creation order. */
    public List<StoredRun> findChildren(Connection connection, RunKey parentRun) throws SQLException {
        Objects.requireNonNull(parentRun, "parentRun");
        List<StoredRun> children = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_CHILDREN)) {
            statement.setString(1, parentRun.tenantId());
            statement.setString(2, parentRun.userId());
            statement.setString(3, parentRun.sessionId());
            statement.setString(4, parentRun.runId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    children.add(mapRecord(rows).run());
                }
            }
        }
        return List.copyOf(children);
    }

    /** Counts child runs holding an active admission slot under the locked parent boundary. */
    public int countActiveChildren(Connection connection, RunKey parentRun) throws SQLException {
        Objects.requireNonNull(parentRun, "parentRun");
        try (PreparedStatement statement = connection.prepareStatement(COUNT_ACTIVE_CHILDREN)) {
            statement.setString(1, parentRun.tenantId());
            statement.setString(2, parentRun.userId());
            statement.setString(3, parentRun.sessionId());
            statement.setString(4, parentRun.runId());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        }
    }

    /** Returns {@code true} if the session owns any non-terminal run (including suspended or unknown). */
    public boolean hasNonTerminalRun(Connection connection, SessionKey sessionKey)
            throws SQLException {
        Objects.requireNonNull(sessionKey, "sessionKey");
        try (PreparedStatement statement = connection.prepareStatement(EXISTS_NON_TERMINAL_RUN)) {
            JdbcValues.bindSessionKey(statement, 1, sessionKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /** Renews an active, unexpired execution lease strictly matching owner id and fencing generation. */
    public boolean renew(
            Connection connection,
            RunKey runKey,
            ExecutionFence fence,
            Instant newLeaseUntil,
            Instant now) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(fence, "fence");
        Objects.requireNonNull(newLeaseUntil, "newLeaseUntil");
        Objects.requireNonNull(now, "now");
        try (PreparedStatement statement = connection.prepareStatement(RENEW_LEASE)) {
            statement.setLong(1, newLeaseUntil.toEpochMilli());
            statement.setLong(2, now.toEpochMilli());
            JdbcValues.bindRunKey(statement, 3, runKey);
            statement.setString(7, fence.ownerId());
            statement.setLong(8, fence.generation());
            statement.setLong(9, now.toEpochMilli());
            return statement.executeUpdate() == 1;
        }
    }

    /**
     * Scans runs eligible for lease claim or recovery ordered deterministically by {@code run_id}
     * with keyset pagination so older partitions never starve.
     */
    public List<StoredRun> findRecoverable(
            Connection connection, Instant now, int limit, String afterRunId) throws SQLException {
        Objects.requireNonNull(now, "now");
        if (limit < 0) {
            throw JaException.invalidArgument("limit cannot be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        String sql = afterRunId == null ? SELECT_RECOVERABLE : SELECT_RECOVERABLE_AFTER;
        List<StoredRun> matches = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (afterRunId == null) {
                statement.setLong(1, now.toEpochMilli());
                statement.setInt(2, limit);
            } else {
                statement.setString(1, afterRunId);
                statement.setLong(2, now.toEpochMilli());
                statement.setInt(3, limit);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    matches.add(mapRecord(rows).run());
                }
            }
        }
        return List.copyOf(matches);
    }

    private Optional<RunRecord> selectRunRecord(
            Connection connection, RunKey runKey, boolean forUpdate) throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        String sql = forUpdate ? SELECT_RUN_BY_KEY_FOR_UPDATE : SELECT_RUN_BY_KEY;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(mapRecord(rows)) : Optional.empty();
            }
        }
    }

    private RunRecord mapRecord(ResultSet row) throws SQLException {
        String ownerId = row.getString("owner_id");
        long rawGeneration = row.getLong("generation");
        Instant leaseUntil = JdbcValues.getNullableInstantMs(row, "lease_until_ms");
        ExecutionFence fence = ownerId != null && leaseUntil != null
                ? new ExecutionFence(ownerId, rawGeneration, leaseUntil)
                : null;
        String terminalJson = JdbcValues.readLargeText(row, "terminal_result_json");
        JsonObject terminalResult = terminalJson == null
                ? null
                : codec.decodeJsonObject(terminalJson);
        StoredRun run = new StoredRun(
                JdbcValues.readRunKey(row),
                RunState.valueOf(row.getString("run_state")),
                ExecutionPhase.valueOf(row.getString("execution_phase")),
                row.getLong("run_revision"),
                fence,
                row.getString("first_entry_id"),
                row.getString("final_entry_id"),
                codec.decodeRunProfile(JdbcValues.readLargeText(row, "profile_json")),
                codec.decodeRunAccounting(JdbcValues.readLargeText(row, "accounting_json")),
                row.getString("output_contract_id"),
                row.getString("output_contract_fingerprint"),
                row.getString("parent_session_id"),
                row.getString("parent_run_id"),
                row.getInt("subrun_depth"),
                row.getString("error_code"),
                JdbcValues.readLargeText(row, "error_message"),
                terminalResult,
                JdbcValues.getInstantMs(row, "created_at_ms"),
                JdbcValues.getInstantMs(row, "updated_at_ms"),
                JdbcValues.getNullableInstantMs(row, "completed_at_ms"));
        return new RunRecord(run, rawGeneration);
    }

    /** Stored idempotency binding pairing a request fingerprint with its run id. */
    public record OperationBinding(String requestFingerprint, String runId) {
    }

    /** Persisted run paired with its monotonic raw fencing generation column. */
    public record RunRecord(StoredRun run, long rawGeneration) {
    }
}
