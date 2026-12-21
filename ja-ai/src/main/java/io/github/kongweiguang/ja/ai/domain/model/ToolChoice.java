/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Provider-neutral tool selection mode for a completion request.
 *
 * <p>A sealed hierarchy keeps protocol serialization exhaustive and prevents unsupported modes from
 * being represented as loosely validated strings. {@link Named} always carries a non-blank tool name
 * so providers can reject impossible calls before issuing HTTP requests.
 *
 * @author kongweiguang
 */
public sealed interface ToolChoice
        permits ToolChoice.Auto, ToolChoice.None, ToolChoice.Required, ToolChoice.Named {
    /** Lets the model decide whether to call tools. */
    record Auto() implements ToolChoice {
    }

    /** Forbids tool calls for this request. */
    record None() implements ToolChoice {
    }

    /** Requires the model to call at least one tool. */
    record Required() implements ToolChoice {
    }

    /** Requires the model to call a specific named tool. */
    record Named(String name) implements ToolChoice {
        /** Rejects null or blank tool names before provider mapping. */
        public Named {
            if (name == null || name.isBlank()) {
                throw JaException.invalidArgument("toolChoice named tool must not be blank");
            }
        }
    }

    /** Returns the automatic tool-selection mode. */
    static ToolChoice auto() {
        return new Auto();
    }

    /** Returns the mode that disables tool calls. */
    static ToolChoice none() {
        return new None();
    }

    /** Returns the mode that requires some tool call. */
    static ToolChoice required() {
        return new Required();
    }

    /** Returns the mode that requires a specific named tool. */
    static ToolChoice named(String name) {
        return new Named(name);
    }
}
