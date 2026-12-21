/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Optional Spring MVC infrastructure for reconnectable agent event streams.
 *
 * <p>This separate auto-configuration keeps {@link SseEmitter} out of applications which do not
 * include Spring MVC. The bridge itself remains directly instantiable for other web adapters.
 *
 * @author kongweiguang
 */
@AutoConfiguration
@ConditionalOnClass(SseEmitter.class)
@ConditionalOnProperty(prefix = "ja.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class JaAgentWebAutoConfiguration {
    /** Creates the shared bridge with Boot's mapper when one is available. */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentSseBridge.class)
    public AgentSseBridge agentSseBridge(ObjectProvider<ObjectMapper> objectMapper) {
        return new AgentSseBridge(objectMapper.getIfAvailable(ObjectMapper::new));
    }
}
