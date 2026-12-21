/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a public method as a model-callable tool and captures its execution flags.
 *
 * @author kongweiguang
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface JaTool {
    /** Returns the unique tool name, or an empty string to use the method name. */
    String name() default "";

    /** Returns the model-facing description. */
    String description() default "";

    /** Returns whether the method only reads state. */
    boolean readOnly() default false;

    /** Returns whether independent invocations are concurrency-safe. */
    boolean concurrencySafe() default true;

    /** Returns whether old results may be evicted. */
    boolean evictable() default true;

    /** Returns whether large output may be pruned. */
    boolean prunable() default true;

    /** Returns whether explicit approval is required. */
    boolean requiresApproval() default false;

    /** Returns whether a complete result batch may return directly. */
    boolean returnDirect() default false;

    /** Returns the automatic replay policy. */
    ReplayPolicy replayPolicy() default ReplayPolicy.NEVER;
}
