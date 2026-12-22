/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.trace;

import java.util.Map;

/**
 * Shared zero-overhead no-op {@link ExecutionTraceBridge} backing {@link ExecutionTraceBridge#noop()}.
 *
 * @author kongweiguang
 */
final class NoopExecutionTraceBridge implements ExecutionTraceBridge {
    static final NoopExecutionTraceBridge INSTANCE = new NoopExecutionTraceBridge();

    private NoopExecutionTraceBridge() {
    }

    @Override
    public TraceContext capture() {
        return TraceContext.empty();
    }

    @Override
    public TraceScope activate(TraceContext context) {
        return TraceScope.NOOP;
    }

    @Override
    public Map<String, String> injectHeaders(TraceContext context) {
        return Map.of();
    }

    @Override
    public TraceContext extractHeaders(Map<String, String> headers) {
        return TraceContext.empty();
    }
}
