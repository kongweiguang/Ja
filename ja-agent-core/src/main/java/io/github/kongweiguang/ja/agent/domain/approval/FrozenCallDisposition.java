/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

/**
 * Preflight disposition of one call inside a frozen tool batch.
 *
 * @author kongweiguang
 */
public enum FrozenCallDisposition {
    /** Allowed to execute immediately after the complete batch is claimed. */
    ALLOW,
    /** Suspended until the referenced approval request receives a terminal decision. */
    REQUIRE_APPROVAL,
    /** Rejected during preflight and converted into an explicit immediate error result. */
    IMMEDIATE_ERROR
}
