/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import java.util.List;
import java.util.Objects;

/**
 * Transport-neutral server-sent event with data lines already joined according to SSE rules.
 *
 * @author kongweiguang
 * @param event optional event type
 * @param data event data, with multiple data lines joined by newline
 * @param id optional Last-Event-ID value
 * @param rawLines retained raw lines when supplied by the transport
 */
public record SseEvent(String event, String data, String id, List<String> rawLines) {
    /** Copies diagnostic lines and normalizes a missing data payload to empty text. */
    public SseEvent {
        data = data == null ? "" : data;
        rawLines = rawLines == null ? List.of() : List.copyOf(rawLines);
    }

    /** Creates an event without id or raw diagnostics. */
    public SseEvent(String event, String data) {
        this(event, data, null, List.of());
    }

    /** Returns whether this event carries the OpenAI-compatible terminal marker. */
    public boolean isDoneMarker() {
        return "[DONE]".equals(data.trim());
    }
}
