/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.trace;

import java.util.Map;
import java.util.Objects;

/**
 * Framework-neutral carrier for W3C Trace Context headers and propagation attributes across
 * virtual threads, approvals, subtasks, and outbound MCP calls.
 *
 * @author kongweiguang
 * @param traceparent optional W3C {@code traceparent} header value; may be {@code null}
 * @param tracestate optional W3C {@code tracestate} header value; may be {@code null}
 * @param attributes immutable propagation attributes (never {@code null})
 */
public record TraceContext(
        String traceparent,
        String tracestate,
        Map<String, String> attributes) {
    private static final TraceContext EMPTY = new TraceContext(null, null, Map.of());

    /**
     * Makes a defensive immutable copy of {@code attributes} so trace carriers can be safely passed
     * across virtual threads and persisted suspension boundaries without aliasing.
     */
    public TraceContext {
        Objects.requireNonNull(attributes, "attributes");
        attributes = Map.copyOf(attributes);
    }

    /** Returns the shared empty trace context singleton. */
    public static TraceContext empty() {
        return EMPTY;
    }

    /** Returns {@code true} when neither W3C trace headers nor propagation attributes are present. */
    public boolean isEmpty() {
        return (traceparent == null || traceparent.isBlank())
                && (tracestate == null || tracestate.isBlank())
                && attributes.isEmpty();
    }
}
