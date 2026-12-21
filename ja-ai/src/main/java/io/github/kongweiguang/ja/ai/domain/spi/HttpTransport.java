/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;

/**
 * HTTP and SSE port isolating protocol adapters from OkHttp or any future transport.
 *
 * @author kongweiguang
 */
public interface HttpTransport {
    /** Executes one blocking request with cancellation and status-aware error mapping. */
    HttpResponseSpec execute(HttpRequestSpec request, CancellationToken cancellation);

    /**
     * Consumes an SSE response until termination, propagating listener and transport failures.
     *
     * <p>The call blocks the current thread, which providers run on a virtual thread.
     */
    void streamSse(HttpRequestSpec request, SseEventListener listener, CancellationToken cancellation);
}
