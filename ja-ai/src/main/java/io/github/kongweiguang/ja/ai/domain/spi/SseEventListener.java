/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

/**
 * Callback port for decoded SSE events.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface SseEventListener {
    /** Handles one decoded event; runtime failures cancel the stream and propagate to the caller. */
    void onEvent(SseEvent event);
}
