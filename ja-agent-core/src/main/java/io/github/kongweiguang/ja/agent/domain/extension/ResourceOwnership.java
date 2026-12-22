/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.extension;

/**
 * Ownership semantics governing whether {@code AgentRuntime} closes an extension on shutdown.
 *
 * @author kongweiguang
 */
public enum ResourceOwnership {
    /** Created or exclusively owned by the runtime; closed when the runtime shuts down. */
    OWNED,
    /** Supplied and managed externally by the host; left open when the runtime shuts down. */
    BORROWED
}
