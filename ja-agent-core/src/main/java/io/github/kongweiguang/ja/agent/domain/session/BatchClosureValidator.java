/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Shared frozen-batch closure validator used by every store implementation before committing
 * tool results or cancellation entries.
 *
 * <p>Validation inspects the persisted message JSON directly so attachment references never require
 * binary materialization. Exactly one original-order {@code tool-result} entry must exist for every
 * frozen call, preserving its tool-call identity and name, and calls which were rejected, denied,
 * expired, or cancelled must be recorded as explicit error results.
 *
 * @author kongweiguang
 */
public final class BatchClosureValidator {
    /** Prevents instantiation of this stateless validator. */
    private BatchClosureValidator() {
    }

    /**
     * Verifies that completion tool-result entries close the frozen batch in exact original order.
     *
     * @param batch frozen suspended tool batch owning the immutable calls and approvals
     * @param resolutions terminal approval decisions effective for the claim
     * @param toolResultEntries submitted session entries closing the batch
     * @param optionalResolver optional attachment resolver; retained for store API symmetry, never
     *     needed because closure checks metadata JSON only
     */
    public static void validateCompletion(
            SuspendedToolBatch batch,
            List<ApprovalResolution> resolutions,
            List<SessionEntry> toolResultEntries,
            AttachmentResolver optionalResolver) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(resolutions, "resolutions");
        List<SessionEntry> entries = requireEntryList(toolResultEntries, "tool result");
        List<FrozenToolCall> calls = batch.calls();
        if (entries.size() != calls.size()) {
            throw JaException.invalidArgument(
                    "Tool result count " + entries.size() + " does not match frozen call count "
                            + calls.size() + " for approval batch " + batch.batchId());
        }
        Map<String, ApprovalResolution> resolutionsById = indexResolutions(resolutions, batch.batchId());
        for (int index = 0; index < calls.size(); index++) {
            FrozenToolCall frozen = calls.get(index);
            ToolResultFacts facts = toolResultFacts(entries.get(index), index, batch.batchId());
            requireCallIdentity(frozen, facts, batch.batchId(), "tool result");
            ApprovalResolution resolution = null;
            if (frozen.disposition() == FrozenCallDisposition.REQUIRE_APPROVAL) {
                resolution = resolutionsById.get(frozen.approvalId());
                if (resolution == null) {
                    throw JaException.invalidArgument(
                            "Missing approval resolution '" + frozen.approvalId()
                                    + "' while closing call " + frozen.originalCall().id()
                                    + " for approval batch " + batch.batchId());
                }
            }
            boolean mandatoryError = frozen.disposition() == FrozenCallDisposition.IMMEDIATE_ERROR
                    || (resolution != null
                            && (resolution.decision() == ApprovalDecision.DENY
                                    || resolution.decision() == ApprovalDecision.EXPIRED));
            if (mandatoryError && !facts.isError()) {
                throw JaException.invalidArgument(
                        "Frozen call " + frozen.originalCall().id() + " disposition "
                                + frozen.disposition() + " requires an error tool result in approval batch "
                                + batch.batchId());
            }
        }
    }

    /**
     * Verifies that cancellation entries close every frozen call in original order as explicit
     * unexecuted error results.
     *
     * @param batch frozen suspended tool batch owning the immutable calls
     * @param cancellationEntries submitted session entries closing the cancelled batch
     */
    public static void validateCancellation(
            SuspendedToolBatch batch, List<SessionEntry> cancellationEntries) {
        Objects.requireNonNull(batch, "batch");
        List<SessionEntry> entries = requireEntryList(cancellationEntries, "cancellation");
        List<FrozenToolCall> calls = batch.calls();
        if (entries.size() != calls.size()) {
            throw JaException.invalidArgument(
                    "Cancellation result count " + entries.size() + " does not match frozen call count "
                            + calls.size() + " for approval batch " + batch.batchId());
        }
        for (int index = 0; index < calls.size(); index++) {
            FrozenToolCall frozen = calls.get(index);
            ToolResultFacts facts = toolResultFacts(entries.get(index), index, batch.batchId());
            requireCallIdentity(frozen, facts, batch.batchId(), "cancellation result");
            if (!facts.isError()) {
                throw JaException.invalidArgument(
                        "Cancellation result for call " + frozen.originalCall().id()
                                + " must record isError=true in approval batch " + batch.batchId());
            }
        }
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

    /** Indexes resolutions by approval identity and rejects duplicate conflicting entries. */
    private static Map<String, ApprovalResolution> indexResolutions(
            List<ApprovalResolution> resolutions, String batchId) {
        Map<String, ApprovalResolution> indexed = new LinkedHashMap<>();
        for (ApprovalResolution resolution : resolutions) {
            if (resolution == null) {
                throw JaException.invalidArgument(
                        "Approval resolutions cannot contain null for batch " + batchId);
            }
            if (indexed.putIfAbsent(resolution.approvalId(), resolution) != null) {
                throw JaException.invalidArgument(
                        "Duplicate approval resolution '" + resolution.approvalId()
                                + "' for approval batch " + batchId);
            }
        }
        return indexed;
    }

    /** Extracts the minimal tool-result metadata from persisted JSON without loading attachments. */
    private static ToolResultFacts toolResultFacts(
            SessionEntry entry, int index, String batchId) {
        if (entry.type() != EntryType.MESSAGE) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of approval batch " + batchId
                            + " must be a MESSAGE entry");
        }
        if (!(entry.payload() instanceof JsonObject payload)) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of approval batch " + batchId
                            + " must contain a JSON object message payload");
        }
        JsonValue type = payload.get("type");
        if (!(type instanceof JsonString typeString) || !"tool-result".equals(typeString.value())) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of approval batch " + batchId
                            + " must encode a tool-result message");
        }
        String toolCallId = stringField(payload, "toolCallId", index, batchId);
        String toolName = stringField(payload, "toolName", index, batchId);
        JsonValue error = payload.get("isError");
        if (!(error instanceof JsonBoolean booleanValue)) {
            throw JaException.invalidArgument(
                    "Entry at index " + index + " of approval batch " + batchId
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
                    "Entry at index " + index + " of approval batch " + batchId
                            + " must encode a non-blank " + field + " field");
        }
        return string.value();
    }

    /** Enforces exact original call id, name, and ordering at the given index. */
    private static void requireCallIdentity(
            FrozenToolCall frozen, ToolResultFacts facts, String batchId, String label) {
        String expectedId = frozen.originalCall().id();
        String expectedName = frozen.originalCall().name();
        if (!expectedId.equals(facts.toolCallId())) {
            throw JaException.invalidArgument(
                    "Out-of-order or mismatched " + label + " toolCallId at index "
                            + frozen.callIndex() + " for approval batch " + batchId
                            + ": expected '" + expectedId + "'");
        }
        if (!expectedName.equals(facts.toolName())) {
            throw JaException.invalidArgument(
                    "Mismatched " + label + " toolName for call '" + expectedId
                            + "' in approval batch " + batchId);
        }
    }

    /** Minimal persisted tool-result facts needed for closure validation. */
    private record ToolResultFacts(String toolCallId, String toolName, boolean isError) {
    }
}
