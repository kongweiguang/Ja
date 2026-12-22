/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc.maintenance;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.store.jdbc.session.JdbcSessionDao;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * JDBC DAO for paginated administrative session listing across single or all tenant partitions.
 *
 * <p>Returns all sessions (never filtered to waiting/suspended states) in deterministic
 * {@code updated_at_ms DESC, tenant_id ASC, user_id ASC, session_id ASC} order matching
 * {@code InMemorySessionStore}. Accepts a caller-owned {@link Connection} and never commits or
 * rolls back.
 *
 * @author kongweiguang
 */
public final class JdbcMaintenanceDao {
    private static final String SELECT_COLUMNS =
            "tenant_id, user_id, session_id, version, tip_entry_id, active_run_id, "
                    + "title, metadata_json, created_at_ms, updated_at_ms, archived_at_ms";

    private static final String LIST_PARTITION =
            "SELECT " + SELECT_COLUMNS + " FROM ja_session "
                    + "WHERE tenant_id = ? AND user_id = ? "
                    + "ORDER BY updated_at_ms DESC, tenant_id ASC, user_id ASC, session_id ASC "
                    + "LIMIT ? OFFSET ?";

    private static final String LIST_ALL =
            "SELECT " + SELECT_COLUMNS + " FROM ja_session "
                    + "ORDER BY updated_at_ms DESC, tenant_id ASC, user_id ASC, session_id ASC "
                    + "LIMIT ? OFFSET ?";

    private final JdbcSessionDao sessionDao;

    /** Creates a maintenance DAO reusing {@link JdbcSessionDao} header mapping. */
    public JdbcMaintenanceDao(JdbcSessionDao sessionDao) {
        this.sessionDao = Objects.requireNonNull(sessionDao, "sessionDao");
    }

    /** Lists all sessions within one tenant/user partition using bounded pagination. */
    public List<SessionSnapshot> listSessions(
            Connection connection, String tenantId, String userId, int limit, int offset)
            throws SQLException {
        validatePagination(limit, offset);
        if (limit == 0) {
            return List.of();
        }
        String normalizedTenant = normalize(tenantId, SessionKey.DEFAULT_TENANT);
        String normalizedUser = normalize(userId, SessionKey.DEFAULT_USER);
        List<SessionSnapshot> results = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(LIST_PARTITION)) {
            statement.setString(1, normalizedTenant);
            statement.setString(2, normalizedUser);
            statement.setInt(3, limit);
            statement.setInt(4, offset);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    results.add(sessionDao.mapRow(rows));
                }
            }
        }
        return List.copyOf(results);
    }

    /** Lists all sessions across every tenant/user partition using bounded pagination. */
    public List<SessionSnapshot> listAllSessions(Connection connection, int limit, int offset)
            throws SQLException {
        validatePagination(limit, offset);
        if (limit == 0) {
            return List.of();
        }
        List<SessionSnapshot> results = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(LIST_ALL)) {
            statement.setInt(1, limit);
            statement.setInt(2, offset);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    results.add(sessionDao.mapRow(rows));
                }
            }
        }
        return List.copyOf(results);
    }

    private static void validatePagination(int limit, int offset) {
        if (limit < 0 || offset < 0) {
            throw JaException.invalidArgument("limit and offset cannot be negative");
        }
    }

    private static String normalize(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
