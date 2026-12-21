/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

/**
 * Normalized reason for an assistant response terminating.
 *
 * @author kongweiguang
 */
public enum StopReason {
    STOP,
    LENGTH,
    TOOL_USE,
    ERROR,
    ABORTED
}
