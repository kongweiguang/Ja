/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.observability.otel.OtelExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.solon.JaAgentSolonPlugin;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Props;

/**
 * Verifies conditional {@link OtelExecutionTraceBridge} auto-configuration in Solon ({@code OPS-04}).
 *
 * @author kongweiguang
 */
class JaAgentTracingAutoConfigurationTest {
    /** Registers OtelExecutionTraceBridge when tracing is explicitly enabled, even without MeterRegistry. */
    @Test
    void registersOtelBridgeWhenTracingEnabled() {
        Props props = new Props();
        props.setProperty("ja.agent.observability.tracing-enabled", "true");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.start();
        try {
            ExecutionTraceBridge bridge = ctx.getBean(ExecutionTraceBridge.class);
            assertThat(bridge).isInstanceOf(OtelExecutionTraceBridge.class);
            assertThat(ctx.getBean(AgentRuntime.class).traceBridge()).isSameAs(bridge);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Backs off when tracing is disabled or observability is disabled. */
    @Test
    void backsOffWhenTracingOrObservabilityDisabled() {
        AppContext defaultCtx = new AppContext(new Props());
        JaAgentSolonPlugin defaultPlugin = new JaAgentSolonPlugin();
        defaultPlugin.start(defaultCtx);
        defaultCtx.start();
        try {
            assertThat(defaultCtx.hasWrap(ExecutionTraceBridge.class)).isFalse();
        } finally {
            defaultCtx.stop();
            defaultPlugin.stop();
        }

        Props disabledProps = new Props();
        disabledProps.setProperty("ja.agent.observability.enabled", "false");
        disabledProps.setProperty("ja.agent.observability.tracing-enabled", "true");
        AppContext disabledCtx = new AppContext(disabledProps);
        JaAgentSolonPlugin disabledPlugin = new JaAgentSolonPlugin();
        disabledPlugin.start(disabledCtx);
        disabledCtx.start();
        try {
            assertThat(disabledCtx.hasWrap(ExecutionTraceBridge.class)).isFalse();
        } finally {
            disabledCtx.stop();
            disabledPlugin.stop();
        }
    }

    /** Host ExecutionTraceBridge bean takes precedence over auto-configured OTel bridge. */
    @Test
    void customTraceBridgeTakesPrecedence() {
        ExecutionTraceBridge custom = new ExecutionTraceBridge() {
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
        };
        Props props = new Props();
        props.setProperty("ja.agent.observability.tracing-enabled", "true");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(ExecutionTraceBridge.class, custom);
        ctx.start();
        try {
            assertThat(ctx.getBean(ExecutionTraceBridge.class)).isSameAs(custom);
            assertThat(ctx.getBean(AgentRuntime.class).traceBridge()).isSameAs(custom);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }
}
