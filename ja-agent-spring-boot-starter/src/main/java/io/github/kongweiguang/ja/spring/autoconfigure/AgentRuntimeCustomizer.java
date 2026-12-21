/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import org.springframework.core.Ordered;

/**
 * Ordered open-closed extension point for changing the runtime builder before it is frozen.
 *
 * <p>Customizers run after all discovered tools, extensions, middleware, guardrails, and prompt
 * sections have been added. A customizer can therefore add application policy without replacing
 * the auto-configuration or forking the runtime.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface AgentRuntimeCustomizer extends Ordered {
    /** Customizes the mutable builder immediately before {@link AgentRuntime.Builder#build()}. */
    void customize(AgentRuntime.Builder builder);

    /** Returns the default order; implementations may override it or use Spring's order annotations. */
    @Override
    default int getOrder() {
        return 0;
    }
}
