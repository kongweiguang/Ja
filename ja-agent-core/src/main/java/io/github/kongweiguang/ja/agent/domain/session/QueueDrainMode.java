/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

/**
 * Controls how many pending messages one queue poll removes.
 *
 * @author kongweiguang
 */
public enum QueueDrainMode {
    /** Remove and return all currently pending messages. */
    ALL,
    /** Remove and return at most the oldest message. */
    ONE_AT_A_TIME
}
