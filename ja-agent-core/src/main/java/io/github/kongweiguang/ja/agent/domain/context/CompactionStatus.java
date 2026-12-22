/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

/**
 * Terminal status of one context compaction attempt so usage accounting and observations close
 * consistently across every execution path.
 *
 * @author kongweiguang
 */
public enum CompactionStatus {
    /** A durable compaction boundary was prepared or committed. */
    APPLIED,
    /** No boundary was produced because policy, thresholds, safety rules, or token-gain skipped it. */
    SKIPPED,
    /** Compaction or summarization failed before producing a valid boundary. */
    FAILED,
    /** Compaction was cancelled cooperatively before completion. */
    CANCELLED
}
