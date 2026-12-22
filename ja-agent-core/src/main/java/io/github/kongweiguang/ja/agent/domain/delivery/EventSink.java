/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.delivery;

import java.io.IOException;

/**
 * Thin transport adapter implemented by Spring MVC, Solon, or custom streaming hosts.
 *
 * @author kongweiguang
 */
public interface EventSink {
    /** Writes one serialized wire frame to the underlying transport. */
    void send(WireFrame frame) throws IOException;

    /** Completes the stream cleanly once delivery has reached a terminal point. */
    void complete();

    /** Terminates the stream with the supplied error. */
    void fail(Throwable error);
}
