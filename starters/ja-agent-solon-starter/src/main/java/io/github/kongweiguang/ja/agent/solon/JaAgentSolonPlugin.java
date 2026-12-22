/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon;

import io.github.kongweiguang.ja.agent.tool.JaTool;
import io.github.kongweiguang.ja.agent.solon.autoconfigure.JaAgentAutoConfiguration;
import io.github.kongweiguang.ja.agent.solon.autoconfigure.JaToolBeanScanner;
import io.github.kongweiguang.ja.agent.solon.web.JaAgentWebAutoConfiguration;
import java.util.ArrayDeque;
import java.util.Deque;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Constants;
import org.noear.solon.core.Lifecycle;
import org.noear.solon.core.Plugin;
import org.noear.solon.core.util.ClassUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Solon SPI plugin that auto-configures the Ja agent runtime, {@link JaTool} bean scanning,
 * optional Micrometer observability, and optional reconnectable Solon SSE support.
 *
 * <p>Core runtime assembly runs at {@link Constants#LF_IDX_PLUGIN_BEAN_BUILD} so user
 * {@code @Component} and {@code @Bean} registrations take precedence while downstream {@code @Inject}
 * fields and user lifecycles see the assembled runtime.
 *
 * @author kongweiguang
 */
public class JaAgentSolonPlugin implements Plugin {
    private static final Logger LOG = LoggerFactory.getLogger(JaAgentSolonPlugin.class);
    private static final String SSE_EMITTER_CLASS = "org.noear.solon.web.sse.SseEmitter";

    private final Object closeLock = new Object();
    private final Deque<AutoCloseable> ownedCloseables = new ArrayDeque<>();

    /** Registers the {@link JaTool} extractor and schedules conditional assembly for container start. */
    @Override
    public void start(AppContext context) {
        if (!context.cfg().getBool("ja.agent.enabled", true)) {
            return;
        }
        JaToolBeanScanner scanner = context.getBean(JaToolBeanScanner.class);
        if (scanner == null) {
            scanner = new JaToolBeanScanner();
            context.wrapAndPut(JaToolBeanScanner.class, scanner);
        }
        JaToolBeanScanner activeScanner = scanner;
        context.beanExtractorAdd(JaTool.class, (wrap, method, annotation) -> activeScanner.scanBeanWrap(wrap));

        context.lifecycle(Constants.LF_IDX_PLUGIN_BEAN_BUILD, new Lifecycle() {
            @Override
            public void start() {
                JaAgentAutoConfiguration.initialize(context, ownedCloseables);
                registerOptionalWeb(context);
            }

            @Override
            public void stop() {
                closeOwned();
            }
        });
    }

    /** Closes starter-owned resources in reverse creation order if not already closed. */
    @Override
    public void stop() {
        closeOwned();
    }

    /** Delegates to optional SSE registration only when {@code solon-web-sse} is loadable. */
    private void registerOptionalWeb(AppContext context) {
        if (ClassUtil.loadClass(context.getClassLoader(), SSE_EMITTER_CLASS) == null) {
            return;
        }
        JaAgentWebAutoConfiguration.registerIfApplicable(context, ownedCloseables);
    }

    /** Idempotently closes starter-owned closeables in LIFO order while isolating individual errors. */
    private void closeOwned() {
        Deque<AutoCloseable> toClose;
        synchronized (closeLock) {
            if (ownedCloseables.isEmpty()) {
                return;
            }
            toClose = new ArrayDeque<>(ownedCloseables);
            ownedCloseables.clear();
        }
        while (!toClose.isEmpty()) {
            AutoCloseable resource = toClose.pop();
            try {
                resource.close();
            } catch (Exception error) {
                LOG.warn("Failed to close Ja Solon starter resource {}",
                        resource.getClass().getSimpleName(), error);
            }
        }
    }
}
