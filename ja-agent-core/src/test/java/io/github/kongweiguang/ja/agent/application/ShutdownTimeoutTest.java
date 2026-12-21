/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies runtime and session closure enforce finite shutdown deadlines even against uncooperative work.
 *
 * @author kongweiguang
 */
class ShutdownTimeoutTest {
    /** Verifies runtime.close returns near the configured deadline when a run ignores interruption. */
    @Test
    void runtimeCloseRespectsConfiguredTimeoutWhenRunIgnoresCancellation() throws Exception {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseRequest = new CountDownLatch(1);
        AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider().enqueueText("late"))
                .middleware(blockingMiddleware(requestStarted, releaseRequest))
                .shutdownTimeout(Duration.ofMillis(300))
                .build();
        AgentRun run = null;
        try {
            AgentSession session = runtime.openSession();
            run = session.prompt("start-slow");
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS));

            long started = System.nanoTime();
            runtime.close();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertTrue(elapsedMillis >= 200, "close returned before the bounded deadline: " + elapsedMillis);
            assertTrue(elapsedMillis < 1_500, "close exceeded the bounded deadline: " + elapsedMillis);
            assertThrows(JaException.class, () -> runtime.openSession());
        } finally {
            releaseRequest.countDown();
            runtime.close();
        }
        if (run != null) {
            AgentResult result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, result.state());
        }
    }

    /** Verifies AgentSession.close(Duration) also waits at most its concrete timeout. */
    @Test
    void sessionCloseWithExplicitTimeoutReturnsDeterministically() throws Exception {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseRequest = new CountDownLatch(1);
        AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider().enqueueText("late"))
                .middleware(blockingMiddleware(requestStarted, releaseRequest))
                .shutdownTimeout(Duration.ofSeconds(5))
                .build();
        AgentRun run = null;
        try {
            AgentSession session = runtime.openSession();
            run = session.prompt("start-slow");
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS));

            long started = System.nanoTime();
            session.close(Duration.ofMillis(200));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertTrue(elapsedMillis >= 150, "session close returned before timeout: " + elapsedMillis);
            assertTrue(elapsedMillis < 1_500, "session close exceeded timeout: " + elapsedMillis);
            assertThrows(JaException.class, () -> session.prompt("after-close"));
        } finally {
            releaseRequest.countDown();
            runtime.close();
        }
        if (run != null) {
            AgentResult result = run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, result.state());
        }
    }

    /** Verifies the default shutdown deadline and negative-duration validation. */
    @Test
    void shutdownTimeoutDefaultsToFiveSecondsAndRejectsNegativeValues() {
        AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider()).build();
        try {
            assertEquals(Duration.ofSeconds(5), runtime.shutdownTimeout());
        } finally {
            runtime.close();
        }
        assertThrows(
                JaException.class,
                () -> AgentTestSupport.runtime(new ScriptedMockProvider())
                        .shutdownTimeout(Duration.ofMillis(-1)));
    }

    /** Blocks request preparation while deliberately ignoring interruption to simulate uncooperative work. */
    private static AgentMiddleware blockingMiddleware(
            CountDownLatch requestStarted, CountDownLatch releaseRequest) {
        return new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requestStarted.countDown();
                while (true) {
                    try {
                        releaseRequest.await();
                        return request;
                    } catch (InterruptedException ignored) {
                        // Ignore interruption so only the shutdown deadline bounds close().
                    }
                }
            }
        };
    }
}
