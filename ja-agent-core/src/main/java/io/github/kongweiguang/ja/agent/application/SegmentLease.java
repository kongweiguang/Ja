/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

/**
 * Closeable run-segment heartbeat whose cleanup is local and therefore has no checked failure.
 *
 * <p>This narrower contract keeps lease cleanup from forcing broad {@code catch (Exception)}
 * blocks around agent execution, while runtime failures still propagate to the existing outcome
 * handling path.
 *
 * @author kongweiguang
 */
@FunctionalInterface
interface SegmentLease extends AutoCloseable {
    /** Stops the heartbeat and unregisters it from the owning run. */
    @Override
    void close();
}
