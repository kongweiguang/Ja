/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

/**
 * Sealed content union shared by user, assistant, and tool-result messages.
 *
 * @author kongweiguang
 */
public sealed interface ContentBlock permits TextContent, ThinkingContent, ImageContent, ToolCall {
}
