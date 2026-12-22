/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.delivery;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Framework-neutral serialized event frame emitted to transport sinks such as SSE or WebSockets.
 *
 * @author kongweiguang
 * @param id optional wire event identifier used for client reconnection tracking
 * @param event required non-blank event type name
 * @param data required serialized event payload
 * @param retryMs optional client reconnect backoff hint in milliseconds, zero to omit
 */
public record WireFrame(String id, String event, String data, long retryMs) {
    /** Validates required frame fields and rejects negative retry hints. */
    public WireFrame {
        if (event == null || event.isBlank()) {
            throw JaException.invalidArgument("event cannot be blank");
        }
        Objects.requireNonNull(data, "data");
        if (retryMs < 0L) {
            throw JaException.invalidArgument("retryMs cannot be negative");
        }
    }

    /** Creates a frame without an event identifier or retry hint. */
    public static WireFrame of(String event, String data) {
        return new WireFrame(null, event, data, 0L);
    }

    /** Creates a frame with an event identifier and no retry hint. */
    public static WireFrame of(String id, String event, String data) {
        return new WireFrame(id, event, data, 0L);
    }
}
