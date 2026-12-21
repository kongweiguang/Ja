/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies bounded idempotent-run caching and shared operation-key validation boundaries.
 *
 * @author kongweiguang
 */
class OperationCacheAndValidationTest {
    private static final int RUN_COUNT = 70;

    /** Keeps terminal run caches bounded and retries evicted keys through persisted restoration. */
    @Test
    void terminalRunCacheIsBoundedAndEvictedOperationRestoresWithoutReexecution() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider();
        for (int index = 0; index < RUN_COUNT; index++) {
            provider.enqueueText("reply-" + index);
        }
        AtomicInteger requests = new AtomicInteger();
        AgentMiddleware counter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.incrementAndGet();
                return request;
            }
        };
        List<String> runIds = new ArrayList<>();
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).middleware(counter).build()) {
            AgentSession session = runtime.openSession();
            for (int index = 0; index < RUN_COUNT; index++) {
                AgentResult result = AgentTestSupport.await(
                        session.prompt(UserMessage.text("message-" + index), "operation-" + index));
                assertEquals(RunState.COMPLETED, result.state());
                runIds.add(result.runId());
            }

            assertEquals(RUN_COUNT, requests.get());
            assertTrue(cacheSize(session, "runsById") <= 64, "terminal run cache must stay bounded");
            assertTrue(
                    cacheSize(session, "operationKeysByRunId") <= 64,
                    "operation-key cache must stay bounded");

            AgentRun retried = session.prompt(UserMessage.text("message-0"), "operation-0");
            assertInstanceOf(RestoredAgentRun.class, retried);
            assertEquals(runIds.getFirst(), retried.runId());
            AgentResult restored = AgentTestSupport.await(retried);
            assertEquals(RunState.COMPLETED, restored.state());
            assertEquals(runIds.getFirst(), restored.runId());
            assertEquals(RUN_COUNT, requests.get(), "evicted retry must not re-execute the provider");
            assertEquals(RUN_COUNT * 2, session.tree().allEntries().size());
        }
    }

    /** Rejects blank, reserved-prefix, and overlong operation keys consistently in both store write paths. */
    @Test
    void recordRunOperationAndAtomicAppendShareOperationKeyValidation(@TempDir Path directory) {
        SessionKey key = SessionKey.of("validation");
        List<SessionStore> stores = List.of(new InMemorySessionStore(), new JsonlSessionStore(directory));
        for (var store : stores) {
            store.createSession(key, "title", Map.of());
            String overlongKey = "k".repeat(OperationKeys.MAX_OPERATION_KEY_LENGTH + 1);
            String reservedKey = OperationKeys.COMPLETED_PREFIX + "operation";
            for (String invalidKey : new String[] {null, "", "   ", reservedKey, overlongKey}) {
                assertThrows(
                        JaException.class,
                        () -> store.recordRunOperation(key, invalidKey, "run-1"));
                assertThrows(
                        JaException.class,
                        () -> store.appendEntriesWithOperation(key, 0, null, List.of(), invalidKey, "run-1"));
            }
            for (String invalidRunId : new String[] {null, "", "  ", "r".repeat(129)}) {
                assertThrows(
                        JaException.class,
                        () -> store.recordRunOperation(key, "operation", invalidRunId));
                assertThrows(
                        JaException.class,
                        () -> store.appendEntriesWithOperation(
                                key, 0, null, List.of(), "operation", invalidRunId));
            }
        }
    }

    /** Reads a package-private bounded map through reflection to assert its retained entry count. */
    private static int cacheSize(AgentSession session, String fieldName) throws Exception {
        Field field = AgentSession.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(session)).size();
    }
}
