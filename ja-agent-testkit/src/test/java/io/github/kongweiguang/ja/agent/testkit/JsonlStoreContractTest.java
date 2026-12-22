/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies {@link StoreContract} end-to-end against {@link JsonlAgentStore}.
 *
 * @author kongweiguang
 */
final class JsonlStoreContractTest extends StoreContract {
    @TempDir
    Path tempDirectory;

    /** Creates a fresh isolated directory-backed JSONL store per contract test method. */
    @Override
    protected AgentStore createStore() {
        return new JsonlAgentStore(tempDirectory.resolve("store"));
    }
}
