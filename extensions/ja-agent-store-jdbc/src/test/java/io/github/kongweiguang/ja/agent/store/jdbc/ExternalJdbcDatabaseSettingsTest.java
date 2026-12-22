/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Verifies the external JDBC integration test's destructive-reset opt-in. */
class ExternalJdbcDatabaseSettingsTest {
    /** A missing opt-in must keep schema reset disabled and explain how to enable it. */
    @Test
    void refusesResetByDefault() {
        ExternalJdbcDatabaseSettings settings = new ExternalJdbcDatabaseSettings(
                "jdbc:postgresql://localhost/ja_test", "ja", "ja_password", "POSTGRESQL");

        assertFalse(settings.allowReset());
        IllegalStateException error = assertThrows(
                IllegalStateException.class, settings::requireResetAllowed);
        assertEquals(
                "Refusing destructive schema reset without -Dja.jdbc.it.allowReset=true "
                        + "on a disposable test database",
                error.getMessage());
    }

    /** An explicit opt-in permits reset for the caller's disposable test database. */
    @Test
    void permitsResetAfterExplicitOptIn() {
        ExternalJdbcDatabaseSettings settings = new ExternalJdbcDatabaseSettings(
                "jdbc:postgresql://localhost/ja_test", "ja", "ja_password", "POSTGRESQL", true);

        assertTrue(settings.allowReset());
        assertDoesNotThrow(settings::requireResetAllowed);
    }
}
