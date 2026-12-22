/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import java.util.Locale;

/**
 * External database settings read from Maven properties first and the documented environment vars
 * second, keeping the integration test runnable both from Maven and directly in local tooling.
 *
 * @author kongweiguang
 */
record ExternalJdbcDatabaseSettings(
        String url, String username, String password, String dialect, boolean allowReset) {
    /** Defaults destructive integration-test setup to disabled. */
    ExternalJdbcDatabaseSettings(String url, String username, String password, String dialect) {
        this(url, username, password, dialect, false);
    }

    /** Resolves one property/environment pair without treating blank configuration as a value. */
    private static String setting(String property, String environment) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            value = System.getenv(environment);
        }
        return value == null || value.isBlank() ? null : value;
    }

    /** Loads the connection settings shared by local runs and GitHub Actions. */
    static ExternalJdbcDatabaseSettings read() {
        return new ExternalJdbcDatabaseSettings(
                setting("ja.jdbc.it.url", "JA_JDBC_IT_URL"),
                setting("ja.jdbc.it.username", "JA_JDBC_IT_USERNAME"),
                setting("ja.jdbc.it.password", "JA_JDBC_IT_PASSWORD"),
                setting("ja.jdbc.it.dialect", "JA_JDBC_IT_DIALECT"),
                Boolean.parseBoolean(setting("ja.jdbc.it.allowReset", "JA_JDBC_IT_ALLOW_RESET")));
    }

    /** Returns whether an external database URL was configured. */
    boolean isConfigured() {
        return url != null && !url.isBlank();
    }

    /** Resolves the optional expected dialect before a configured database can be reset. */
    JdbcDialect expectedDialect() {
        return dialect == null ? null : JdbcDialect.valueOf(dialect.trim().toUpperCase(Locale.ROOT));
    }

    /** Refuses schema destruction unless the caller explicitly opted in for a disposable database. */
    void requireResetAllowed() {
        if (!allowReset) {
            throw new IllegalStateException(
                    "Refusing destructive schema reset without -Dja.jdbc.it.allowReset=true "
                            + "on a disposable test database");
        }
    }
}
