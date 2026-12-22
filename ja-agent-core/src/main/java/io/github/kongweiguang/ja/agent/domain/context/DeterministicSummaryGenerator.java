/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Offline structured summary generator prioritizing goal, tool outcomes, and recent tail context.
 *
 * <p>Uses bounded sections instead of blind head truncation so late decisions and tool failures
 * survive compaction deterministically without network calls, clocks, or randomness.
 *
 * @author kongweiguang
 */
public final class DeterministicSummaryGenerator implements SummaryGenerator {
    private static final int MAX_SUMMARY_CHARACTERS = 4_000;
    private static final int MAX_GOAL_CHARS = 700;
    private static final int MAX_PREVIOUS_SUMMARY_CHARS = 800;
    private static final int MAX_TOOL_OUTCOMES_CHARS = 1_400;
    private static final int MAX_SINGLE_TOOL_LINE_CHARS = 320;
    private static final int MAX_TURN_PREFIX_CHARS = 800;

    /** Creates the deterministic generator. */
    public DeterministicSummaryGenerator() {
    }

    /** Summarizes without network access, clocks, or random identifiers for repeatable tests. */
    @Override
    public String summarize(List<Message> messages) {
        Objects.requireNonNull(messages, "messages");
        SummaryInput input = new SummaryInput(
                null, messages, MAX_SUMMARY_CHARACTERS, MAX_SUMMARY_CHARACTERS);
        return summarize(input, CancellationToken.none()).summary();
    }

    /** Produces a bounded structured offline summary preserving prior summary and split prefix. */
    @Override
    public SummaryOutput summarize(SummaryInput input, CancellationToken cancellation) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(cancellation, "cancellation");
        cancellation.throwIfCancelled();

        List<Message> combined = new ArrayList<>(input.history().size() + input.turnPrefix().size());
        combined.addAll(input.history());
        combined.addAll(input.turnPrefix());

        String transcript = combined.isEmpty() ? "" : SummaryTranscriptRenderer.render(combined);
        int rawChars = transcript.length()
                + (input.previousSummary() == null ? 0 : input.previousSummary().length());
        // Bound offline summaries below the input length so structured excerpts actually reduce
        // tokens instead of duplicating small transcripts across Goal and Recent Context sections.
        int maxBudget = rawChars >= 600
                ? Math.min(MAX_SUMMARY_CHARACTERS, Math.max(320, rawChars / 2))
                : MAX_SUMMARY_CHARACTERS;
        int goalCap = Math.min(MAX_GOAL_CHARS, Math.max(120, maxBudget / 4));
        int toolCap = Math.min(MAX_TOOL_OUTCOMES_CHARS, Math.max(160, maxBudget / 3));

        StringBuilder summary = new StringBuilder();
        appendGoalSection(summary, input.previousSummary(), combined, goalCap);
        appendToolOutcomesSection(summary, combined, toolCap);
        if (input.splitTurn() && !input.turnPrefix().isEmpty()) {
            String prefixTranscript = SummaryTranscriptRenderer.render(input.turnPrefix());
            int prefixCap = Math.min(MAX_TURN_PREFIX_CHARS, Math.max(120, maxBudget / 4));
            if (!prefixTranscript.isEmpty()) {
                appendSection(
                        summary,
                        "## Current Turn Prefix",
                        SummaryTranscriptRenderer.truncateTail(prefixTranscript, prefixCap));
            }
        }

        int headerAndOverhead = 24;
        int remaining = maxBudget - summary.length() - headerAndOverhead;
        if (remaining > 0 && !transcript.isEmpty()) {
            // Keep the tail so the latest decisions and errors immediately before the cut survive.
            appendSection(
                    summary,
                    "## Recent Context",
                    SummaryTranscriptRenderer.truncateTail(transcript, remaining));
        }

