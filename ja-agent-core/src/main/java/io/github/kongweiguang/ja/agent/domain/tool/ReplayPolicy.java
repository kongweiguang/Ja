/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

/**
 * Defines whether a completed tool call may be replayed without repeating side effects.
 *
 * @author kongweiguang
 */
public enum ReplayPolicy {
    /** Never replay automatically because the operation may have side effects. */
    NEVER,
    /** Replay is safe because the operation is idempotent or read-only. */
    SAFE
}
