/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * User-authored text and image content.
 *
 * @author kongweiguang
 * @param content ordered content blocks
 * @param timestamp message creation time
 */
public record UserMessage(List<ContentBlock> content, Instant timestamp) implements Message {
    /** Takes a defensive immutable snapshot. */
    public UserMessage {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(timestamp, "timestamp");
        content = List.copyOf(content);
    }

    /** Creates a message at the current instant. */
    public UserMessage(List<ContentBlock> content) {
        this(content, Instant.now());
    }

    /** Creates a single-text-block user message. */
    public static UserMessage text(String text) {
        return new UserMessage(List.of(TextContent.of(text)), Instant.now());
    }
}
