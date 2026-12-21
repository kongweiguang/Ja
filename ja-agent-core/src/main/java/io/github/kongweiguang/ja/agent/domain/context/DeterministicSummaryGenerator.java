/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Objects;

/**
 * Offline summary fallback which preserves role labels and a bounded deterministic text excerpt.
 *
 * @author kongweiguang
 */
public final class DeterministicSummaryGenerator implements SummaryGenerator {
    private static final int MAX_SUMMARY_CHARACTERS = 4000;

    /** Creates the deterministic generator. */
    public DeterministicSummaryGenerator() {
    }

    /** Summarizes without network access, clocks, or random identifiers for repeatable tests. */
    @Override
    public String summarize(List<Message> messages) {
        Objects.requireNonNull(messages, "messages");
        String transcript = render(messages);
        String excerpt = transcript.length() <= MAX_SUMMARY_CHARACTERS
                ? transcript
                : transcript.substring(0, MAX_SUMMARY_CHARACTERS) + "…";
        return "Deterministic summary of " + messages.size() + " messages:\n" + excerpt;
    }

    /** Renders visible text and tool-result content while excluding opaque provider signatures. */
    static String render(List<Message> messages) {
        StringBuilder transcript = new StringBuilder();
        for (Message message : messages) {
            if (message instanceof UserMessage user) {
                append(transcript, "USER", contentText(user.content()));
            } else if (message instanceof AssistantMessage assistant) {
                append(transcript, "ASSISTANT", assistant.text());
            } else if (message instanceof ToolResultMessage result) {
                append(transcript, "TOOL", contentText(result.content()));
            } else if (message instanceof SystemMessage system) {
                append(transcript, "SYSTEM", system.content());
            }
        }
        return transcript.toString();
    }

    /** Appends one labelled transcript line. */
    private static void append(StringBuilder transcript, String role, String text) {
        if (!transcript.isEmpty()) {
            transcript.append('\n');
        }
        transcript.append(role).append(": ").append(text);
    }

    /** Concatenates visible text blocks in encounter order. */
    private static String contentText(List<ContentBlock> content) {
        StringBuilder text = new StringBuilder();
        content.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }
}
