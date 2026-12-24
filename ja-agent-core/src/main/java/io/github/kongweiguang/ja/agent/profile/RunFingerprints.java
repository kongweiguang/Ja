/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Canonical SHA-256 fingerprint generator shared by profile registration, run admission, and
 * child-run idempotency checks.
 *
 * <p>All values use strict UTF-8 length-prefixed framing with explicit null/present markers so
 * delimiter collisions are impossible. Attachment payloads are digested before inclusion so raw
 * binary bodies never participate directly in fingerprint serialization.
 *
 * @author kongweiguang
 */
public final class RunFingerprints {
    private static final String PROFILE_DOMAIN = "ja-fp:profile:v2";
    private static final String REQUEST_DOMAIN = "ja-fp:request:v2";
    private static final String CHILD_DOMAIN = "ja-fp:child:v2";

    private RunFingerprints() {
    }

    /**
     * Computes the deterministic fingerprint of a registered {@link RunProfile} covering candidate
     * ordering, tool/MCP ceilings, policies, budget, default output contract, and prompt framing.
     *
     * <p>Human-readable labels ({@code displayName}, {@code description}) are excluded so cosmetic
     * metadata edits do not invalidate existing run recovery bindings.
     */
    public static String profile(RunProfile profile) {
        Objects.requireNonNull(profile, "profile");
        MessageDigest digest = sha256();
        writeString(digest, "domain", PROFILE_DOMAIN);
        writeString(digest, "id", profile.id());
        writeModelRef(digest, "defaultModel", profile.defaultModel());
        writeModels(digest, "candidateModels", profile.candidateModels());
        writeSortedStrings(digest, "allowedTools", profile.allowedTools());
        writeSortedStrings(digest, "mcpServerIds", profile.mcpServerIds());
        writeBudget(digest, "defaultBudget", profile.defaultBudget());
        writeToolExecutionPolicy(digest, "toolExecutionPolicy", profile.toolExecutionPolicy());
        writeLoopGuardPolicy(digest, "loopGuardPolicy", profile.loopGuardPolicy());
        writeCachePolicy(digest, "cachePolicy", profile.cachePolicy());
        writeEnum(digest, "thinkingLevel", profile.thinkingLevel());
        writeSubRunPolicy(digest, "subRunPolicy", profile.subRunPolicy());
        writeString(digest, "defaultOutputContractId", profile.defaultOutputContractId());
        writeString(digest, "systemPrompt", profile.systemPrompt());
        writePromptSections(digest, "promptSections", profile.promptSections());
        return hex(digest);
    }

    /**
     * Computes the deterministic idempotency fingerprint for a top-level run start request.
     *
     * <p>Effective sampling overrides ({@code maxTokens}, {@code temperature}), budget/cost
     * policies, output contract identity and fingerprint, message content (excluding wall-clock
     * timestamps), and sorted request metadata are all covered so changing any execution-affecting
     * parameter under the same {@code operationKey} fails fast with an idempotency conflict.
     */
    public static String request(
            RunProfileSnapshot snapshot,
            OutputProgress output,
            UserMessage message,
            Map<String, String> metadata) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(message, "message");
        OutputProgress effectiveOutput = output == null ? OutputProgress.none() : output;
        Map<String, String> effectiveMetadata = metadata == null ? Map.of() : metadata;

