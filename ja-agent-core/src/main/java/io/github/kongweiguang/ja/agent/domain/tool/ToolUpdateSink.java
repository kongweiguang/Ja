/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

/**
 * Callback port for progressive tool output while the call is still running.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ToolUpdateSink {
    /** Publishes one immutable partial result. */
    void onUpdate(ToolResult partialResult);

    /** Returns a sink which deliberately discards updates. */
    static ToolUpdateSink noop() {
        return partialResult -> {
            // No observer is registered.
        };
    }
}
