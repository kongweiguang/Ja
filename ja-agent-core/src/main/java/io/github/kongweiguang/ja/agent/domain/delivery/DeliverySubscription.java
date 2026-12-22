/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.delivery;

/**
 * Closeable handle representing one active event-delivery subscription.
 *
 * <p>Closing a subscription detaches the transport sink and releases buffers without cancelling the
 * underlying background run.
 *
 * @author kongweiguang
 */
public interface DeliverySubscription extends AutoCloseable {
    /** Detaches this subscriber cleanly without throwing checked exceptions. */
    @Override
    void close();
}
