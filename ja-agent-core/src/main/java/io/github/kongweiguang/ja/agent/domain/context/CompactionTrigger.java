/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

/**
 * Reason why a context compaction attempt was initiated.
 *
 * @author kongweiguang
 */
public enum CompactionTrigger {
    /** Explicitly requested by a caller outside automatic threshold checks. */
    MANUAL,
    /** Initiated proactively because projected input crossed the policy trigger. */
    THRESHOLD,
    /** Initiated reactively after a provider reported context-length overflow. */
    OVERFLOW
}
