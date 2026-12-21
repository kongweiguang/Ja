/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import org.h2.jdbcx.JdbcDataSource;

/**
 * Runs the complete shared approval-store contract matrix against H2 in default mode.
 *
 * @author kongweiguang
 */
class JdbcApprovalStoreContractTest extends JdbcApprovalContractSupport {
    /** Creates a fresh isolated H2 default-mode store for every contract test. */
    @Override
    protected SessionStore createStore() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcSessionSchema.install(dataSource);
        return new JdbcSessionStore(dataSource);
    }
}
