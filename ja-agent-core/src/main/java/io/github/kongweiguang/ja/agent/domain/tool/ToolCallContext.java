/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Explicit per-call identity and attributes; no session state is hidden in thread-local storage.
 *
 * @author kongweiguang
 * @param sessionId owning session identity
 * @param runId owning run identity
 * @param turnId owning turn identity
 * @param toolCallId provider tool-call identity
 * @param toolName declared tool name
 * @param attributes immutable extension attributes
 */
public record ToolCallContext(
        String sessionId,
        String runId,
        String turnId,
        String toolCallId,
        String toolName,
        Map<String, Object> attributes) {
    /** Takes an immutable attribute snapshot and rejects missing correlation identities. */
    public ToolCallContext {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(toolCallId, "toolCallId");
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(attributes, "attributes");
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        attributes.forEach((key, value) -> copy.put(
                Objects.requireNonNull(key, "attribute name"), Objects.requireNonNull(value, "attribute value")));
        attributes = Collections.unmodifiableMap(copy);
    }

    /** Creates a context without extension attributes. */
    public ToolCallContext(
            String sessionId, String runId, String turnId, String toolCallId, String toolName) {
        this(sessionId, runId, turnId, toolCallId, toolName, Map.of());
    }
}
