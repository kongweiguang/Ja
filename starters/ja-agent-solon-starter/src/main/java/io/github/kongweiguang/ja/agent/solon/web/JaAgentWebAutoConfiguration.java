/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.web;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import java.time.Duration;
import java.util.Deque;
import org.noear.solon.core.AppContext;

/**
 * Optional Solon auto-configuration for reconnectable {@link AgentSseBridge} streams.
 *
 * <p>Isolated in its own class so {@code org.noear.solon.web.sse.SseEmitter} is never loaded by
 * applications that omit {@code solon-web-sse}.
 *
 * @author kongweiguang
 */
public final class JaAgentWebAutoConfiguration {
    private JaAgentWebAutoConfiguration() {
    }

    /**
     * Registers a shared {@link AgentSseBridge} backed by the container's {@link EventDelivery}
     * bean when none exists in {@code context}, recording it for shutdown cleanup.
     *
     * @param context Solon application context
     * @param ownedCloseables LIFO stack of resources created and owned by this starter
     */
    public static void registerIfApplicable(
            AppContext context, Deque<AutoCloseable> ownedCloseables) {
        if (context.hasWrap(AgentSseBridge.class)) {
            return;
        }
        EventDelivery delivery = context.getBean(EventDelivery.class);
        if (delivery == null) {
            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            delivery = runtime == null ? null : runtime.eventDelivery();
        }
        if (delivery == null) {
            return;
        }
        JaAgentProperties properties = context.getBean(JaAgentProperties.class);
        Duration heartbeat = properties != null
                ? properties.getSse().getHeartbeatInterval()
                : AgentSseBridge.DEFAULT_HEARTBEAT_INTERVAL;
        Duration maxTimeout = properties != null
                ? properties.getSse().getMaxTimeout()
                : AgentSseBridge.DEFAULT_MAX_TIMEOUT;
        AgentSseBridge bridge = new AgentSseBridge(delivery, heartbeat, maxTimeout);
        ownedCloseables.push(bridge);
        context.wrapAndPut(AgentSseBridge.class, bridge);
    }
}
