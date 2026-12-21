/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import java.util.Objects;

/**
 * Ordered named system-prompt contribution which extensions can add without replacing the base prompt.
 *
 * @author kongweiguang
 * @param name stable section name
 * @param order ascending composition order
 * @param content section text
 */
public record PromptSection(String name, int order, String content) {
    /** Rejects incomplete section metadata. */
    public PromptSection {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(content, "content");
        if (name.isBlank()) {
            throw new IllegalArgumentException("Prompt section name cannot be blank");
        }
    }
}
