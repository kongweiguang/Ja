/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.solon.JaAgentSolonPlugin;
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Props;

/**
 * Verifies the Solon starter starts cleanly without optional observability, Micrometer, or SSE
 * jars ({@code SP03}).
 *
 * @author kongweiguang
 */
class JaAgentOptionalDependencyTest {

    /** Hides optional package prefixes and confirms core runtime and delivery assembly succeed. */
    @Test
    void runtimeLoadsWithoutObservabilityMicrometerOrSse() {
        ClassLoader filtered = new FilteringClassLoader(
                getClass().getClassLoader(),
                List.of(
                        "io.github.kongweiguang.ja.agent.observability.",
                        "io.github.kongweiguang.ja.agent.store.jdbc.",
                        "io.opentelemetry.",
                        "io.micrometer.",
                        "org.noear.solon.web.sse."));

        AppContext ctx = new AppContext(filtered, new Props());
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.start();
        try {
            assertThat(ctx.getBean(AgentRuntime.class)).isNotNull();
            assertThat(ctx.getBean(EventDelivery.class)).isNotNull();
            assertThat(ctx.getBean(AgentEventWireCodec.class)).isNotNull();
            assertThat(ctx.getBean(JaAgentProperties.class)).isNotNull();
            assertThat(ctx.getBean(AgentRuntime.class).middlewares()).isEmpty();
            ctx.beanForeach((name, wrap) -> assertThat(wrap.clz().getName())
                    .doesNotContain("ObservabilityMiddleware")
                    .doesNotContain("AgentSseBridge"));
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    private static final class FilteringClassLoader extends ClassLoader {
        private final List<String> hiddenPrefixes;

        FilteringClassLoader(ClassLoader parent, List<String> hiddenPrefixes) {
            super(parent);
            this.hiddenPrefixes = hiddenPrefixes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            for (String prefix : hiddenPrefixes) {
                if (name.startsWith(prefix)) {
                    throw new ClassNotFoundException(name);
                }
            }
            return super.loadClass(name, resolve);
        }
    }
}
