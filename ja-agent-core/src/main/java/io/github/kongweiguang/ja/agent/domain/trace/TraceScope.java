/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.trace;

/**
 * Try-with-resources handle representing an activated {@link TraceContext} scope.
 *
 * @author kongweiguang
 */
public interface TraceScope extends AutoCloseable {
    /** Shared zero-overhead scope that performs no context activation or restoration. */
    TraceScope NOOP = () -> {
        // Deliberately no-op: represents an inactive trace scope.
    };

    /**
     * Restores the previously active trace context without throwing checked exceptions so runtime
     * execution code can always guard scope activation with try-with-resources.
     */
    @Override
    void close();
}
