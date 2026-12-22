/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;

/**
 * Verifies {@link StoreContract} end-to-end against {@link InMemoryAgentStore}.
 *
 * @author kongweiguang
 */
final class InMemoryStoreContractTest extends StoreContract {
    /** Creates a fresh isolated in-memory store per contract test method. */
    @Override
    protected AgentStore createStore() {
        return new InMemoryAgentStore();
    }
}
