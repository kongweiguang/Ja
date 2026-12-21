/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

/**
 * Sealed content union shared by user, assistant, and tool-result messages.
 *
 * <p>Attachments are grouped behind {@link AttachmentContent} so providers can reject or validate
 * binary payloads without duplicating exhaustive branches for every media type.
 *
 * @author kongweiguang
 */
public sealed interface ContentBlock
        permits TextContent, ThinkingContent, ToolCall, AttachmentContent {
}
