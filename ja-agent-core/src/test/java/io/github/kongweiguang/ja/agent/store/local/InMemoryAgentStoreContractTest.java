/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.local;

import io.github.kongweiguang.ja.agent.store.AgentStore;

/**
 * Runs the shared Ja 1.0 {@link StoreContractTests} suite against {@link InMemoryAgentStore}.
 *
 * @author kongweiguang
 */
class InMemoryAgentStoreContractTest extends StoreContractTests {
    /** Returns a fresh isolated in-memory store for each test case. */
    @Override
    protected AgentStore createStore() {
        return new InMemoryAgentStore();
    }
}
