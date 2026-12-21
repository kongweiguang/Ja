/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Explicit per-call identity and attributes; no session state is hidden in thread-local storage.
 *
 * @author kongweiguang
 * @param sessionKey owning session identity including tenant and user partitions
 * @param runId owning run identity
 * @param turnId owning turn identity
 * @param toolCallId provider tool-call identity
 * @param toolName declared tool name
 * @param attributes immutable extension attributes
 */
public record ToolCallContext(
        SessionKey sessionKey,
        String runId,
        String turnId,
        String toolCallId,
        String toolName,
        Map<String, Object> attributes) {
    /** Takes an immutable attribute snapshot and rejects missing correlation identities. */
    public ToolCallContext {
        Objects.requireNonNull(sessionKey, "sessionKey");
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
            SessionKey sessionKey, String runId, String turnId, String toolCallId, String toolName) {
        this(sessionKey, runId, turnId, toolCallId, toolName, Map.of());
    }

    /** Creates a default-partition context without extension attributes for legacy callers. */
    public ToolCallContext(String sessionId, String runId, String turnId, String toolCallId, String toolName) {
        this(SessionKey.of(sessionId), runId, turnId, toolCallId, toolName, Map.of());
    }

    /** Creates a default-partition context with extension attributes for legacy callers. */
    public ToolCallContext(
            String sessionId,
            String runId,
            String turnId,
            String toolCallId,
            String toolName,
            Map<String, Object> attributes) {
        this(SessionKey.of(sessionId), runId, turnId, toolCallId, toolName, attributes);
    }

    /** Returns the raw session identity for callers written before partition-aware keys existed. */
    public String sessionId() {
        return sessionKey.sessionId();
    }
}
