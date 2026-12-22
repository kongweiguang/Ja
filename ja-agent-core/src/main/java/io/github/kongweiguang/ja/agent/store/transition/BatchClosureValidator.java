/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.transition;

import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionEntry;

import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import java.util.List;
import java.util.Objects;

/**
 * Shared tool-batch closure validator used by every store implementation before committing
 * original-order {@code tool-result} or cancellation entries.
 *
 * <p>Validation inspects the persisted message JSON directly so attachment references never require
 * binary materialization. Exactly one original-order {@code tool-result} entry must exist for every
 * frozen {@link ToolIntent}, preserving its tool-call identity and name, and intents in
 * {@link ToolIntentState#REJECTED}, {@link ToolIntentState#CANCELLED}, or
 * {@link ToolIntentState#FAILED} must be recorded as explicit error results.
 *
 * @author kongweiguang
 */
public final class BatchClosureValidator {
    /** Prevents instantiation of this stateless validator. */
    private BatchClosureValidator() {
    }

    /**
     * Verifies that completion tool-result entries close every frozen intent in original order.
     *
     * @param batchId owning frozen tool-batch identifier
     * @param intents ordered tool intents frozen during {@code PREPARE_TOOLS}
     * @param toolResultEntries submitted session entries closing the batch
     */
    public static void validateCompletion(
            String batchId, List<ToolIntent> intents, List<SessionEntry> toolResultEntries) {
        Objects.requireNonNull(batchId, "batchId");
        List<ToolIntent> frozenIntents = requireIntentList(intents, batchId);
        List<SessionEntry> entries = requireEntryList(toolResultEntries, "tool result");
        if (entries.size() != frozenIntents.size()) {
            throw JaException.invalidArgument(
                    "Tool result count " + entries.size() + " does not match intent count "
                            + frozenIntents.size() + " for batch " + batchId);
        }
        for (int index = 0; index < frozenIntents.size(); index++) {
            ToolIntent intent = frozenIntents.get(index);
            if (!intent.state().isTerminal()) {
                throw JaException.invalidArgument(
                        "Intent " + intent.intentId() + " is not terminal (" + intent.state()
                                + ") when closing batch " + batchId);
            }
            ToolResultFacts facts = toolResultFacts(entries.get(index), index, batchId);
            requireCallIdentity(intent, facts, batchId, "tool result");
            boolean mandatoryError = intent.state() == ToolIntentState.REJECTED
                    || intent.state() == ToolIntentState.CANCELLED
                    || intent.state() == ToolIntentState.FAILED;
            if (mandatoryError && !facts.isError()) {
                throw JaException.invalidArgument(
                        "Intent " + intent.intentId() + " state " + intent.state()
                                + " requires an error tool result in batch " + batchId);
            }
        }
    }

    /**
     * Verifies that cancellation entries close every frozen intent in original order as explicit
     * error results.
     *
     * @param batchId owning frozen tool-batch identifier
     * @param intents ordered tool intents frozen during {@code PREPARE_TOOLS}
     * @param cancellationEntries submitted session entries closing the cancelled batch
     */
    public static void validateCancellation(
            String batchId, List<ToolIntent> intents, List<SessionEntry> cancellationEntries) {
        Objects.requireNonNull(batchId, "batchId");
        List<ToolIntent> frozenIntents = requireIntentList(intents, batchId);
        List<SessionEntry> entries = requireEntryList(cancellationEntries, "cancellation");
        if (entries.size() != frozenIntents.size()) {
            throw JaException.invalidArgument(
                    "Cancellation result count " + entries.size() + " does not match intent count "
                            + frozenIntents.size() + " for batch " + batchId);
        }
        for (int index = 0; index < frozenIntents.size(); index++) {
            ToolIntent intent = frozenIntents.get(index);
            ToolResultFacts facts = toolResultFacts(entries.get(index), index, batchId);
            requireCallIdentity(intent, facts, batchId, "cancellation result");
            if (!facts.isError()) {
                throw JaException.invalidArgument(
                        "Cancellation result for call " + intent.toolCallId()
                                + " must record isError=true in batch " + batchId);
            }
        }
    }

    /** Requires a non-null immutable intent list with no null elements. */
    private static List<ToolIntent> requireIntentList(List<ToolIntent> intents, String batchId) {
        if (intents == null) {
            throw JaException.invalidArgument("Intents are required for batch " + batchId);
        }
        for (ToolIntent intent : intents) {
            if (intent == null) {
                throw JaException.invalidArgument(
                        "Intents cannot contain null for batch " + batchId);
            }
        }
        return List.copyOf(intents);
    }

    /** Requires a non-null immutable entry list with no null elements. */
    private static List<SessionEntry> requireEntryList(List<SessionEntry> entries, String label) {
        if (entries == null) {
            throw JaException.invalidArgument(label + " entries are required");
        }
        for (SessionEntry entry : entries) {
            if (entry == null) {
                throw JaException.invalidArgument(label + " entries cannot contain null");
            }
        }
        return List.copyOf(entries);
    }

    /** Extracts the minimal tool-result metadata from persisted JSON without loading attachments. */
    private static ToolResultFacts toolResultFacts(
            SessionEntry entry, int index, String batchId) {
        if (entry.type() != EntryType.MESSAGE) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of batch " + batchId
                            + " must be a MESSAGE entry");
        }
        if (!(entry.payload() instanceof JsonObject payload)) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of batch " + batchId
                            + " must contain a JSON object message payload");
        }
        JsonValue type = payload.get("type");
        if (!(type instanceof JsonString typeString) || !"tool-result".equals(typeString.value())) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of batch " + batchId
                            + " must encode a tool-result message");
        }
        String toolCallId = stringField(payload, "toolCallId", index, batchId);
        String toolName = stringField(payload, "toolName", index, batchId);
        JsonValue error = payload.get("isError");
        if (!(error instanceof JsonBoolean booleanValue)) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of batch " + batchId
                            + " must encode a boolean isError field");
        }
        return new ToolResultFacts(toolCallId, toolName, booleanValue.value());
    }

    /** Reads one required string field from the tool-result payload. */
    private static String stringField(
            JsonObject payload, String field, int index, String batchId) {
        JsonValue value = payload.get(field);
        if (!(value instanceof JsonString string) || string.value().isBlank()) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of batch " + batchId
                            + " must encode a non-blank " + field + " field");
        }
        return string.value();
    }

    /** Enforces exact original call id, name, and ordering at the given index. */
    private static void requireCallIdentity(
            ToolIntent intent, ToolResultFacts facts, String batchId, String label) {
        String expectedId = intent.toolCallId();
        String expectedName = intent.toolName();
        if (!expectedId.equals(facts.toolCallId())) {
            throw JaException.invalidArgument(
                    "Out-of-order or mismatched " + label + " toolCallId at index "
                            + intent.callIndex() + " for batch " + batchId
                            + ": expected '" + expectedId + "'");
        }
        if (!expectedName.equals(facts.toolName())) {
            throw JaException.invalidArgument(
                    "Mismatched " + label + " toolName for call '" + expectedId
                            + "' in batch " + batchId);
        }
    }

    /** Minimal persisted tool-result facts needed for closure validation. */
    private record ToolResultFacts(String toolCallId, String toolName, boolean isError) {
    }
}
