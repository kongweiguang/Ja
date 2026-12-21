/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Incremental SSE line parser shared by buffered decoding and early-response streaming.
 *
 * @author kongweiguang
 */
final class McpSseParser {
    private static final int MAX_EVENT_CHARS = 1_000_000;

    private final StringBuilder rawEvent = new StringBuilder();
    private final StringBuilder data = new StringBuilder();
    private String eventType = "";
    private boolean hasData;

    /**
     * Consumes one line without its terminator and returns an event only at a blank-line boundary.
     * Raw lines are normalized to LF so both transport strategies expose identical event data.
     */
    Event accept(String line) {
        Objects.requireNonNull(line, "line");
        rawEvent.append(line).append('\n');
        ensureWithinLimit();
        if (line.isEmpty()) {
            return dispatch();
        }
        if (line.startsWith(":")) {
            return null;
        }
        int colon = line.indexOf(':');
        String field = colon < 0 ? line : line.substring(0, colon);
        String value = colon < 0 ? "" : line.substring(colon + 1);
        if (value.startsWith(" ")) {
            value = value.substring(1);
        }
        if ("data".equals(field)) {
            if (hasData) {
                data.append('\n');
            }
            data.append(value);
            hasData = true;
            ensureWithinLimit();
        } else if ("event".equals(field)) {
            eventType = value;
        }
        return null;
    }

    /** Dispatches a final event when a finite stream ends without a trailing blank line. */
    Event finish() {
        return dispatch();
    }

    /** Returns the current complete event and resets all per-event state. */
    private Event dispatch() {
        if (!hasData) {
            reset();
            return null;
        }
        Event event = new Event(rawEvent.toString(), data.toString(), eventType);
        reset();
        return event;
    }

    /** Clears only event-local state; the parser can then accept a subsequent stream event. */
    private void reset() {
        rawEvent.setLength(0);
        data.setLength(0);
        eventType = "";
        hasData = false;
    }

    /** Rejects oversized events before they can grow without bound on a persistent stream. */
    private void ensureWithinLimit() {
        if (rawEvent.length() > MAX_EVENT_CHARS || data.length() > MAX_EVENT_CHARS) {
            throw JaException.protocolError("MCP SSE event exceeds the configured safety limit");
        }
    }

    /** Immutable parsed event; raw retains normalized lines for the buffered response decoder. */
    record Event(String raw, String data, String eventType) {
        /** Rejects incomplete parser output before it reaches protocol code. */
        Event {
            Objects.requireNonNull(raw, "raw");
            Objects.requireNonNull(data, "data");
            Objects.requireNonNull(eventType, "eventType");
        }
    }
}
