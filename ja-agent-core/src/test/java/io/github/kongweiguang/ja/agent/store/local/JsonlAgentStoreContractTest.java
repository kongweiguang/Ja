/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.local;

import io.github.kongweiguang.ja.agent.store.AgentStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the shared Ja 1.0 {@link StoreContractTests} suite against {@link JsonlAgentStore}.
 *
 * @author kongweiguang
 */
class JsonlAgentStoreContractTest extends StoreContractTests {
    @TempDir
    Path tempDirectory;

    /** Returns a fresh directory-backed JSONL store for each test case. */
    @Override
    protected AgentStore createStore() {
        return new JsonlAgentStore(tempDirectory.resolve("store"));
    }
}