        String text = SummaryTranscriptRenderer.truncateHead(summary.toString(), maxBudget);
        return new SummaryOutput(text, "deterministic", Usage.ZERO);
    }

    /** Renders visible text and tool metadata via {@link SummaryTranscriptRenderer}. */
    static String render(List<Message> messages) {
        return SummaryTranscriptRenderer.render(messages);
    }

    /** Appends the goal section using the first and latest user requests plus prior summary excerpt. */
    private static void appendGoalSection(
            StringBuilder out, String previousSummary, List<Message> messages, int goalCap) {
        String firstUser = null;
        String latestUser = null;
        for (Message message : messages) {
            if (message instanceof UserMessage user) {
                String text = SummaryTranscriptRenderer.concatText(user.content()).strip();
                if (!text.isEmpty()) {
                    if (firstUser == null) {
                        firstUser = text;
                    }
                    latestUser = text;
                }
            }
        }

        StringBuilder body = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            body.append("Previous: ")
                    .append(SummaryTranscriptRenderer.truncateHead(
                            previousSummary.strip(), Math.min(MAX_PREVIOUS_SUMMARY_CHARS, goalCap)));
        }
        if (firstUser != null) {
            if (!body.isEmpty()) {
                body.append('\n');
            }
            int halfGoal = Math.max(60, goalCap / 2);
            body.append("Initial: ")
                    .append(SummaryTranscriptRenderer.truncateHeadTail(firstUser, halfGoal));
            if (latestUser != null && !latestUser.equals(firstUser)) {
                body.append('\n')
                        .append("Latest: ")
                        .append(SummaryTranscriptRenderer.truncateHeadTail(latestUser, halfGoal));
            }
        }
        if (body.isEmpty()) {
            body.append("Continued conversation (").append(messages.size()).append(" messages summarized).");
        }
        appendSection(out, "## Goal", body.toString());
    }

    /**
     * Appends recent tool calls and results with OK/ERROR status, walking backward so newest
     * outcomes always fit within the section budget before emitting chronologically.
     */
    private static void appendToolOutcomesSection(
            StringBuilder out, List<Message> messages, int toolCap) {
        List<String> lines = new ArrayList<>();
        for (Message message : messages) {
            if (message instanceof AssistantMessage assistant) {
                for (ToolCall call : assistant.toolCalls()) {
                    String args = call.hasArgumentsError()
                            ? "[invalid arguments]"
                            : SummaryTranscriptRenderer.truncateHeadTail(
                                    SummaryTranscriptRenderer.formatJson(call.arguments()), 120);
                    lines.add(SummaryTranscriptRenderer.truncateHeadTail(
                            "- Call " + call.name() + "(" + args + ")",
                            MAX_SINGLE_TOOL_LINE_CHARS));
                }
            } else if (message instanceof ToolResultMessage result) {
                String status = result.isError() ? "ERROR" : "OK";
                String text = SummaryTranscriptRenderer.concatText(result.content()).strip();
                String detail = SummaryTranscriptRenderer.truncateHeadTail(text, 200);
                lines.add(SummaryTranscriptRenderer.truncateHeadTail(
                        "- Result " + result.toolName() + " [" + status + "]: " + detail,
                        MAX_SINGLE_TOOL_LINE_CHARS));
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        List<String> selected = new ArrayList<>();
        int used = 0;
        for (int index = lines.size() - 1; index >= 0; index--) {
            String line = lines.get(index);
            int cost = line.length() + (selected.isEmpty() ? 0 : 1);
            if (!selected.isEmpty() && used + cost > toolCap) {
                break;
            }
            selected.add(line);
            used += cost;
        }
        Collections.reverse(selected);
        appendSection(out, "## Tool Outcomes", String.join("\n", selected));
    }

    /** Appends one Markdown section separated by a blank line. */
    private static void appendSection(StringBuilder out, String heading, String body) {
        if (!out.isEmpty()) {
            out.append("\n\n");
        }
        out.append(heading).append('\n').append(body);
    }
}
