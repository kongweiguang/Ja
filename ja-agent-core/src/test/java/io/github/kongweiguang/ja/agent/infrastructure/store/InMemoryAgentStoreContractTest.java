/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.session.AgentStore;

/**
 * Runs the shared Ja 1.0 {@link StoreContractTests} suite against {@link InMemorySessionStore}.
 *
 * @author kongweiguang
 */
class InMemoryAgentStoreContractTest extends StoreContractTests {
    /** Returns a fresh isolated in-memory store for each test case. */
    @Override
    protected AgentStore createStore() {
        return new InMemorySessionStore();
    }
}
