/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.application.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.domain.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.solon.JaAgentSolonPlugin;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Props;

/**
 * Verifies optional Solon SSE bridge auto-configuration, {@link EventDelivery} sharing, and
 * lifecycle cleanup ({@code SP06, SP07}).
 *
 * @author kongweiguang
 */
class JaAgentWebAutoConfigurationTest {

    /** Registers AgentSseBridge wired to runtime EventDelivery and closes it on container stop. */
    @Test
    void registersBridgeAndClosesOnStop() {
        Props props = new Props();
        props.setProperty("ja.agent.sse.heartbeat-interval", "9s");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.start();

        AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
        AgentSseBridge bridge = ctx.getBean(AgentSseBridge.class);
        assertThat(bridge).isNotNull();
        assertThat(bridge.delivery()).isSameAs(runtime.eventDelivery());
        assertThat(bridge.heartbeatInterval()).isEqualTo(Duration.ofSeconds(9L));

        ctx.stop();
        plugin.stop();

        RunKey runKey = RunKey.of(SessionKey.of("s1"), "r1");
        assertThatThrownBy(() -> bridge.bridge(runKey, DeliveryCursor.START, Duration.ofSeconds(1L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    /** Host-defined AgentSseBridge wins over the starter default. */
    @Test
    void customBridgeTakesPrecedence() {
        EventDelivery customDelivery = new EventDelivery(
                new InMemorySessionStore(),
                new InMemoryLiveEventChannel(),
                new AgentEventWireCodec(new JacksonJsonCodec()),
                64,
                777L);
        try (AgentSseBridge custom = new AgentSseBridge(customDelivery, Duration.ofSeconds(5L))) {
            AppContext ctx = new AppContext(new Props());
            JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
            plugin.start(ctx);
            ctx.wrapAndPut(AgentSseBridge.class, custom);
            ctx.start();
            try {
                assertThat(ctx.getBean(AgentSseBridge.class)).isSameAs(custom);
                assertThat(ctx.getBean(AgentSseBridge.class).streamEpoch()).isEqualTo(777L);
            } finally {
                ctx.stop();
                plugin.stop();
            }
        }
    }
}
