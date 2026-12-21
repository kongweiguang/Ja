/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Describes a tool parameter or Record component for generated JSON Schema.
 *
 * @author kongweiguang
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.FIELD})
public @interface JaParam {
    /** Returns the model-facing parameter description. */
    String description() default "";

    /** Returns whether the property must be present in the arguments object. */
    boolean required() default true;
}
