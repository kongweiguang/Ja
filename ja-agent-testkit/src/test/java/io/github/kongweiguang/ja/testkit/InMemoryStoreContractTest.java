/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.agent.domain.session.AgentStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;

/**
 * Verifies {@link StoreContract} end-to-end against {@link InMemorySessionStore}.
 *
 * @author kongweiguang
 */
final class InMemoryStoreContractTest extends StoreContract {
    /** Creates a fresh isolated in-memory store per contract test method. */
    @Override
    protected AgentStore createStore() {
        return new InMemorySessionStore();
    }
}
