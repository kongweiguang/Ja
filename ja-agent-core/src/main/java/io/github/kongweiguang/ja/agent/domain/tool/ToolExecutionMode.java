/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

/**
 * Controls whether independent calls in one assistant batch may run concurrently.
 *
 * @author kongweiguang
 */
public enum ToolExecutionMode {
    /** Calls may execute on separate virtual threads. */
    PARALLEL,
    /** Calls must execute one at a time in assistant order. */
    SEQUENTIAL
}
