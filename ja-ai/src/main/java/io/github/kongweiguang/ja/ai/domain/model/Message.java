/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

/**
 * Provider-neutral conversation message union.
 *
 * @author kongweiguang
 */
public sealed interface Message permits SystemMessage, UserMessage, AssistantMessage, ToolResultMessage {
}
