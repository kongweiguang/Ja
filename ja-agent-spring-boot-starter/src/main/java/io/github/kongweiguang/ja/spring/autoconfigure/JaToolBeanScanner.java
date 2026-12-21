/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.JaTool;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanCurrentlyInCreationException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.util.ClassUtils;

/**
 * Discovers Spring beans declaring {@link JaTool} methods and adapts them through the core tool
 * scanner.
 *
 * <p>The post-processor runs late so AOP proxies have already been created. Target-class inspection
 * prevents proxy infrastructure from hiding annotations. The original bean is scanned first so
 * usable proxy enhancements are preserved; a singleton target is only a fallback for proxies whose
 * generated methods lost the annotations. The core remains the only owner of argument binding and
 * invocation. Non-singleton proxies are left to their normal Spring lifecycle rather than having
 * their target objects captured indefinitely.
 *
 * @author kongweiguang
 */
public final class JaToolBeanScanner implements BeanPostProcessor, Ordered {
    private final Object lock = new Object();
    private final Map<String, List<AgentTool>> toolsByBean = new LinkedHashMap<>();

    /** Runs after proxy-creating post-processors so the final bean representation is visible. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    /** Scans one initialized bean without changing the bean returned to the container. */
    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        scanBean(bean, beanName);
        return bean;
    }

    /**
     * Scans application bean definitions which have not already been seen by the post-processor.
     *
     * <p>Type inspection avoids instantiating Spring infrastructure. Actual annotated application
     * beans are resolved on demand, covering lazy beans before the runtime is frozen; beans already
     * being created are left to the post-processor callback.
     *
     * @param applicationContext the owning application context
     */
    public void scan(ConfigurableApplicationContext applicationContext) {
        Objects.requireNonNull(applicationContext, "applicationContext");
        for (String beanName : applicationContext.getBeanDefinitionNames()) {
            synchronized (lock) {
                if (toolsByBean.containsKey(beanName)) {
                    continue;
                }
            }
            Class<?> beanType = applicationContext.getType(beanName);
            if (beanType == null || isInfrastructureType(beanType) || !hasJaToolMethods(beanType)) {
                continue;
            }
            try {
                scanBean(applicationContext.getBean(beanName), beanName);
            } catch (BeanCurrentlyInCreationException ignored) {
                // The post-processor will scan this bean as soon as its creation completes.
            }
        }
    }

    /** Scans one object directly, which is useful for non-Spring composition and focused tests. */
    public List<AgentTool> scan(Object bean) {
        Objects.requireNonNull(bean, "bean");
        String key = "manual:" + bean.getClass().getName() + ":" + System.identityHashCode(bean);
        return scanBean(bean, key);
    }

    /** Returns a stable snapshot of all discovered tools in bean discovery order. */
    public List<AgentTool> tools() {
        synchronized (lock) {
            List<AgentTool> tools = new ArrayList<>();
            toolsByBean.values().forEach(tools::addAll);
            return List.copyOf(tools);
        }
    }

    /** Scans and records one bean, returning only the tools contributed by that bean. */
    public List<AgentTool> scanBean(Object bean, String beanName) {
        Objects.requireNonNull(bean, "bean");
        Objects.requireNonNull(beanName, "beanName");
        synchronized (lock) {
            List<AgentTool> existing = toolsByBean.get(beanName);
            if (existing != null) {
                return existing;
            }
            Class<?> targetClass = AopUtils.getTargetClass(bean);
            if (targetClass == null) {
                targetClass = ClassUtils.getUserClass(bean);
            }
            if (isInfrastructureType(targetClass)) {
                toolsByBean.put(beanName, List.of());
                return List.of();
            }
            if (!hasJaToolMethods(targetClass)) {
                toolsByBean.put(beanName, List.of());
                return List.of();
            }
            Object scanTarget = singletonTarget(bean);
            List<AgentTool> scanned = Tools.fromObject(bean);
            if (scanned.isEmpty() && scanTarget != bean) {
                scanned = Tools.fromObject(scanTarget);
            }
            if (scanned.isEmpty() && scanTarget == bean && AopUtils.isAopProxy(bean)) {
                // Do not capture a prototype target or silently register a proxy with no methods.
                toolsByBean.put(beanName, List.of());
                return List.of();
            }
            List<AgentTool> immutableTools = List.copyOf(scanned);
            toolsByBean.put(beanName, immutableTools);
            return immutableTools;
        }
    }

    /** Returns the singleton target for an AOP proxy, or the original object for ordinary beans. */
    private static Object singletonTarget(Object bean) {
        if (!AopUtils.isAopProxy(bean)) {
            return bean;
        }
        Object target = AopProxyUtils.getSingletonTarget(bean);
        return target == null ? bean : target;
    }

    /** Checks the same public-method boundary used by the core reflective registrar. */
    private static boolean hasJaToolMethods(Class<?> type) {
        Class<?> userType = ClassUtils.getUserClass(type);
        for (java.lang.reflect.Method method : userType.getMethods()) {
            if (method.getAnnotation(JaTool.class) != null) {
                return true;
            }
        }
        return false;
    }

    /** Avoids resolving Spring and Starter infrastructure while looking for application tools. */
    private static boolean isInfrastructureType(Class<?> type) {
        String name = ClassUtils.getUserClass(type).getName();
        return name.startsWith("org.springframework.")
                || name.startsWith("org.apache.")
                || name.equals(JaToolBeanScanner.class.getName())
                || name.equals(JaAgentAutoConfiguration.class.getName());
    }
}
