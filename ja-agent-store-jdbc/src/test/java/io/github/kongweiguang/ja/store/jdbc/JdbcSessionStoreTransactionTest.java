/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies the transaction boundary independently of the domain contract tests.
 *
 * @author kongweiguang
 */
class JdbcSessionStoreTransactionTest {
    /** Restores auto-commit, rolls back validation failures, and retains rollback failure as suppressed. */
    @Test
    void transactionRestoresConnectionAndPreservesCleanupFailures() {
        JdbcDataSource h2 = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(h2);
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        AtomicBoolean failRollback = new AtomicBoolean();
        AtomicReference<Boolean> lastAutoCommit = new AtomicReference<>();
        DataSource dataSource = trackingDataSource(
                h2, commits, rollbacks, closes, failRollback, lastAutoCommit);
        JdbcSessionStore store = new JdbcSessionStore(dataSource);
        SessionKey key = SessionKey.of("s");
        store.createSession(key, "title", Map.of());

        assertEquals(1, commits.get());
        assertEquals(Boolean.TRUE, lastAutoCommit.get());
        int commitsBeforeFailure = commits.get();
        assertThrows(
                JaException.class,
                () -> store.appendEntries(
                        key,
                        0,
                        null,
                        List.of(JdbcTestSupport.entry("s", "bad", "missing-parent", 1))));
        assertEquals(commitsBeforeFailure, commits.get());
        assertEquals(1, rollbacks.get());
        assertEquals(Boolean.TRUE, lastAutoCommit.get());

        failRollback.set(true);
        JaException failure = assertThrows(
                JaException.class,
                () -> store.appendEntries(
                        key,
                        0,
                        null,
                        List.of(JdbcTestSupport.entry("s", "bad-2", "missing-parent", 1))));
        assertTrue(java.util.Arrays.stream(failure.getSuppressed())
                .anyMatch(error -> error instanceof SQLException
                        && error.getMessage().contains("forced rollback")));
        assertEquals(Boolean.TRUE, lastAutoCommit.get());
        assertTrue(closes.get() >= 3);
    }

    /** Wraps only borrowed connections, leaving the real H2 data source and its pool lifecycle untouched. */
    private static DataSource trackingDataSource(
            JdbcDataSource delegate,
            AtomicInteger commits,
            AtomicInteger rollbacks,
            AtomicInteger closes,
            AtomicBoolean failRollback,
            AtomicReference<Boolean> lastAutoCommit) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcSessionStoreTransactionTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getConnection")
                            && (arguments == null || arguments.length == 0)) {
                        Connection connection = delegate.getConnection();
                        return trackingConnection(
                                connection, commits, rollbacks, closes, failRollback, lastAutoCommit);
                    }
                    return invoke(delegate, method, arguments);
                });
    }

    /** Records transaction calls while delegating all actual JDBC work to H2. */
    private static Connection trackingConnection(
            Connection delegate,
            AtomicInteger commits,
            AtomicInteger rollbacks,
            AtomicInteger closes,
            AtomicBoolean failRollback,
            AtomicReference<Boolean> lastAutoCommit) {
        return (Connection) Proxy.newProxyInstance(
                JdbcSessionStoreTransactionTest.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, arguments) -> {
                    switch (method.getName()) {
                        case "setAutoCommit" -> lastAutoCommit.set((Boolean) arguments[0]);
                        case "commit" -> commits.incrementAndGet();
                        case "rollback" -> {
                            rollbacks.incrementAndGet();
                            if (failRollback.get()) {
                                throw new SQLException("forced rollback failure");
                            }
                        }
                        case "close" -> closes.incrementAndGet();
                        default -> {
                            // All other methods are delegated below.
                        }
                    }
                    return invoke(delegate, method, arguments);
                });
    }

    /** Unwraps reflection failures so the JDBC proxy preserves the original exception type. */
    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }
}
