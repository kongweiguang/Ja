/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.session.AgentStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the shared Ja 1.0 {@link StoreContractTests} suite against {@link JsonlSessionStore}.
 *
 * @author kongweiguang
 */
class JsonlAgentStoreContractTest extends StoreContractTests {
    @TempDir
    Path tempDirectory;

    /** Returns a fresh directory-backed JSONL store for each test case. */
    @Override
    protected AgentStore createStore() {
        return new JsonlSessionStore(tempDirectory.resolve("store"));
    }
}
