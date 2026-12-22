/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.Objects;

/**
 * Explicit per-call identity, cancellation, and progressive-update context passed to every tool.
 *
 * <p>All correlation state travels explicitly on this value rather than thread-local storage so
 * virtual-thread fan-out, retries, and crash recovery stay tenant-isolated and deterministic.
 *
 * @author kongweiguang
 * @param sessionKey owning session identity including tenant and user partitions
 * @param runKey owning run identity; its session key must match {@code sessionKey}
 * @param toolCallId provider-assigned tool-call identity
 * @param executionKey stable business idempotency key preserved across safe replays
 * @param attempt zero-based execution attempt counter
 * @param cancellation cooperative cancellation token scoped to this invocation
 * @param updateSink sink receiving progressive partial results during execution
 */
public record ToolCallContext(
        SessionKey sessionKey,
        RunKey runKey,
        String toolCallId,
        String executionKey,
        int attempt,
        CancellationToken cancellation,
        ToolUpdateSink updateSink) {
    /**
     * Validates partition consistency, correlation identifiers, and attempt bounds while
     * defaulting optional collaboration ports to safe no-op singletons.
     */
    public ToolCallContext {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(runKey, "runKey");
        if (!sessionKey.equals(runKey.sessionKey())) {
            throw JaException.invalidArgument("runKey.sessionKey must match sessionKey");
        }
        if (toolCallId == null || toolCallId.isBlank()) {
            throw JaException.invalidArgument("toolCallId cannot be blank");
        }
        if (executionKey == null || executionKey.isBlank()) {
            throw JaException.invalidArgument("executionKey cannot be blank");
        }
        if (attempt < 0) {
            throw JaException.invalidArgument("attempt cannot be negative");
        }
        cancellation = cancellation == null ? CancellationToken.none() : cancellation;
        updateSink = updateSink == null ? ToolUpdateSink.noop() : updateSink;
    }

    /** Returns the raw session identifier from {@link #sessionKey()}. */
    public String sessionId() {
        return sessionKey.sessionId();
    }

    /** Returns the raw run identifier from {@link #runKey()}. */
    public String runId() {
        return runKey.runId();
    }

    /** Emits a non-null partial tool result through {@link #updateSink()}. */
    public void onUpdate(ToolResult partialResult) {
        Objects.requireNonNull(partialResult, "partialResult");
        updateSink.onUpdate(partialResult);
    }
}
