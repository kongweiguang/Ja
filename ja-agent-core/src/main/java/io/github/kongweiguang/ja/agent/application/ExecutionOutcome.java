/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

/**
 * Explicit outcome of one execution segment before terminal publication.
 *
 * <p>A suspended segment has committed its durable approval checkpoint and released the session
 * execution slot; it must exit without publishing a terminal result or event.
 *
 * @author kongweiguang
 */
enum ExecutionOutcome {
    /** The segment either reached a natural stop or completed its structured run. */
    COMPLETED,
    /** The segment froze an approval-requiring tool batch and exited while remaining resumable. */
    SUSPENDED
}
