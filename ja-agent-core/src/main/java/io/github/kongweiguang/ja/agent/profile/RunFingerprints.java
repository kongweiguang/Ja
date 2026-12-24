/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunOptions;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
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
    private static final String PROFILE_V2_DOMAIN = "ja-fp:profile:v2";
    private static final String PROFILE_V3_DOMAIN = "ja-fp:profile:v3";
    private static final String REQUEST_DOMAIN = "ja-fp:request:v2";
    private static final String CHILD_DOMAIN = "ja-fp:child:v2";
    private static final String CALLER_REQUEST_DOMAIN = "ja-fp:caller-request:v1";
    private static final String CALLER_CHILD_DOMAIN = "ja-fp:caller-child:v1";

    private RunFingerprints() {
    }

    /**
     * Computes the legacy v2 profile fingerprint with its original domain, labels, and field order.
     *
     * <p>This method is intentionally byte-for-byte compatible with the pre-dynamic-profile
     * algorithm; new fields are deliberately excluded so old recovery bindings remain verifiable.
     */
    public static String profileV2(RunProfile profile) {
        Objects.requireNonNull(profile, "profile");
        MessageDigest digest = sha256();
        writeString(digest, "domain", PROFILE_V2_DOMAIN);
        writeProfileV2Fields(digest, profile);
        return hex(digest);
    }

    /**
     * Computes the v3 profile fingerprint covering every v2 field plus dynamic profile ceilings.
     *
     * <p>Human-readable labels ({@code displayName}, {@code description}) remain excluded so
     * cosmetic metadata edits do not invalidate recovery bindings. All collections are sorted and
     * all nullable values have explicit markers, making the digest stable across insertion order.
     */
    public static String profile(RunProfile profile) {
        Objects.requireNonNull(profile, "profile");
        MessageDigest digest = sha256();
        writeString(digest, "domain", PROFILE_V3_DOMAIN);
        writeProfileV2Fields(digest, profile);
        writeString(digest, "version", profile.version());
        writeAccessScope(digest, "toolScope", profile.toolScope());
        writeAccessScope(digest, "mcpServerScope", profile.mcpServerScope());
        writeContextPolicy(digest, "contextPolicy", profile.contextPolicy());
        writeApprovalConstraints(
                digest, "approvalConstraints", profile.approvalConstraints());
        writeNullableInt(digest, "maxTurns", profile.maxTurns());
        return hex(digest);
    }

    /** Writes exactly the fields and labels used by the legacy v2 profile algorithm. */
    private static void writeProfileV2Fields(MessageDigest digest, RunProfile profile) {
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
    }

    /** Returns whether either the current v3 or legacy v2 profile fingerprint matches. */
    public static boolean matches(RunProfile profile, String expectedFingerprint) {
        Objects.requireNonNull(profile, "profile");
        return expectedFingerprint != null
                && (profile(profile).equals(expectedFingerprint)
                        || profileV2(profile).equals(expectedFingerprint));
    }

    /**
     * Matches a snapshot according to its declared fingerprint version, rejecting unknown versions,
     * version drift, and dynamic fields which a legacy v2 snapshot cannot represent safely.
     */
    public static boolean matches(RunProfile profile, RunProfileSnapshot snapshot) {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(snapshot, "snapshot");
        if (!profile.version().equals(snapshot.version())) {
            return false;
        }
        if ("v2".equals(snapshot.fingerprintVersion())) {
            // v2 cannot represent deny-all or any of the newer policy fields. Accepting a v2
            // fingerprint for such a profile would silently discard the very revocation or
            // constraint which recovery is supposed to enforce.
            if (hasDynamicFieldsOutsideV2(profile) || hasDynamicFieldsOutsideV2(snapshot)) {
                return false;
            }
            return profileV2(profile).equals(snapshot.fingerprint());
        }
        if ("v3".equals(snapshot.fingerprintVersion())) {
            return profile(profile).equals(snapshot.fingerprint());
        }
        return false;
    }

    /** Returns whether a profile or snapshot contains semantics which legacy v2 cannot encode. */
    private static boolean hasDynamicFieldsOutsideV2(RunProfile profile) {
        return profile.contextPolicy() != null
                || !profile.approvalConstraints().isEmpty()
                || profile.maxTurns() != null
                || profile.toolScope().isNone()
                || profile.mcpServerScope().isNone();
    }

    /** Returns whether a snapshot contains semantics which legacy v2 cannot encode. */
    private static boolean hasDynamicFieldsOutsideV2(RunProfileSnapshot snapshot) {
        return snapshot.contextPolicy() != null
                || !snapshot.approvalConstraints().isEmpty()
                || snapshot.maxTurns() != null
                || snapshot.toolScope().isNone()
                || snapshot.mcpServerScope().isNone();
    }

    /**
     * Computes a caller-only request fingerprint independent of subsequent profile hot-updates.
     *
     * <p>Null options/output/metadata normalize to their empty counterparts. The digest covers
     * every caller-supplied execution option, output identity, message content, and sorted metadata
     * while deliberately excluding the registered profile and wall-clock message timestamps.
     */
    public static String callerRequest(
            String requestedProfileId,
            RunOptions options,
            OutputProgress output,
            UserMessage message,
            Map<String, String> metadata) {
        Objects.requireNonNull(message, "message");
        RunOptions effectiveOptions = options == null ? RunOptions.empty() : options;
        OutputProgress effectiveOutput = output == null ? OutputProgress.none() : output;
        Map<String, String> effectiveMetadata = metadata == null ? Map.of() : metadata;

        MessageDigest digest = sha256();
        writeString(digest, "domain", CALLER_REQUEST_DOMAIN);
        writeString(digest, "requestedProfileId", requestedProfileId);
        writeNullableModelRef(digest, "options.model", effectiveOptions.model());
        writeEnum(digest, "options.thinkingLevel", effectiveOptions.thinkingLevel());
        writeNullableDouble(digest, "options.temperature", effectiveOptions.temperature());
        writeNullableInt(digest, "options.maxTokens", effectiveOptions.maxTokens());
        writeNullableBudget(digest, "options.budget", effectiveOptions.budget());
        writeNullableSortedStrings(
                digest, "options.toolAllowlist", effectiveOptions.toolAllowlist());
        writeNullableCachePolicy(digest, "options.cachePolicy", effectiveOptions.cachePolicy());
        writeNullableSortedMap(digest, "options.metadata", effectiveOptions.metadata());
        writeString(digest, "output.contractId", effectiveOutput.contractId());
        writeString(digest, "output.contractFingerprint", effectiveOutput.contractFingerprint());
        writeUserMessage(digest, "message", message);
        writeSortedMap(digest, "metadata", effectiveMetadata);
        return hex(digest);
    }

    /**
     * Computes a caller-only child request fingerprint independent of profile content changes.
     *
     * <p>All execution-affecting fields on {@link ChildRunRequest} are covered, including parent
     * identity, context inheritance, background summary, output contract identity, and task content
     * blocks. The caller's {@code operationKey} is deliberately excluded: it names the idempotency
     * binding and must not change when the same logical request is retried.
     */
    public static String callerChild(RunKey parent, ChildRunRequest<?> request) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(request, "request");
        MessageDigest digest = sha256();
        writeString(digest, "domain", CALLER_CHILD_DOMAIN);
        writeString(digest, "parent.tenantId", parent.tenantId());
        writeString(digest, "parent.userId", parent.userId());
        writeString(digest, "parent.sessionId", parent.sessionId());
        writeString(digest, "parent.runId", parent.runId());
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

    /**
     * Encodes a frozen snapshot, retaining the old request/child byte path for legacy-equivalent
     * snapshots and appending every dynamic field for snapshots that actually use v3 semantics.
     *
     * <p>Wave B1 cannot change {@code AgentSession}'s legacy constructor call yet. Treating a
     * snapshot whose scopes are exactly its legacy allowlist projections, and whose other new
     * fields are empty, as legacy-compatible keeps duplicate-request idempotency stable during
     * that transition. Explicit NONE, context, approval, turn, or unknown-version state always
     * takes the complete v3 path instead of being silently discarded.
     */
    private static void writeSnapshot(
            MessageDigest digest, String label, RunProfileSnapshot snapshot) {
        writeSnapshotLegacyFields(digest, label, snapshot);
        if (isLegacyCompatibleSnapshot(snapshot)) {
            return;
        }
        writeAccessScope(digest, label + ".toolScope", snapshot.toolScope());
        writeAccessScope(digest, label + ".mcpServerScope", snapshot.mcpServerScope());
        writeContextPolicy(digest, label + ".contextPolicy", snapshot.contextPolicy());
        writeApprovalConstraints(
                digest, label + ".approvalConstraints", snapshot.approvalConstraints());
        writeNullableInt(digest, label + ".maxTurns", snapshot.maxTurns());
        writeString(digest, label + ".fingerprintVersion", snapshot.fingerprintVersion());
    }

    /** Writes the original seventeen snapshot fields in their original order. */
    private static void writeSnapshotLegacyFields(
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

    /** Returns whether all dynamic fields are exactly representable by the legacy snapshot shape. */
    private static boolean isLegacyCompatibleSnapshot(RunProfileSnapshot snapshot) {
        return ("v2".equals(snapshot.fingerprintVersion())
                        || "v3".equals(snapshot.fingerprintVersion()))
                && snapshot.toolScope().equals(
                        AccessScope.fromLegacyAllowlist(snapshot.allowedTools()))
                && snapshot.mcpServerScope().equals(
                        AccessScope.fromLegacyAllowlist(snapshot.mcpServerIds()))
                && snapshot.contextPolicy() == null
                && snapshot.approvalConstraints().isEmpty()
                && snapshot.maxTurns() == null;
    }

    /** Writes an explicit scope mode and its sorted ids, retaining ALL/NONE/ONLY distinctions. */
    private static void writeAccessScope(
            MessageDigest digest, String label, AccessScope scope) {
        Objects.requireNonNull(scope, label);
        writeString(digest, label + ".mode", scope.mode().name());
        writeSortedStrings(digest, label + ".allowedIds", scope.allowedIds());
    }

    /** Writes every context policy and nested context budget field with an explicit null marker. */
    private static void writeContextPolicy(
            MessageDigest digest, String label, ContextPolicy policy) {
        if (policy == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeContextBudget(digest, label + ".budget", policy.budget());
        writeBoolean(digest, label + ".autoEnabled", policy.autoEnabled());
        writeInt(digest, label + ".safetyMarginTokens", policy.safetyMarginTokens());
        writeInt(digest, label + ".keepRecentTokens", policy.keepRecentTokens());
        writeNullableDouble(digest, label + ".targetUtilization", policy.targetUtilization());
        writeInt(digest, label + ".protectedToolTokens", policy.protectedToolTokens());
        writeInt(digest, label + ".maxSummaryTokens", policy.maxSummaryTokens());
        writeInt(digest, label + ".maxSummaryCalls", policy.maxSummaryCalls());
        writeBoolean(
                digest, label + ".observationPruningEnabled", policy.observationPruningEnabled());
        writeBoolean(
                digest, label + ".overflowRecoveryEnabled", policy.overflowRecoveryEnabled());
        writeInt(
                digest,
                label + ".maxOverflowRecoveryAttempts",
                policy.maxOverflowRecoveryAttempts());
    }

    /** Writes all four context-window budget fields used by compaction decisions. */
    private static void writeContextBudget(
            MessageDigest digest, String label, ContextBudget budget) {
        Objects.requireNonNull(budget, label);
        writeInt(digest, label + ".contextWindowTokens", budget.contextWindowTokens());
        writeInt(digest, label + ".outputReserveTokens", budget.outputReserveTokens());
        writeNullableDouble(
                digest, label + ".autoCompactThreshold", budget.autoCompactThreshold());
        writeInt(digest, label + ".keepRecentTurns", budget.keepRecentTurns());
    }

    /** Writes approval defaults, sorted overrides/tools, and the optional caller revision. */
    private static void writeApprovalConstraints(
            MessageDigest digest, String label, ApprovalConstraints constraints) {
        if (constraints == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeDuration(digest, label + ".timeout", constraints.timeout());
        writeInt(digest, label + ".toolTimeouts.size", constraints.toolTimeouts().size());
        int index = 0;
        for (Map.Entry<String, Duration> entry :
                new TreeMap<>(constraints.toolTimeouts()).entrySet()) {
            String prefix = label + ".toolTimeouts[" + index + "]";
            writeString(digest, prefix + ".tool", entry.getKey());
            writeDuration(digest, prefix + ".timeout", entry.getValue());
            index++;
        }
        writeSortedStrings(digest, label + ".requiredTools", constraints.requiredTools());
        writeString(digest, label + ".revision", constraints.revision());
    }

    /** Writes a nullable model with a presence marker so null and a real route stay distinct. */
    private static void writeNullableModelRef(
            MessageDigest digest, String label, ModelRef model) {
        if (model == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeModelRef(digest, label, model);
    }

    /** Writes a nullable budget without confusing an absent override with an unlimited budget. */
    private static void writeNullableBudget(
            MessageDigest digest, String label, RunBudget budget) {
        if (budget == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeBudget(digest, label, budget);
    }

    /** Writes a nullable cache policy with an explicit presence marker. */
    private static void writeNullableCachePolicy(
            MessageDigest digest, String label, PromptCachePolicy policy) {
        if (policy == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeCachePolicy(digest, label, policy);
    }

    /** Writes a nullable string collection while preserving null versus empty override semantics. */
    private static void writeNullableSortedStrings(
            MessageDigest digest, String label, Collection<String> values) {
        if (values == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeSortedStrings(digest, label, values);
    }

    /** Writes a nullable string map while preserving null versus empty metadata semantics. */
    private static void writeNullableSortedMap(
            MessageDigest digest, String label, Map<String, String> values) {
        if (values == null) {
            writeNull(digest, label);
            return;
        }
        writePresent(digest, label);
        writeSortedMap(digest, label, values);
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
