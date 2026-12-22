/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.solon.JaAgentSolonPlugin;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Props;

/**
 * Verifies optional Solon SSE bridge auto-configuration and lifecycle cleanup.
 *
 * @author kongweiguang
 */
class JaAgentWebAutoConfigurationTest {

    /** Registers AgentSseBridge automatically and closes it on container stop. */
    @Test
    void registersBridgeAndClosesOnStop() {
        AppContext ctx = new AppContext(new Props());
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(ObjectMapper.class, new ObjectMapper());
        ctx.start();
        AgentSseBridge bridge = ctx.getBean(AgentSseBridge.class);
        assertThat(bridge).isNotNull();

        ctx.stop();
        plugin.stop();

        try (AgentRuntime runtime = Ja.agent().model(ModelRef.mock("web-test")).build()) {
            AgentRun run = runtime.openSession().prompt("hello");
            assertThatThrownBy(() -> bridge.bridge(run, 0L, Duration.ofSeconds(1)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
        }
    }

    /** Host-defined AgentSseBridge wins over the starter default. */
    @Test
    void customBridgeTakesPrecedence() {
        try (AgentSseBridge custom = new AgentSseBridge("custom-epoch")) {
            AppContext ctx = new AppContext(new Props());
            JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
            plugin.start(ctx);
            ctx.wrapAndPut(AgentSseBridge.class, custom);
            ctx.start();
            try {
                assertThat(ctx.getBean(AgentSseBridge.class)).isSameAs(custom);
                assertThat(ctx.getBean(AgentSseBridge.class).streamEpoch())
                        .isEqualTo("custom-epoch");
            } finally {
                ctx.stop();
                plugin.stop();
            }
        }
    }
}
