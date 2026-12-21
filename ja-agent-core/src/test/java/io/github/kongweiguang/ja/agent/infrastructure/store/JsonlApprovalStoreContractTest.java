/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.session.ApprovalStoreContractSupport;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the shared approval and run storage contract matrix against the JSONL store.
 *
 * @author kongweiguang
 */
class JsonlApprovalStoreContractTest extends ApprovalStoreContractSupport {
    @TempDir
    Path directory;

    /** Creates a fresh isolated JSONL store for each test method. */
    @Override
    protected SessionStore createStore() {
        return new JsonlSessionStore(directory.resolve("store"));
    }
}
