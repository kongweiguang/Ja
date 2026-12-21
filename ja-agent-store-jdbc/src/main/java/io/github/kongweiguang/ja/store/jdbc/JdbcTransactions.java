/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Small JDBC transaction boundary which preserves the borrowed connection's original auto-commit mode.
 *
 * @author kongweiguang
 */
final class JdbcTransactions {
    private JdbcTransactions() {
    }

    /** Runs one unit of work with rollback, suppressed cleanup failures, and consistent exception translation. */
    static <T> T execute(DataSource dataSource, String action, Work<T> work) {
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(work, "work");
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            Throwable failure = null;
            try {
                connection.setAutoCommit(false);
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException error) {
                failure = error;
                rollback(connection, error);
                throw error;
            } catch (RuntimeException | Error error) {
                failure = error;
                rollback(connection, error);
                throw error;
            } finally {
                try {
                    connection.setAutoCommit(originalAutoCommit);
                } catch (SQLException restoreError) {
                    if (failure == null) {
                        throw restoreError;
                    }
                    failure.addSuppressed(restoreError);
                }
            }
        } catch (SQLException error) {
            SessionStorageException wrapped = storage(action, error);
            for (Throwable suppressed : error.getSuppressed()) {
                wrapped.addSuppressed(suppressed);
            }
            throw wrapped;
        }
    }

    /** Wraps a SQL failure without losing its driver-specific diagnostic chain. */
    static SessionStorageException storage(String action, SQLException cause) {
        return new SessionStorageException("JDBC session store failed to " + action, cause);
    }

    /** Recognizes unique-key violations across H2, PostgreSQL, MySQL, and MariaDB driver chains. */
    static boolean isDuplicateKey(Throwable error) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return isDuplicateKey(error, visited);
    }

    /** Walks causes and SQLException next-exceptions while guarding against driver cycles. */
    private static boolean isDuplicateKey(Throwable error, Set<Throwable> visited) {
        if (error == null || !visited.add(error)) {
            return false;
        }
        if (error instanceof SQLException sqlError) {
            String state = sqlError.getSQLState();
            int vendorCode = sqlError.getErrorCode();
            if ("23505".equals(state) || vendorCode == 23505
                    || vendorCode == 1062 || vendorCode == 1022 || vendorCode == 1569) {
                return true;
            }
            if ("23000".equals(state) && containsDuplicateWords(sqlError.getMessage())) {
                return true;
            }
            SQLException next = sqlError.getNextException();
            if (next != null && next != sqlError && isDuplicateKey(next, visited)) {
                return true;
            }
        }
        return isDuplicateKey(error.getCause(), visited);
    }

    /** Checks the portable duplicate-word fallback used by drivers with a generic integrity SQL state. */
    private static boolean containsDuplicateWords(String message) {
        if (message == null) {
            return false;
        }
        String normalized = message.toLowerCase(java.util.Locale.ROOT);
        return normalized.contains("duplicate") || normalized.contains("already exists")
                || normalized.contains("unique constraint") || normalized.contains("primary key");
    }

    /** Rolls back without replacing the application failure, retaining cleanup failure as suppressed. */
    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackError) {
            failure.addSuppressed(rollbackError);
        }
    }

    /** SQL callback which permits driver exceptions to reach the transaction boundary. */
    @FunctionalInterface
    interface Work<T> {
        /** Executes statements on the transaction-owned connection. */
        T run(Connection connection) throws SQLException;
    }
}
