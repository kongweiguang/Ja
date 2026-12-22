/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RecordingTool} covering flags, replay policy, fault injection, cancellation
 * telemetry, and reset.
 *
 * @author kongweiguang
 */
final class RecordingToolTest {
    /** Verifies per-invocation fault injection fails only the targeted call and records all attempts. */
    @Test
    void supportsFlagsReplayPolicyAndPerInvocationFaultInjection() throws Exception {
        ManualClock clock = ManualClock.atDefaultEpoch();
        RecordingTool tool = RecordingTool.builder("transfer")
                .clock(clock)
                .readOnly(false)
                .requiresApproval(true)
                .replayPolicy(ReplayPolicy.SAFE)
                .concurrencySafe(false)
                .returnsText("ok")
                .failOnCall(0, () -> new IllegalStateException("transient failure"))
                .build();

        Assertions.assertTrue(tool.flags().requiresApproval());
        Assertions.assertFalse(tool.flags().readOnly());
        Assertions.assertFalse(tool.flags().concurrencySafe());
        Assertions.assertEquals(ReplayPolicy.SAFE, tool.flags().replayPolicy());

        ToolCallContext ctx = context("call-1", "exec-1");
        ExecutionException firstError = Assertions.assertThrows(
                ExecutionException.class,
                () -> tool.execute(ctx, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                        .toCompletableFuture()
                        .get(5L, TimeUnit.SECONDS));
        Assertions.assertInstanceOf(IllegalStateException.class, firstError.getCause());

        clock.advance(Duration.ofSeconds(5L));
        ToolResult second = tool.execute(
                        ctx,
                        JsonObject.builder().put("amount", 10L).build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get(5L, TimeUnit.SECONDS);
        Assertions.assertEquals("ok", second.text());
        Assertions.assertEquals(2, tool.invocationCount());
        Assertions.assertEquals(ManualClock.DEFAULT_INITIAL, tool.invocations().get(0).startedAt());
        Assertions.assertEquals(
                ManualClock.DEFAULT_INITIAL.plusSeconds(5L), tool.invocations().get(1).startedAt());
        Assertions.assertEquals(10, tool.lastInvocation().arguments().getInt("amount"));

        tool.reset();
        Assertions.assertEquals(0, tool.invocationCount());
    }

    /** Verifies delay observes mid-flight cancellation and flags the recorded invocation. */
    @Test
    void delayRespondsToCancellationAndRecordsCancelledFlag() throws Exception {
        RecordingTool tool = RecordingTool.builder("slow_tool")
                .delay(Duration.ofSeconds(5L))
                .returnsText("done")
                .build();
        try (CancellationTokenSource cts = new CancellationTokenSource()) {
            CompletableFuture<ToolResult> future = CompletableFuture.supplyAsync(() ->
                    tool.execute(
                                    context("call-cancel", "exec-cancel"),
                                    JsonObject.empty(),
                                    cts,
                                    ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .join());
            Thread.sleep(50L);
            cts.cancel("stop now");

            ExecutionException error = Assertions.assertThrows(
                    ExecutionException.class, () -> future.get(2L, TimeUnit.SECONDS));
            Throwable cause = error.getCause();
            if (cause instanceof java.util.concurrent.CompletionException wrapped && wrapped.getCause() != null) {
                cause = wrapped.getCause();
            }
            Assertions.assertInstanceOf(JaException.class, cause);
            Assertions.assertEquals(JaErrorCode.CANCELLED, ((JaException) cause).errorCode());
            Assertions.assertTrue(tool.lastInvocation().cancelled());
        }
    }

    /** Builds a deterministic call context matching tenant/run identity invariants. */
    private static ToolCallContext context(String callId, String executionKey) {
        SessionKey sessionKey = SessionKey.of("s-tool");
        return new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "r-tool"),
                callId,
                executionKey,
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
    }
}
