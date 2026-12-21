/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Text and an optional opaque provider signature used for multi-turn replay.
 *
 * @author kongweiguang
 * @param text text content
 * @param textSignature opaque provider signature, if any
 */
public record TextContent(String text, String textSignature) implements ContentBlock {
    /** Rejects Java null while allowing an absent signature. */
    public TextContent {
        Objects.requireNonNull(text, "text");
    }

    /** Creates unsigned text content. */
    public static TextContent of(String text) {
        return new TextContent(text, null);
    }
}
