/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc.execution;

import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcCodec;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcValues;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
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
 * JDBC DAO for the unified {@code ja_tool_intent} preflight and outcome ledger.
 *
 * <p>Uses portable update-then-insert under the caller's {@code ja_session -> ja_run} lock and
 * preserves {@code created_at_ms} across transitions. Accepts a caller-owned {@link Connection}
 * and never commits or rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcToolIntentDao {
    private static final String SELECT_COLUMNS =
            "tenant_id, user_id, session_id, run_id, batch_id, call_index, tool_call_id, "
                    + "tool_name, execution_key, intent_state, attempt, generation, arguments_json, "
                    + "tool_fingerprint, replay_policy, result_json, resolution_actor, "
                    + "resolution_reason, tool_origin_json, updated_at_ms";

    private static final String SELECT_ONE =
            "SELECT " + SELECT_COLUMNS + " FROM ja_tool_intent "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ? AND call_index = ?";

    private static final String SELECT_BATCH =
            "SELECT " + SELECT_COLUMNS + " FROM ja_tool_intent "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ? "
                    + "ORDER BY call_index ASC";

    private static final String SELECT_ALL_BY_RUN =
            "SELECT " + SELECT_COLUMNS + " FROM ja_tool_intent "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND run_id = ? "
                    + "ORDER BY batch_id ASC, call_index ASC";

    private static final String SELECT_EXEC_KEY_OWNER =
            "SELECT tenant_id, user_id, session_id, run_id, batch_id, call_index "
                    + "FROM ja_tool_intent "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? AND execution_key = ?";

    private static final String EXISTS_OUTCOME_UNKNOWN_FOR_SESSION =
            "SELECT 1 FROM ja_tool_intent "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND intent_state = 'OUTCOME_UNKNOWN' LIMIT 1";

    private static final String UPDATE_INTENT =
            "UPDATE ja_tool_intent SET tool_call_id = ?, tool_name = ?, execution_key = ?, "
                    + "intent_state = ?, attempt = ?, generation = ?, arguments_json = ?, "
                    + "tool_fingerprint = ?, replay_policy = ?, result_json = ?, "
                    + "resolution_actor = ?, resolution_reason = ?, tool_origin_json = ?, "
                    + "updated_at_ms = ? "
                    + "WHERE tenant_id = ? AND user_id = ? AND session_id = ? "
                    + "AND run_id = ? AND batch_id = ? AND call_index = ?";

    private static final String INSERT_INTENT =
            "INSERT INTO ja_tool_intent ("
                    + "tenant_id, user_id, session_id, run_id, batch_id, call_index, tool_call_id, "
                    + "tool_name, execution_key, intent_state, attempt, generation, arguments_json, "
                    + "tool_fingerprint, replay_policy, result_json, resolution_actor, "
                    + "resolution_reason, tool_origin_json, created_at_ms, updated_at_ms"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcCodec codec;

    /** Creates a tool-intent DAO backed by the shared JSON codec adapter. */
    public JdbcToolIntentDao(JdbcCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /**
     * Returns {@code true} if {@code executionKey} is already owned by a different intent
     * coordinate within the same tenant/user/session partition.
     */
    public boolean isExecutionKeyOwnedByOther(Connection connection, ToolIntent intent)
            throws SQLException {
        Objects.requireNonNull(intent, "intent");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_EXEC_KEY_OWNER)) {
            JdbcValues.bindSessionKey(statement, 1, intent.run().sessionKey());
            statement.setString(4, intent.executionKey());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return false;
                }
                RunKey ownerRun = JdbcValues.readRunKey(rows);
                String ownerBatch = rows.getString("batch_id");
                int ownerCallIndex = rows.getInt("call_index");
                return !(ownerRun.equals(intent.run())
                        && ownerBatch.equals(intent.batchId())
                        && ownerCallIndex == intent.callIndex());
            }
        }
    }

    /** Returns {@code true} when any intent in {@code sessionKey} remains {@code OUTCOME_UNKNOWN}. */
    public boolean hasOutcomeUnknownForSession(Connection connection, SessionKey sessionKey)
            throws SQLException {
        Objects.requireNonNull(sessionKey, "sessionKey");
        try (PreparedStatement statement = connection.prepareStatement(
                EXISTS_OUTCOME_UNKNOWN_FOR_SESSION)) {
            JdbcValues.bindSessionKey(statement, 1, sessionKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /** Inserts or updates one intent row while preserving its original {@code created_at_ms}. */
    public void upsert(Connection connection, ToolIntent intent, Instant now) throws SQLException {
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(now, "now");
        String argsJson = codec.encodeJsonObject(intent.arguments());
        String resultJson = intent.result() == null
                ? null
                : codec.encodeIntentResult(intent.result(), intent.projectedResult());
        String originJson = codec.encodeToolOrigin(intent.origin());
        try (PreparedStatement update = connection.prepareStatement(UPDATE_INTENT)) {
            update.setString(1, intent.toolCallId());
            update.setString(2, intent.toolName());
            update.setString(3, intent.executionKey());
            update.setString(4, intent.state().name());
            update.setInt(5, intent.attempt());
            update.setLong(6, intent.generation());
            update.setString(7, argsJson);
            update.setString(8, intent.toolFingerprint());
            update.setString(9, intent.replayPolicy().name());
            JdbcValues.setNullableString(update, 10, resultJson);
            JdbcValues.setNullableString(update, 11, intent.resolutionActor());
            JdbcValues.setNullableString(update, 12, intent.resolutionReason());
            update.setString(13, originJson);
            update.setLong(14, intent.updatedAt().toEpochMilli());
            JdbcValues.bindRunKey(update, 15, intent.run());
            update.setString(19, intent.batchId());
            update.setInt(20, intent.callIndex());
            if (update.executeUpdate() > 0) {
                return;
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(INSERT_INTENT)) {
            JdbcValues.bindRunKey(insert, 1, intent.run());
            insert.setString(5, intent.batchId());
            insert.setInt(6, intent.callIndex());
            insert.setString(7, intent.toolCallId());
            insert.setString(8, intent.toolName());
            insert.setString(9, intent.executionKey());
            insert.setString(10, intent.state().name());
            insert.setInt(11, intent.attempt());
            insert.setLong(12, intent.generation());
            insert.setString(13, argsJson);
            insert.setString(14, intent.toolFingerprint());
            insert.setString(15, intent.replayPolicy().name());
            JdbcValues.setNullableString(insert, 16, resultJson);
            JdbcValues.setNullableString(insert, 17, intent.resolutionActor());
            JdbcValues.setNullableString(insert, 18, intent.resolutionReason());
            insert.setString(19, originJson);
            insert.setLong(20, now.toEpochMilli());
            insert.setLong(21, intent.updatedAt().toEpochMilli());
            insert.executeUpdate();
        }
    }

    /** Finds a single intent row by its composite primary key. */
    public Optional<ToolIntent> findOne(
            Connection connection, RunKey runKey, String batchId, int callIndex)
            throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ONE)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            statement.setString(5, batchId);
            statement.setInt(6, callIndex);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(mapRow(rows)) : Optional.empty();
            }
        }
    }

    /** Finds all intents for one batch in original {@code call_index} order. */
    public List<ToolIntent> findBatch(Connection connection, RunKey runKey, String batchId)
            throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        List<ToolIntent> intents = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_BATCH)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            statement.setString(5, batchId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    intents.add(mapRow(rows));
                }
            }
        }
        return List.copyOf(intents);
    }

    /** Finds all intents persisted for one run in deterministic batch/call-index order. */
    public List<ToolIntent> findAllForRun(Connection connection, RunKey runKey)
            throws SQLException {
        Objects.requireNonNull(runKey, "runKey");
        List<ToolIntent> intents = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(SELECT_ALL_BY_RUN)) {
            JdbcValues.bindRunKey(statement, 1, runKey);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    intents.add(mapRow(rows));
                }
            }
        }
        return List.copyOf(intents);
    }

    private ToolIntent mapRow(ResultSet row) throws SQLException {
        String resultJson = JdbcValues.readLargeText(row, "result_json");
        MessageCodec.DecodedIntentResult decodedResult = resultJson == null
                ? null
                : codec.decodeIntentResult(resultJson);
        ToolResult result = decodedResult == null ? null : decodedResult.result();
        ToolResult projectedResult = decodedResult == null ? null : decodedResult.projectedResult();
        String originJson = JdbcValues.readLargeText(row, "tool_origin_json");
        ToolOrigin origin = originJson == null
                ? ToolOrigin.local()
                : codec.decodeToolOrigin(originJson);
        return new ToolIntent(
                JdbcValues.readRunKey(row),
                row.getString("batch_id"),
                row.getInt("call_index"),
                row.getString("tool_call_id"),
                row.getString("tool_name"),
                codec.decodeJsonObject(JdbcValues.readLargeText(row, "arguments_json")),
                row.getString("tool_fingerprint"),
                ReplayPolicy.valueOf(row.getString("replay_policy")),
                row.getString("execution_key"),
                ToolIntentState.valueOf(row.getString("intent_state")),
                row.getInt("attempt"),
                row.getLong("generation"),
                result,
                row.getString("resolution_actor"),
                JdbcValues.readLargeText(row, "resolution_reason"),
                JdbcValues.getInstantMs(row, "updated_at_ms"),
                origin,
                projectedResult);
    }
}
