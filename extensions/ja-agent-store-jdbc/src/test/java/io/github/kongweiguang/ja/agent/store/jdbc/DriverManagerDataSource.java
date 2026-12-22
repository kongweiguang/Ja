/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Objects;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Lightweight DriverManager-backed test data source; PostgreSQL and MySQL drivers remain test-only.
 *
 * @author kongweiguang
 */
final class DriverManagerDataSource implements DataSource {
    private final String url;
    private final String username;
    private final String password;

    /** Stores credentials without opening a connection until a test operation requests one. */
    DriverManagerDataSource(String url, String username, String password) {
        this.url = Objects.requireNonNull(url, "url");
        this.username = username;
        this.password = password;
    }

    /** Opens one connection using URL-only access when no user was configured. */
    @Override
    public Connection getConnection() throws SQLException {
        return username == null
                ? DriverManager.getConnection(url)
                : DriverManager.getConnection(url, username, password == null ? "" : password);
    }

    /** Opens one explicitly credentialed connection. */
    @Override
    public Connection getConnection(String user, String secret) throws SQLException {
        return DriverManager.getConnection(url, user, secret);
    }

    /** DriverManager owns the process-wide writer; this data source does not replace it. */
    @Override
    public PrintWriter getLogWriter() {
        return DriverManager.getLogWriter();
    }

    /** Forwards the process-wide logging setting to DriverManager. */
    @Override
    public void setLogWriter(PrintWriter out) {
        DriverManager.setLogWriter(out);
    }

    /** Returns DriverManager's current login timeout. */
    @Override
    public int getLoginTimeout() {
        return DriverManager.getLoginTimeout();
    }

    /** Forwards the requested login timeout to DriverManager. */
    @Override
    public void setLoginTimeout(int seconds) {
        DriverManager.setLoginTimeout(seconds);
    }

    /** Exposes the standard logger because this source has no independent logging subsystem. */
    @Override
    public Logger getParentLogger() {
        return Logger.getLogger("java.sql");
    }

    /** Supports only this lightweight adapter's own type for JDBC wrapper access. */
    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Not a wrapper for " + iface.getName());
    }

    /** Reports whether this instance can satisfy the requested wrapper type. */
    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
