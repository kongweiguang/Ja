/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.web;

import com.fasterxml.jackson.databind.ObjectMapper;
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
     * Registers a shared {@link AgentSseBridge} if none exists in {@code context}, reusing a
     * container {@link ObjectMapper} bean when available and recording it for shutdown cleanup.
     *
     * @param context Solon application context
     * @param ownedCloseables LIFO stack of resources created and owned by this starter
     */
    public static void registerIfApplicable(
            AppContext context, Deque<AutoCloseable> ownedCloseables) {
        if (context.hasWrap(AgentSseBridge.class)) {
            return;
        }
        ObjectMapper objectMapper = context.getBean(ObjectMapper.class);
        AgentSseBridge bridge = objectMapper == null
                ? new AgentSseBridge()
                : new AgentSseBridge(objectMapper);
        ownedCloseables.push(bridge);
        context.wrapAndPut(AgentSseBridge.class, bridge);
    }
}
