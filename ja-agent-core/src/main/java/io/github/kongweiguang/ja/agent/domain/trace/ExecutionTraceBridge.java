/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.trace;

import java.util.Map;

/**
 * Framework-neutral SPI decoupling {@code ja-agent-core} from Micrometer and OpenTelemetry while
 * preserving trace propagation across async hops, suspensions, subtasks, and MCP transports.
 *
 * @author kongweiguang
 */
public interface ExecutionTraceBridge {
    /** Captures the currently active trace context, or {@link TraceContext#empty()} if absent. */
    TraceContext capture();

    /** Activates {@code context} for the current execution scope and returns a restoration handle. */
    TraceScope activate(TraceContext context);

    /** Serializes {@code context} into outbound carrier headers (e.g., W3C trace headers). */
    Map<String, String> injectHeaders(TraceContext context);

    /** Extracts a trace context from inbound carrier headers, or {@link TraceContext#empty()}. */
    TraceContext extractHeaders(Map<String, String> headers);

    /** Returns a shared zero-overhead no-op bridge for environments without tracing installed. */
    static ExecutionTraceBridge noop() {
        return NoopExecutionTraceBridge.INSTANCE;
    }
}
