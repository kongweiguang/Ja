/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.util.Objects;

/**
 * Reasoning text, its opaque replay signature, and whether the provider redacted it.
 *
 * @author kongweiguang
 * @param thinking reasoning text or opaque redacted payload
 * @param thinkingSignature provider replay signature, if any
 * @param redacted whether the content was redacted
 */
public record ThinkingContent(String thinking, String thinkingSignature, boolean redacted)
        implements ContentBlock {
    /** Rejects Java null while allowing an absent signature. */
    public ThinkingContent {
        Objects.requireNonNull(thinking, "thinking");
    }

    /** Creates visible, unsigned reasoning content. */
    public static ThinkingContent of(String thinking) {
        return new ThinkingContent(thinking, null, false);
    }
}
