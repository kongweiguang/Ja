/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies idempotent schema installation and validation in both supported H2 compatibility modes.
 *
 * @author kongweiguang
 */
class JdbcSessionSchemaTest {
    /** Repeated installation must not duplicate tables, constraints, or indexes. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void installIsIdempotentAndVerifyAcceptsCompleteSchema(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);

        JdbcSessionSchema.install(dataSource);
        JdbcSessionSchema.install(dataSource);

        assertTrue(JdbcSessionSchema.verify(dataSource));
    }

    /** Verification reports an absent schema as a storage failure rather than a false positive. */
    @Test
    void verifyRejectsMissingSchema() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");

        assertThrows(SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));
    }
}