        MessageDigest digest = sha256();
        writeString(digest, "domain", REQUEST_DOMAIN);
        writeSnapshot(digest, "snapshot", snapshot);
        writeString(digest, "output.contractId", effectiveOutput.contractId());
        writeString(digest, "output.contractFingerprint", effectiveOutput.contractFingerprint());
        writeUserMessage(digest, "message", message);
        writeSortedMap(digest, "metadata", effectiveMetadata);
        return hex(digest);
    }

    /**
     * Computes the deterministic idempotency fingerprint for a child-run spawn request.
     *
     * <p>Covers parent identity, effective narrowed snapshot (including {@code maxTokens} and
     * {@code temperature}), context inheritance flag, optional background summary, output contract
     * identity/fingerprint, and task content blocks without wall-clock timestamps.
     */
    public static String child(
            RunKey parent, RunProfileSnapshot snapshot, ChildRunRequest<?> request) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(request, "request");

        MessageDigest digest = sha256();
        writeString(digest, "domain", CHILD_DOMAIN);
        writeString(digest, "parent.tenantId", parent.tenantId());
        writeString(digest, "parent.userId", parent.userId());
        writeString(digest, "parent.sessionId", parent.sessionId());
        writeString(digest, "parent.runId", parent.runId());
        writeSnapshot(digest, "snapshot", snapshot);
        writeString(digest, "request.profileId", request.profileId());
        writeBoolean(digest, "request.inheritContext", request.inheritContext());
        writeString(digest, "request.backgroundSummary", request.backgroundSummary());
        OutputContract<?> contract = request.output();
        writeString(digest, "request.output.id", contract == null ? null : contract.id());
        writeString(
                digest,
                "request.output.fingerprint",
                contract == null ? null : contract.fingerprint());
        writeUserMessage(digest, "request.task", request.task());
        return hex(digest);
    }

    /** Encodes every effective field of a frozen profile snapshot in canonical order. */
    private static void writeSnapshot(
            MessageDigest digest, String label, RunProfileSnapshot snapshot) {
        writeString(digest, label + ".profileId", snapshot.profileId());
        writeString(digest, label + ".version", snapshot.version());
        writeString(digest, label + ".fingerprint", snapshot.fingerprint());
        writeModelRef(digest, label + ".defaultModel", snapshot.defaultModel());
        writeModels(digest, label + ".candidateModels", snapshot.candidateModels());
        writeSortedStrings(digest, label + ".allowedTools", snapshot.allowedTools());
        writeSortedStrings(digest, label + ".mcpServerIds", snapshot.mcpServerIds());
        writeBudget(digest, label + ".budget", snapshot.budget());
        writeToolExecutionPolicy(
                digest, label + ".toolExecutionPolicy", snapshot.toolExecutionPolicy());
        writeLoopGuardPolicy(digest, label + ".loopGuardPolicy", snapshot.loopGuardPolicy());
        writeCachePolicy(digest, label + ".cachePolicy", snapshot.cachePolicy());
        writeEnum(digest, label + ".thinkingLevel", snapshot.thinkingLevel());
        writeSubRunPolicy(digest, label + ".subRunPolicy", snapshot.subRunPolicy());
        writeString(digest, label + ".outputContractId", snapshot.outputContractId());
        writeNullableInt(digest, label + ".maxTokens", snapshot.maxTokens());
        writeNullableDouble(digest, label + ".temperature", snapshot.temperature());
    }

    private static void writeModelRef(MessageDigest digest, String label, ModelRef model) {
        writeString(digest, label + ".provider", model.provider());
        writeString(digest, label + ".api", model.api());
        writeString(digest, label + ".model", model.model());
        writeString(digest, label + ".endpoint", model.endpoint().toString());
        writeString(digest, label + ".credentialId", model.credentialId());
        writeCompatibility(digest, label + ".compatibility", model.compatibility());
        writeCapabilities(digest, label + ".capabilities", model.capabilities());
    }

    /**
     * Hashes compatibility flags, sorted {@code extraHeaders} entries (key and value digested via
     * SHA-256 so plaintext values never leak), and canonicalized {@code extraBodyParams} so
     * fingerprints align with {@code RecoveryValidator}'s {@code ModelRef.equals()}.
     */
    private static void writeCompatibility(
            MessageDigest digest, String label, CompatibilityProfile compatibility) {
        if (compatibility == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeBoolean(digest, label + ".useDeveloperRole", compatibility.useDeveloperRole());
        writeBoolean(digest, label + ".supportsStreamUsage", compatibility.supportsStreamUsage());
        writeBoolean(
                digest, label + ".supportsReasoningEffort", compatibility.supportsReasoningEffort());
        writeString(digest, label + ".reasoningContentField", compatibility.reasoningContentField());
        writeSortedMap(digest, label + ".extraHeaders", compatibility.extraHeaders());
        writeCanonicalMap(digest, label + ".extraBodyParams", compatibility.extraBodyParams());
    }

    /** Hashes model capability flags, modalities, MIME allow-list, and attachment limits. */
    private static void writeCapabilities(
            MessageDigest digest, String label, ModelCapabilities capabilities) {
        if (capabilities == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeBoolean(digest, label + ".tools", capabilities.tools());
        writeBoolean(digest, label + ".nativeJsonSchema", capabilities.nativeJsonSchema());
        writeBoolean(
                digest,
                label + ".nativeJsonSchemaWithTools",
                capabilities.nativeJsonSchemaWithTools());
        writeBoolean(digest, label + ".namedToolChoice", capabilities.namedToolChoice());
        List<String> modalities = capabilities.inputModalities().stream()
                .map(MediaModality::name)
                .sorted()
                .toList();
        writeSortedStrings(digest, label + ".inputModalities", modalities);
        writeSortedStrings(digest, label + ".allowedMimeTypes", capabilities.allowedMimeTypes());
        AttachmentLimits limits = capabilities.attachmentLimits();
        if (limits == null) {
            writeNull(digest, label + ".attachmentLimits");
        } else {
            writePresent(digest, label + ".attachmentLimits");
            writeLong(digest, label + ".attachmentLimits.maxFileBytes", limits.maxFileBytes());
            writeLong(digest, label + ".attachmentLimits.maxRequestBytes", limits.maxRequestBytes());
            writeInt(
                    digest,
                    label + ".attachmentLimits.maxAttachmentsPerMessage",
                    limits.maxAttachmentsPerMessage());
            writeInt(
                    digest,
                    label + ".attachmentLimits.maxAttachmentsPerRequest",
                    limits.maxAttachmentsPerRequest());
            writeSortedStrings(
                    digest, label + ".attachmentLimits.allowedMimeTypes", limits.allowedMimeTypes());
        }
    }

    /** Encodes a string-keyed map with sorted keys and canonical scalar/nested values. */
    private static void writeCanonicalMap(
            MessageDigest digest, String label, Map<?, ?> map) {
        if (map == null) {
            writeNull(digest, label);
            return;
        }
        TreeMap<String, Object> sorted = new TreeMap<>();
        map.forEach((key, value) -> sorted.put(String.valueOf(key), value));
        writeInt(digest, label + ".size", sorted.size());
        for (Map.Entry<String, Object> entry : sorted.entrySet()) {
            writeString(digest, label + ".k", entry.getKey());
            writeCanonicalValue(digest, label + ".v", entry.getValue());
        }
    }

    /** Canonicalizes arbitrary JSON-compatible values so numeric wrappers hash identically. */
    private static void writeCanonicalValue(MessageDigest digest, String label, Object value) {
        if (value instanceof JsonValue jsonValue) {
            writeCanonicalValue(digest, label, jsonValue.toJava());
            return;
        }
        if (value == null) {
            writeNull(digest, label);
            return;
        }
        if (value instanceof String text) {
            writeString(digest, label + ".s", text);
            return;
        }
        if (value instanceof Boolean bool) {
            writeBoolean(digest, label + ".b", bool);
            return;
        }
        if (value instanceof Number number) {
            BigDecimal decimal = number instanceof BigDecimal bd
                    ? bd
                    : (number instanceof Integer
                            || number instanceof Long
                            || number instanceof Short
                            || number instanceof Byte
                            ? BigDecimal.valueOf(number.longValue())
                            : new BigDecimal(number.toString()));
            String canonical = decimal.compareTo(BigDecimal.ZERO) == 0
                    ? "0"
                    : decimal.stripTrailingZeros().toPlainString();
            writeString(digest, label + ".n", canonical);
            return;
        }
        if (value instanceof Map<?, ?> map) {
            writeString(digest, label + ".t", "map");
            writeCanonicalMap(digest, label, map);
            return;
        }
        if (value instanceof Collection<?> collection) {
            writeString(digest, label + ".t", "list");
            writeInt(digest, label + ".size", collection.size());
            int index = 0;
            for (Object item : collection) {
                writeCanonicalValue(digest, label + "[" + index + "]", item);
                index++;
            }
            return;
        }
        writeString(digest, label + ".o", String.valueOf(value));
    }

    private static void writeModels(MessageDigest digest, String label, List<ModelRef> models) {
        writeInt(digest, label + ".size", models.size());
        for (int index = 0; index < models.size(); index++) {
            writeModelRef(digest, label + "[" + index + "]", models.get(index));
        }
    }

    private static void writeBudget(MessageDigest digest, String label, RunBudget budget) {
        writeNullableInt(digest, label + ".maxModelCalls", budget.maxModelCalls());
        writeNullableInt(digest, label + ".maxToolCalls", budget.maxToolCalls());
        writeNullableLong(digest, label + ".maxInputTokens", budget.maxInputTokens());
        writeNullableLong(digest, label + ".maxOutputTokens", budget.maxOutputTokens());
        writeNullableLong(digest, label + ".maxTotalTokens", budget.maxTotalTokens());
        writeDuration(digest, label + ".maxActiveDuration", budget.maxActiveDuration());
        writeInstant(digest, label + ".deadline", budget.deadline());
        writeMoney(digest, label + ".maxCost", budget.maxCost());
        writeEnum(digest, label + ".costPolicy", budget.costPolicy());
        writeEnum(digest, label + ".effectiveCostPolicy", budget.effectiveCostPolicy());
    }

    private static void writeToolExecutionPolicy(
            MessageDigest digest, String label, ToolExecutionPolicy policy) {
        writeDuration(digest, label + ".timeout", policy.timeout());
        writeEnum(digest, label + ".mode", policy.mode());
        writeInt(digest, label + ".maxConcurrent", policy.maxConcurrent());
        writeInt(digest, label + ".maxReplayAttempts", policy.maxReplayAttempts());
    }

    private static void writeLoopGuardPolicy(
            MessageDigest digest, String label, LoopGuardPolicy policy) {
        writeBoolean(digest, label + ".enabled", policy.enabled());
        writeInt(digest, label + ".windowSize", policy.windowSize());
        writeInt(digest, label + ".repeatThreshold", policy.repeatThreshold());
        writeInt(
                digest,
                label + ".consecutiveFailureThreshold",
                policy.consecutiveFailureThreshold());
        writeSortedStrings(digest, label + ".exemptTools", policy.exemptTools());
    }

    private static void writeCachePolicy(
            MessageDigest digest, String label, PromptCachePolicy policy) {
        writeEnum(digest, label + ".mode", policy.mode());
        writeString(digest, label + ".cacheKey", policy.cacheKey());
        writeString(digest, label + ".retention", policy.retention());
        writeBoolean(digest, label + ".cacheSystemPrompt", policy.cacheSystemPrompt());
        writeBoolean(digest, label + ".cacheTools", policy.cacheTools());
        writeBoolean(
                digest, label + ".cacheHistoryBreakpoint", policy.cacheHistoryBreakpoint());
    }

    private static void writeSubRunPolicy(
            MessageDigest digest, String label, SubRunPolicy policy) {
        writeInt(digest, label + ".maxDepth", policy.maxDepth());
        writeInt(digest, label + ".maxConcurrentChildren", policy.maxConcurrentChildren());
        writeBoolean(digest, label + ".inheritAttachments", policy.inheritAttachments());
        writeSortedStrings(digest, label + ".allowedTools", policy.allowedTools());
    }

    private static void writePromptSections(
            MessageDigest digest, String label, List<PromptSection> sections) {
        writeInt(digest, label + ".size", sections.size());
        for (int index = 0; index < sections.size(); index++) {
            PromptSection section = sections.get(index);
            String prefix = label + "[" + index + "]";
            writeString(digest, prefix + ".name", section.name());
            writeInt(digest, prefix + ".order", section.order());
            writeString(digest, prefix + ".content", section.content());
        }
    }

    /** Encodes message blocks deterministically while omitting wall-clock timestamps and raw bytes. */
    private static void writeUserMessage(
            MessageDigest digest, String label, UserMessage message) {
        List<ContentBlock> blocks = message.content();
        writeInt(digest, label + ".blocks", blocks.size());
        for (int index = 0; index < blocks.size(); index++) {
            String prefix = label + ".block[" + index + "]";
            ContentBlock block = blocks.get(index);
            switch (block) {
                case TextContent text -> {
                    writeString(digest, prefix + ".kind", "text");
                    writeString(digest, prefix + ".text", text.text());
                    writeString(digest, prefix + ".signature", text.textSignature());
                }
                case ThinkingContent thinking -> {
                    writeString(digest, prefix + ".kind", "thinking");
                    writeString(digest, prefix + ".thinking", thinking.thinking());
                    writeString(digest, prefix + ".signature", thinking.thinkingSignature());
                    writeBoolean(digest, prefix + ".redacted", thinking.redacted());
                }
                case ToolCall toolCall -> {
                    writeString(digest, prefix + ".kind", "tool_call");
                    writeString(digest, prefix + ".id", toolCall.id());
                    writeString(digest, prefix + ".name", toolCall.name());
                    writeString(
                            digest,
                            prefix + ".arguments",
                            toolCall.arguments() == null
                                    ? null
                                    : StructuredOutputJson.canonical(toolCall.arguments()));
                    writeString(digest, prefix + ".argumentsError", toolCall.argumentsError());
                }
                case AttachmentContent attachment -> {
                    writeString(digest, prefix + ".kind", "attachment");
                    writeEnum(digest, prefix + ".modality", attachment.modality());
                    writeString(digest, prefix + ".mimeType", attachment.mimeType());
                    if (attachment instanceof DocumentContent document) {
                        writeString(digest, prefix + ".fileName", document.fileName());
                    } else if (attachment instanceof ImageContent) {
                        writeString(digest, prefix + ".fileName", null);
                    }
                    // Digest attachment payload rather than feeding raw base64 directly.
                    writeString(digest, prefix + ".payloadSha256", sha256Hex(attachment.base64Data()));
                }
            }
        }
    }

    private static void writeSortedStrings(
            MessageDigest digest, String label, Collection<String> values) {
        List<String> sorted = values.stream().sorted().toList();
        writeInt(digest, label + ".size", sorted.size());
        for (int index = 0; index < sorted.size(); index++) {
            writeString(digest, label + "[" + index + "]", sorted.get(index));
        }
    }

    private static void writeSortedMap(
            MessageDigest digest, String label, Map<String, String> values) {
        TreeMap<String, String> sorted = new TreeMap<>(values);
        writeInt(digest, label + ".size", sorted.size());
        for (Map.Entry<String, String> entry : sorted.entrySet()) {
            writeString(digest, label + ".k", entry.getKey());
            writeString(digest, label + ".v", entry.getValue());
        }
    }

    private static void writeMoney(MessageDigest digest, String label, MoneyAmount money) {
        if (money == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeString(digest, label + ".amount", money.amount().stripTrailingZeros().toPlainString());
        writeString(digest, label + ".currency", money.currency());
    }

    private static void writeDuration(MessageDigest digest, String label, Duration duration) {
        if (duration == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeLong(digest, label + ".seconds", duration.getSeconds());
        writeInt(digest, label + ".nanos", duration.getNano());
    }

    private static void writeInstant(MessageDigest digest, String label, Instant instant) {
        if (instant == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeLong(digest, label + ".epochSecond", instant.getEpochSecond());
        writeInt(digest, label + ".nano", instant.getNano());
    }

    private static void writeEnum(MessageDigest digest, String label, Enum<?> value) {
        writeString(digest, label, value == null ? null : value.name());
    }

    private static void writeNullableInt(MessageDigest digest, String label, Integer value) {
        if (value == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeInt(digest, label + ".val", value);
    }

    private static void writeNullableLong(MessageDigest digest, String label, Long value) {
        if (value == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeLong(digest, label + ".val", value);
    }

    private static void writeNullableDouble(MessageDigest digest, String label, Double value) {
        if (value == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        // Normalize -0.0 to +0.0 so numerically equal sampling temperatures hash identically.
        double normalized = value == 0.0 ? 0.0 : value;
        writeLong(digest, label + ".bits", Double.doubleToLongBits(normalized));
    }

    private static void writeBoolean(MessageDigest digest, String label, boolean value) {
        writeRawLabel(digest, label);
        digest.update((byte) (value ? 1 : 0));
    }

    private static void writeInt(MessageDigest digest, String label, int value) {
        writeRawLabel(digest, label);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static void writeLong(MessageDigest digest, String label, long value) {
        writeRawLabel(digest, label);
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(value).array());
    }

    private static void writeString(MessageDigest digest, String label, String value) {
        if (value == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static void writeNull(MessageDigest digest, String label) {
        writeRawLabel(digest, label);
        digest.update((byte) 0);
    }

    private static void writePresent(MessageDigest digest, String label) {
        writeRawLabel(digest, label);
        digest.update((byte) 1);
    }

    private static void writeRawLabel(MessageDigest digest, String label) {
        byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String sha256Hex(String value) {
        MessageDigest digest = sha256();
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        return hex(digest);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    private static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }
}
