/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.session.ApprovalStoreContractSupport;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;

/**
 * Runs the shared approval and run storage contract matrix against the in-memory store.
 *
 * @author kongweiguang
 */
class InMemoryApprovalStoreContractTest extends ApprovalStoreContractSupport {
    /** Creates a fresh isolated in-memory store for each test method. */
    @Override
    protected SessionStore createStore() {
        return new InMemorySessionStore();
    }
}
