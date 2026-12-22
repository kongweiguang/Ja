/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.context.ObservationPruner;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionReadView;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-session coordinator for context accounting, provider usage anchoring, self-calibration,
 * fixed-overhead validation, and request-local Tier-1 observation pruning.
 *
 * <p>All mutable state is confined to lock-free atomic references so idle reads, concurrent
 * diagnostics, and loop measurements never contend on the session lifecycle monitor.
 *
 * @author kongweiguang
 */
public final class ContextManager {
    private static final double MIN_CALIBRATION_RATIO = 1.0;
    private static final double MAX_CALIBRATION_RATIO = 2.5;
    private static final double CALIBRATION_EMA_ALPHA = 0.3;
    private static final long MIN_CALIBRATION_SAMPLE_TOKENS = 256L;
    private static final long MESSAGE_OVERHEAD = 4L;
    private static final long BLOCK_OVERHEAD = 2L;
    private static final long TOOL_CALL_OVERHEAD = 6L;
    private static final int DEFAULT_PRUNE_PREVIEW_CHARS = 1_200;

    private final TokenEstimator estimator;
    private final ContextProjection projection = new ContextProjection();
    private final ObservationPruner observationPruner = new ObservationPruner();
    private final AtomicReference<UsageAnchor> usageAnchor = new AtomicReference<>();
    private final AtomicReference<Double> calibrationRatio = new AtomicReference<>(1.0);

    /**
     * Last observed provider prompt token count tied to a specific request shape and history tip.
     */
    public record UsageAnchor(
            String modelKey,
            String requestFingerprint,
            String coveredEntryId,
            long coveredEntryCount,
            long measuredInputTokens,
            String latestCompactionId) {
    }

    /**
     * Request metadata captured immediately before calling a provider so usage recorded on return
     * binds to the exact prompt, tools, and history prefix that were measured.
     */
    public record AnchorBasis(
            String requestFingerprint,
            String coveredEntryId,
            long coveredEntryCount,
            String latestCompactionId,
            long rawEstimatedInputTokens) {
    }

    /** Outcome of a request-local Tier-1 observation pruning pass. */
    public record PruneStep(
            List<Message> messages,
            ContextUsage usage,
            int prunedCount,
            long tokensSaved) {
    }

    /** Creates a manager backed by the runtime's configured token estimator. */
    public ContextManager(TokenEstimator estimator) {
        this.estimator = Objects.requireNonNull(estimator, "estimator");
    }

    /** Clears any cached provider anchor after branching or committing a compaction boundary. */
    public void invalidateAnchor() {
        usageAnchor.set(null);
    }

    /** Returns the current provider usage anchor for diagnostics and tests. */
    public UsageAnchor usageAnchor() {
        return usageAnchor.get();
    }

    /** Returns the current bounded self-calibration factor in {@code [1.0, 2.5]}. */
    public double calibrationRatio() {
        return calibrationRatio.get();
    }

    /**
     * Projects a consistent {@link SessionReadView} into provider-ready messages without loading
     * the full session tree.
     */
    public static List<Message> project(SessionReadView readView) {
        return project(readView, null);
    }

    /**
     * Projects a consistent {@link SessionReadView} into provider-ready messages using its
     * compaction boundary and active-path slice without calling {@code readTree()}.
     *
     * <p>Reuses {@link ContextProjection#formatSummaryMessage(String, Instant)} and
     * {@link ContextProjection#closeToolPairs(List)} while sanitizing historical invalid tool calls
     * so replayed malformed arguments cannot poison subsequent provider requests.
     */
    public static List<Message> project(SessionReadView readView, AttachmentResolver resolver) {
        Objects.requireNonNull(readView, "readView");
        List<Message> messages = new ArrayList<>();
        if (readView.boundary() != null) {
            messages.add(ContextProjection.formatSummaryMessage(
                    readView.boundary().summary(), boundaryTimestamp(readView)));
        }
        for (SessionEntry entry : readView.activeEntries()) {
            if (entry.type() == EntryType.MESSAGE) {
                messages.add(MessageCodec.fromJson(entry.payload(), resolver));
            }
        }
        return ContextProjection.closeToolPairs(sanitizeInvalidToolCallsForReplay(messages));
    }

    /**
     * Measures full request context usage using exact fixed overhead, entry-level attachment
     * metadata (without loading binary bytes), and any matching provider usage anchor.
     *
     * @param tree session tree snapshot to measure
     * @param policy active context budget and thresholds
     * @param model target model route
     * @param systemPrompt base system prompt text
     * @param promptSections ordered named prompt sections
     * @param tools effective tool definitions visible to the request
     * @param responseSchemaTokens estimated tokens consumed by structured output schema constraints
     * @param transformedMessages optional projected/middleware-transformed messages; when null,
     *     messages are decoded without resolving attachments
     * @return immutable context usage snapshot
     */
    public ContextUsage measure(
            SessionTree tree,
            ContextPolicy policy,
            ModelRef model,
            String systemPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            long responseSchemaTokens,
            List<Message> transformedMessages) {
        return measure(
                tree,
                policy,
                model,
                systemPrompt,
                null,
                promptSections,
                tools,
                null,
                responseSchemaTokens,
                transformedMessages);
    }

    /**
     * Measures full request context usage including volatile dynamic context and structured output
     * format metadata against a full {@link SessionTree}.
     */
    public ContextUsage measure(
            SessionTree tree,
            ContextPolicy policy,
            ModelRef model,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens,
            List<Message> transformedMessages) {
        Objects.requireNonNull(tree, "tree");
        ContextProjection.EffectiveHistory effective = projection.effectiveHistory(tree);
        String latestCompactionId = effective.latestCompaction() == null
                ? null
                : effective.latestCompaction().id();
        Instant boundaryTime = effective.latestCompaction() == null
                ? null
                : effective.latestCompaction().createdAt();
        return measureInternal(
                effective.latestPayload(),
                boundaryTime,
                effective.effectiveEntries(),
                latestCompactionId,
                countCompactions(tree),
                policy,
                model,
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                responseSchemaTokens,
                transformedMessages);
    }

    /**
     * Measures full request context usage from a single-transaction {@link SessionReadView} without
     * loading inactive branches or calling {@code readTree()}.
     */
    public ContextUsage measure(
            SessionReadView readView,
            ContextPolicy policy,
            ModelRef model,
            String systemPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            long responseSchemaTokens,
            List<Message> transformedMessages) {
        return measure(
                readView,
                policy,
                model,
                systemPrompt,
                null,
                promptSections,
                tools,
                null,
                responseSchemaTokens,
                transformedMessages);
    }

    /**
     * Measures full request context usage from a {@link SessionReadView} including volatile dynamic
     * context and structured output format metadata.
     */
    public ContextUsage measure(
            SessionReadView readView,
            ContextPolicy policy,
            ModelRef model,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens,
            List<Message> transformedMessages) {
        Objects.requireNonNull(readView, "readView");
        List<SessionEntry> entries = readView.activeEntries();
        CompactionPayload boundary = readView.boundary();
        Instant boundaryTime = boundary == null ? null : boundaryTimestamp(readView);
        long compactions = countCompactions(entries) + (boundary == null ? 0L : 1L);
        return measureInternal(
                boundary,
                boundaryTime,
                entries,
                latestCompactionId(readView),
                compactions,
                policy,
                model,
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                responseSchemaTokens,
                transformedMessages);
    }

    /**
     * Shared measurement routine so tree-backed and active-path read-view accounting stay aligned
     * on token breakdowns, fingerprint invalidation, and provider usage-anchor calibration.
     */
    private ContextUsage measureInternal(
            CompactionPayload boundary,
            Instant boundaryTimestamp,
            List<SessionEntry> effectiveEntries,
            String latestCompactionId,
            long compactionCount,
            ContextPolicy policy,
            ModelRef model,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens,
            List<Message> transformedMessages) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(promptSections, "promptSections");
        Objects.requireNonNull(tools, "tools");

        long systemTokens = estimateSystemTokens(systemPrompt, dynamicContextPrompt, promptSections);
        long toolSchemaTokens = estimateToolSchemaTokens(tools);
        long safeResponseSchemaTokens = Math.max(0L, responseSchemaTokens);

        long attachmentTokens = 0L;
        for (SessionEntry entry : effectiveEntries) {
            attachmentTokens = Math.addExact(
                    attachmentTokens, ContextProjection.estimateAttachmentTokens(entry, estimator));
        }

        long[] textBreakdown = transformedMessages != null
                ? measureMessageList(transformedMessages)
                : measureEntries(boundary, boundaryTimestamp, effectiveEntries);
        long conversationTokens = textBreakdown[0];
        long toolObservationTokens = textBreakdown[1];

        long estimatedInputTokens = safeAdd(
                safeAdd(safeAdd(systemTokens, toolSchemaTokens), safeResponseSchemaTokens),
                safeAdd(safeAdd(conversationTokens, toolObservationTokens), attachmentTokens));

        String fingerprint = requestFingerprint(
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                safeResponseSchemaTokens);
        UsageAnchor anchor = usageAnchor.get();
        long effectiveInputTokens;
        EstimateSource source;
        int anchorIndex = matchingAnchorIndex(anchor, model, fingerprint, latestCompactionId, effectiveEntries);
        if (anchorIndex >= 0) {
            long suffixTokens = estimateSuffixTokens(effectiveEntries, anchorIndex + 1);
            double ratio = calibrationRatio.get();
            long scaledSuffix = ratio > 1.0 ? (long) Math.ceil(suffixTokens * ratio) : suffixTokens;
            effectiveInputTokens = safeAdd(anchor.measuredInputTokens(), scaledSuffix);
            source = EstimateSource.PROVIDER_PLUS_DELTA;
        } else {
            double ratio = calibrationRatio.get();
            if (ratio > 1.0) {
                effectiveInputTokens = (long) Math.ceil(estimatedInputTokens * ratio);
                source = EstimateSource.CALIBRATED;
            } else {
                effectiveInputTokens = estimatedInputTokens;
                source = EstimateSource.HEURISTIC;
            }
        }

        return new ContextUsage(
                systemTokens,
                toolSchemaTokens,
                safeResponseSchemaTokens,
                conversationTokens,
                toolObservationTokens,
                attachmentTokens,
                estimatedInputTokens,
                effectiveInputTokens,
                policy.inputLimitTokens(),
                policy.triggerTokens(),
                policy.targetTokens(),
                policy.budget().contextWindowTokens(),
                policy.budget().outputReserveTokens(),
                source,
                latestCompactionId,
                compactionCount);
    }

    /**
     * Fails fast when immutable request overhead alone leaves no budget for conversation history.
     *
     * <p>Compacting history cannot shrink system prompts, tool schemas, or output schemas, so
     * rejecting early avoids wasted summarization calls and surfaces an actionable breakdown.
     */
    public void assertFixedOverheadWithinBudget(ContextUsage usage, ContextPolicy policy) {
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(policy, "policy");
        long fixed = safeAdd(
                safeAdd(usage.systemTokens(), usage.toolSchemaTokens()),
                usage.responseSchemaTokens());
        if (fixed >= policy.inputLimitTokens()) {
            throw JaException.contextBudgetExceeded(
                    "Fixed request overhead exceeds context input limit: system="
                            + usage.systemTokens()
                            + ", tools=" + usage.toolSchemaTokens()
                            + ", responseSchema=" + usage.responseSchemaTokens()
                            + ", fixedTotal=" + fixed
                            + ", inputLimit=" + policy.inputLimitTokens());
        }
    }

    /** Computes the sum of non-compactable system, prompt-section, tool, and output-schema tokens. */
    public long fixedRequestTokens(
            String systemPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            long responseSchemaTokens) {
        long systemTokens = estimateSystemTokens(systemPrompt, null, promptSections);
        long toolSchemaTokens = estimateToolSchemaTokens(tools);
        return safeAdd(safeAdd(systemTokens, toolSchemaTokens), Math.max(0L, responseSchemaTokens));
    }

    /** Captures an anchor basis describing the exact tree prefix and request shape sent upstream. */
    public AnchorBasis captureAnchorBasis(
            SessionTree tree,
            String systemPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            long responseSchemaTokens,
            long rawEstimatedInputTokens) {
        return captureAnchorBasis(
                tree,
                systemPrompt,
                null,
                promptSections,
                tools,
                null,
                responseSchemaTokens,
                rawEstimatedInputTokens);
    }

    /**
     * Captures an anchor basis over a {@link SessionTree} including dynamic context and structured
     * output format so calibration binds to the exact outbound shape.
     */
    public AnchorBasis captureAnchorBasis(
            SessionTree tree,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens,
            long rawEstimatedInputTokens) {
        Objects.requireNonNull(tree, "tree");
        ContextProjection.EffectiveHistory effective = projection.effectiveHistory(tree);
        String latestCompactionId = effective.latestCompaction() == null
                ? null
                : effective.latestCompaction().id();
        return buildAnchorBasis(
                effective.effectiveEntries(),
                latestCompactionId,
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                responseSchemaTokens,
                rawEstimatedInputTokens);
    }

    /** Captures an anchor basis directly from a consistent {@link SessionReadView}. */
    public AnchorBasis captureAnchorBasis(
            SessionReadView readView,
            String systemPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            long responseSchemaTokens,
            long rawEstimatedInputTokens) {
        return captureAnchorBasis(
                readView,
                systemPrompt,
                null,
                promptSections,
                tools,
                null,
                responseSchemaTokens,
                rawEstimatedInputTokens);
    }

    /**
     * Captures an anchor basis from a {@link SessionReadView} including dynamic context and
     * structured output format metadata without calling {@code readTree()}.
     */
    public AnchorBasis captureAnchorBasis(
            SessionReadView readView,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens,
            long rawEstimatedInputTokens) {
        Objects.requireNonNull(readView, "readView");
        return buildAnchorBasis(
                readView.activeEntries(),
                latestCompactionId(readView),
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                responseSchemaTokens,
                rawEstimatedInputTokens);
    }

    /** Builds an immutable anchor basis from already-resolved effective entries and request shape. */
    private static AnchorBasis buildAnchorBasis(
            List<SessionEntry> effectiveEntries,
            String latestCompactionId,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens,
            long rawEstimatedInputTokens) {
        Objects.requireNonNull(promptSections, "promptSections");
        Objects.requireNonNull(tools, "tools");
        String coveredEntryId = effectiveEntries.isEmpty()
                ? null
                : effectiveEntries.getLast().id();
        String fingerprint = requestFingerprint(
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                Math.max(0L, responseSchemaTokens));
        return new AnchorBasis(
                fingerprint,
                coveredEntryId,
                effectiveEntries.size(),
                latestCompactionId,
                Math.max(0L, rawEstimatedInputTokens));
    }

    /**
     * Records normalized provider prompt tokens and updates the bounded calibration ratio when the
     * local sample is large enough to avoid small-sample noise.
     */
    public void recordProviderUsage(
            ModelRef model,
            String api,
            String requestFingerprint,
            String coveredEntryId,
            long coveredEntryCount,
            String latestCompactionId,
            long rawEstimatedInputTokens,
            Usage usage) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(requestFingerprint, "requestFingerprint");
        Objects.requireNonNull(usage, "usage");
        long measured = usage.promptTokensForApi(api);
        if (measured <= 0L) {
            return;
        }
        usageAnchor.set(new UsageAnchor(
                modelKey(model),
                requestFingerprint,
                coveredEntryId,
                coveredEntryCount,
                measured,
                latestCompactionId));
        if (rawEstimatedInputTokens >= MIN_CALIBRATION_SAMPLE_TOKENS) {
            double observedRatio = Math.clamp(
                    (double) measured / rawEstimatedInputTokens,
                    MIN_CALIBRATION_RATIO,
                    MAX_CALIBRATION_RATIO);
            calibrationRatio.updateAndGet(previous -> {
                double base = previous == null ? 1.0 : previous;
                double smoothed = base == 1.0
                        ? observedRatio
                        : base * (1.0 - CALIBRATION_EMA_ALPHA)
                                + observedRatio * CALIBRATION_EMA_ALPHA;
                return Math.clamp(smoothed, MIN_CALIBRATION_RATIO, MAX_CALIBRATION_RATIO);
            });
        }
    }

    /** Records provider usage directly from a pre-captured {@link AnchorBasis}. */
    public void recordProviderUsage(AnchorBasis basis, ModelRef model, String api, Usage usage) {
        Objects.requireNonNull(basis, "basis");
        recordProviderUsage(
                model,
                api,
                basis.requestFingerprint(),
                basis.coveredEntryId(),
                basis.coveredEntryCount(),
                basis.latestCompactionId(),
                basis.rawEstimatedInputTokens(),
                usage);
    }

    /**
     * Applies request-local Tier-1 observation pruning when usage exceeds the compaction trigger.
     *
     * <p>Pruning never mutates durable session history; it only shrinks stale tool observations
     * inside the outbound request copy to avoid unnecessary Tier-2 summarization calls.
     */
    public PruneStep pruneObservationsIfNeeded(
            List<Message> messages, ContextUsage usage, ContextPolicy policy) {
        return pruneObservationsIfNeeded(
                messages,
                usage,
                policy,
                policy.protectedToolTokens(),
                DEFAULT_PRUNE_PREVIEW_CHARS);
    }

    /** Applies request-local Tier-1 pruning with explicit protection and preview bounds. */
    public PruneStep pruneObservationsIfNeeded(
            List<Message> messages,
            ContextUsage usage,
            ContextPolicy policy,
            int protectedToolTokens,
            int maxPreviewChars) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(usage, "usage");
        Objects.requireNonNull(policy, "policy");
        if (!policy.observationPruningEnabled() || !usage.exceedsTrigger()) {
            return new PruneStep(messages, usage, 0, 0L);
        }
        ObservationPruner.PruningOutcome outcome = observationPruner.prune(
                messages, estimator, protectedToolTokens, maxPreviewChars);
        if (outcome.prunedCount() == 0 || outcome.tokensSaved() <= 0L) {
            return new PruneStep(messages, usage, 0, 0L);
        }
        long saved = outcome.tokensSaved();
        ContextUsage updated = new ContextUsage(
                usage.systemTokens(),
                usage.toolSchemaTokens(),
                usage.responseSchemaTokens(),
                usage.conversationTokens(),
                Math.max(0L, usage.toolObservationTokens() - saved),
                usage.attachmentTokens(),
                Math.max(0L, usage.estimatedInputTokens() - saved),
                Math.max(0L, usage.effectiveInputTokens() - saved),
                usage.inputLimitTokens(),
                usage.triggerTokens(),
                usage.targetTokens(),
                usage.contextWindowTokens(),
                usage.outputReserveTokens(),
                usage.source(),
                usage.latestCompactionEntryId(),
                usage.compactionCount());
        return new PruneStep(outcome.messages(), updated, outcome.prunedCount(), saved);
    }

    /** Computes a stable SHA-256 fingerprint over system prompt, sections, tools, and schema size. */
    public static String requestFingerprint(
            String systemPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            long responseSchemaTokens) {
        return requestFingerprint(systemPrompt, null, promptSections, tools, null, responseSchemaTokens);
    }

    /**
     * Computes a deterministic SHA-256 fingerprint over stable and dynamic prompts, sorted prompt
     * sections, sorted tool definitions, structured output schema, and schema token estimate so
     * usage-anchor calibration invalidates whenever any request-shaping input changes.
     */
    public static String requestFingerprint(
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens) {
        return computeFingerprint(
                null,
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                responseSchemaTokens);
    }

    /**
     * Computes a deterministic SHA-256 fingerprint including the selected {@link ModelRef} so
     * planned request identities change whenever the model, prompts, tools, or output schema change.
     */
    public static String requestFingerprint(
            ModelRef model,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens) {
        Objects.requireNonNull(model, "model");
        return computeFingerprint(
                model,
                systemPrompt,
                dynamicContextPrompt,
                promptSections,
                tools,
                responseFormat,
                responseSchemaTokens);
    }

    /** Shared length-prefixed SHA-256 fingerprint computation with deterministic ordering. */
    private static String computeFingerprint(
            ModelRef model,
            String systemPrompt,
            String dynamicContextPrompt,
            List<PromptSection> promptSections,
            List<ToolDefinition> tools,
            ResponseFormat responseFormat,
            long responseSchemaTokens) {
        Objects.requireNonNull(promptSections, "promptSections");
        Objects.requireNonNull(tools, "tools");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (model != null) {
                updateLengthPrefixed(digest, modelKey(model));
                digest.update((byte) '|');
            }
            updateLengthPrefixed(digest, systemPrompt == null ? "" : systemPrompt);
            digest.update((byte) '|');
            updateLengthPrefixed(digest, dynamicContextPrompt == null ? "" : dynamicContextPrompt);
            digest.update((byte) '|');
            List<PromptSection> sortedSections = new ArrayList<>(promptSections);
            sortedSections.sort(Comparator.comparingInt(PromptSection::order)
                    .thenComparing(PromptSection::name));
            for (PromptSection section : sortedSections) {
                updateLengthPrefixed(digest, section.name());
                updateLengthPrefixed(digest, Integer.toString(section.order()));
                updateLengthPrefixed(digest, section.content());
            }
            digest.update((byte) '|');
            List<ToolDefinition> sortedTools = new ArrayList<>(tools);
            sortedTools.sort(Comparator.comparing(ToolDefinition::name));
            for (ToolDefinition tool : sortedTools) {
                String parameters = tool.parameters().toString();
                updateLengthPrefixed(digest, tool.name());
                updateLengthPrefixed(digest, tool.description() == null ? "" : tool.description());
                updateLengthPrefixed(digest, Integer.toString(parameters.length()));
                updateLengthPrefixed(digest, parameters);
            }
            digest.update((byte) '|');
            if (responseFormat == null) {
                updateLengthPrefixed(digest, "null");
            } else {
                String schema = responseFormat.schema().toString();
                updateLengthPrefixed(digest, responseFormat.name());
                updateLengthPrefixed(digest, Boolean.toString(responseFormat.strict()));
                updateLengthPrefixed(digest, schema);
            }
            digest.update((byte) '|');
            updateLengthPrefixed(digest, Long.toString(Math.max(0L, responseSchemaTokens)));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Returns the canonical key combining provider, API protocol, and model name. */
    public static String modelKey(ModelRef model) {
        return model.provider() + ":" + model.api() + ":" + model.model();
    }

    /** Counts compaction boundary entries along the active path. */
    public static int countCompactions(SessionTree tree) {
        return countCompactions(tree.activePath());
    }

    /** Counts compaction boundary entries within an ordered entry slice. */
    public static int countCompactions(List<SessionEntry> entries) {
        int count = 0;
        for (SessionEntry entry : entries) {
            if (entry.type() == EntryType.COMPACTION) {
                count++;
            }
        }
        return count;
    }

    /** Estimates tokens consumed by stable system instructions, dynamic context, and sections. */
    private long estimateSystemTokens(
            String systemPrompt, String dynamicContextPrompt, List<PromptSection> promptSections) {
        long tokens = 0L;
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            tokens = safeAdd(tokens, estimator.estimateText(systemPrompt) + MESSAGE_OVERHEAD);
        }
        if (dynamicContextPrompt != null && !dynamicContextPrompt.isBlank()) {
            tokens = safeAdd(tokens, estimator.estimateText(dynamicContextPrompt) + MESSAGE_OVERHEAD);
        }
        for (PromptSection section : promptSections) {
            tokens = safeAdd(tokens, estimator.estimateText(section.name()));
            if (section.content() != null && !section.content().isEmpty()) {
                tokens = safeAdd(tokens, estimator.estimateText(section.content()));
            }
        }
        return tokens;
    }

    /** Estimates tokens consumed by all declared tool schemas. */
    private long estimateToolSchemaTokens(List<ToolDefinition> tools) {
        long tokens = 0L;
        for (ToolDefinition tool : tools) {
            tokens = safeAdd(tokens, estimator.estimateTool(tool));
        }
        return tokens;
    }

    /** Splits a message list into conversation vs. tool-observation tokens without attachments. */
    private long[] measureMessageList(List<Message> messages) {
        long conversation = 0L;
        long toolObservations = 0L;
        for (Message message : messages) {
            long tokens = estimateMessageWithoutAttachments(message);
            if (message instanceof ToolResultMessage) {
                toolObservations = safeAdd(toolObservations, tokens);
            } else {
                conversation = safeAdd(conversation, tokens);
            }
        }
        return new long[]{conversation, toolObservations};
    }

    /** Splits effective history entries into conversation vs. tool-observation tokens without I/O. */
    private long[] measureEntries(
            CompactionPayload boundary,
            Instant boundaryTimestamp,
            List<SessionEntry> effectiveEntries) {
        long conversation = 0L;
        long toolObservations = 0L;
        if (boundary != null) {
            Instant timestamp = boundaryTimestamp == null ? Instant.EPOCH : boundaryTimestamp;
            Message summary = ContextProjection.formatSummaryMessage(boundary.summary(), timestamp);
            conversation = safeAdd(conversation, estimateMessageWithoutAttachments(summary));
        }
        for (SessionEntry entry : effectiveEntries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            if (isToolResultEntry(entry.payload())) {
                toolObservations = safeAdd(toolObservations, estimateEntryWithoutAttachments(entry.payload()));
            } else {
                conversation = safeAdd(conversation, estimateEntryWithoutAttachments(entry.payload()));
            }
        }
        return new long[]{conversation, toolObservations};
    }

    /** Resolves a deterministic compaction identifier for a {@link SessionReadView}. */
    private static String latestCompactionId(SessionReadView readView) {
        List<SessionEntry> entries = readView.activeEntries();
        for (int index = entries.size() - 1; index >= 0; index--) {
            SessionEntry entry = entries.get(index);
            if (entry.type() == EntryType.COMPACTION) {
                return entry.id();
            }
        }
        CompactionPayload boundary = readView.boundary();
        return boundary == null ? null : boundaryKey(boundary);
    }

    /** Derives a collision-resistant key from a boundary payload so anchor invalidation tracks edits. */
    private static String boundaryKey(CompactionPayload boundary) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateLengthPrefixed(digest, boundary.firstKeptEntryId());
            digest.update((byte) '|');
            updateLengthPrefixed(digest, boundary.summary());
            digest.update((byte) '|');
            updateLengthPrefixed(digest, Long.toString(boundary.tokensBefore()));
            digest.update((byte) '|');
            updateLengthPrefixed(digest, Long.toString(boundary.tokensAfter()));
            return "boundary:" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Picks a deterministic summary message timestamp for a {@link SessionReadView}. */
    private static Instant boundaryTimestamp(SessionReadView readView) {
        List<SessionEntry> entries = readView.activeEntries();
        for (int index = entries.size() - 1; index >= 0; index--) {
            SessionEntry entry = entries.get(index);
            if (entry.type() == EntryType.COMPACTION) {
                return entry.createdAt();
            }
        }
        return readView.session().updatedAt();
    }

    /**
     * Replaces historical invalid tool calls with protocol-valid empty-argument calls for replay.
     *
     * <p>Matches {@link ContextProjection} semantics so read-view projections never fail provider
     * serialization on malformed historical tool-call JSON.
     */
    private static List<Message> sanitizeInvalidToolCallsForReplay(List<Message> messages) {
        List<Message> sanitized = new ArrayList<>(messages.size());
        boolean changed = false;
        for (Message message : messages) {
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                List<ContentBlock> content = new ArrayList<>(assistant.content().size());
                boolean assistantChanged = false;
                for (ContentBlock block : assistant.content()) {
                    if (block instanceof ToolCall call && call.hasArgumentsError()) {
                        content.add(ToolCall.of(call.id(), call.name(), JsonObject.empty()));
                        assistantChanged = true;
                    } else {
                        content.add(block);
                    }
                }
                if (assistantChanged) {
                    sanitized.add(new AssistantMessage(
                            content,
                            assistant.api(),
                            assistant.provider(),
                            assistant.model(),
                            assistant.responseId(),
                            assistant.usage(),
                            assistant.stopReason(),
                            assistant.errorMessage(),
                            assistant.timestamp(),
                            assistant.duration()));
                    changed = true;
                    continue;
                }
            }
            sanitized.add(message);
        }
        return changed ? List.copyOf(sanitized) : messages;
    }

    /** Estimates entries appended after the matched anchor index including attachment metadata. */
    private long estimateSuffixTokens(List<SessionEntry> effectiveEntries, int startIndex) {
        long tokens = 0L;
        for (int index = startIndex; index < effectiveEntries.size(); index++) {
            SessionEntry entry = effectiveEntries.get(index);
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            tokens = safeAdd(tokens, estimateEntryWithoutAttachments(entry.payload()));
            tokens = safeAdd(
                    tokens, ContextProjection.estimateAttachmentTokens(entry, estimator));
        }
        return tokens;
    }

    /** Checks whether a persisted message entry represents a tool result without decoding attachments. */
    private static boolean isToolResultEntry(JsonValue payload) {
        return payload instanceof JsonObject object
                && "tool-result".equals(optionalString(object, "type"));
    }

    /**
     * Estimates non-attachment tokens directly from a persisted message JSON payload so no binary
     * attachment payload is ever loaded or decoded during budget accounting.
     */
    private long estimateEntryWithoutAttachments(JsonValue payload) {
        if (!(payload instanceof JsonObject object)) {
            return MESSAGE_OVERHEAD;
        }
        String type = optionalString(object, "type");
        long tokens = MESSAGE_OVERHEAD;
        if ("tool-result".equals(type)) {
            tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(object, "toolCallId"))));
            tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(object, "toolName"))));
        }
        if ("system".equals(type)) {
            tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(object, "content"))));
            if (object.get("sections") instanceof JsonObject sections) {
                for (Map.Entry<String, JsonValue> entry : sections.fields().entrySet()) {
                    tokens = safeAdd(tokens, estimator.estimateText(entry.getKey()));
                    if (entry.getValue() instanceof JsonString string) {
                        tokens = safeAdd(tokens, estimator.estimateText(string.value()));
                    }
                }
            }
            return tokens;
        }
        if (object.get("content") instanceof JsonArray content) {
            for (JsonValue value : content.values()) {
                if (!(value instanceof JsonObject block)) {
                    continue;
                }
                String blockType = optionalString(block, "type");
                if ("attachment".equals(blockType)
                        || "image".equals(blockType)
                        || "document".equals(blockType)) {
                    continue;
                }
                tokens = safeAdd(tokens, BLOCK_OVERHEAD);
                if ("text".equals(blockType)) {
                    tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(block, "text"))));
                } else if ("thinking".equals(blockType)) {
                    tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(block, "thinking"))));
                } else if ("tool-call".equals(blockType)) {
                    tokens = safeAdd(tokens, TOOL_CALL_OVERHEAD);
                    tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(block, "id"))));
                    tokens = safeAdd(tokens, estimator.estimateText(nonNull(optionalString(block, "name"))));
                    JsonValue args = block.get("arguments");
                    if (args != null) {
                        tokens = safeAdd(tokens, estimator.estimateText(args.toString()));
                    }
                    String argsError = optionalString(block, "argumentsError");
                    if (argsError != null) {
                        tokens = safeAdd(tokens, estimator.estimateText(argsError));
                    }
                }
            }
        }
        return tokens;
    }

    /** Reads an optional string property from a JSON object. */
    private static String optionalString(JsonObject object, String name) {
        return object.get(name) instanceof JsonString string ? string.value() : null;
    }

    /** Converts a nullable string to an empty string for token estimation. */
    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    /**
     * Estimates non-attachment tokens for one message so binary attachments accounted separately
     * through {@link ContextProjection#estimateAttachmentTokens(SessionEntry, TokenEstimator)} are
     * never double-counted.
     */
    private long estimateMessageWithoutAttachments(Message message) {
        long tokens = MESSAGE_OVERHEAD;
        if (message instanceof UserMessage user) {
            return safeAdd(tokens, estimateContentWithoutAttachments(user.content()));
        }
        if (message instanceof AssistantMessage assistant) {
            return safeAdd(tokens, estimateContentWithoutAttachments(assistant.content()));
        }
        if (message instanceof ToolResultMessage result) {
            return safeAdd(
                    tokens,
                    safeAdd(
                            safeAdd(
                                    estimator.estimateText(result.toolCallId()),
                                    estimator.estimateText(result.toolName())),
                            estimateContentWithoutAttachments(result.content())));
        }
        if (message instanceof SystemMessage system) {
            tokens = safeAdd(tokens, estimator.estimateText(system.content()));
            for (Map.Entry<String, String> section : system.sections().entrySet()) {
                tokens = safeAdd(tokens, estimator.estimateText(section.getKey()));
                if (section.getValue() != null) {
                    tokens = safeAdd(tokens, estimator.estimateText(section.getValue()));
                }
            }
            return tokens;
        }
        return safeAdd(tokens, estimator.estimateText(message.toString()));
    }

    /** Estimates text, thinking, and tool-call blocks while skipping binary attachment blocks. */
    private long estimateContentWithoutAttachments(List<ContentBlock> content) {
        long tokens = 0L;
        for (ContentBlock block : content) {
            if (block instanceof ImageContent || block instanceof DocumentContent) {
                continue;
            }
            tokens = safeAdd(tokens, BLOCK_OVERHEAD);
            if (block instanceof TextContent text) {
                tokens = safeAdd(tokens, estimator.estimateText(text.text()));
            } else if (block instanceof ThinkingContent thinking) {
                tokens = safeAdd(tokens, estimator.estimateText(thinking.thinking()));
            } else if (block instanceof ToolCall call) {
                tokens = safeAdd(
                        tokens,
                        safeAdd(
                                TOOL_CALL_OVERHEAD,
                                safeAdd(
                                        safeAdd(
                                                estimator.estimateText(call.id()),
                                                estimator.estimateText(call.name())),
                                        estimator.estimateText(call.arguments().toString()))));
                if (call.argumentsError() != null) {
                    tokens = safeAdd(tokens, estimator.estimateText(call.argumentsError()));
                }
            }
        }
        return tokens;
    }

    /** Finds the effective-entry index matching a valid anchor, or {@code -1} when invalidated. */
    private static int matchingAnchorIndex(
            UsageAnchor anchor,
            ModelRef model,
            String fingerprint,
            String latestCompactionId,
            List<SessionEntry> effectiveEntries) {
        if (anchor == null
                || anchor.coveredEntryId() == null
                || anchor.coveredEntryCount() > effectiveEntries.size()
                || !anchor.modelKey().equals(modelKey(model))
                || !anchor.requestFingerprint().equals(fingerprint)
                || !Objects.equals(anchor.latestCompactionId(), latestCompactionId)) {
            return -1;
        }
        for (int index = effectiveEntries.size() - 1; index >= 0; index--) {
            if (anchor.coveredEntryId().equals(effectiveEntries.get(index).id())) {
                return index;
            }
        }
        return -1;
    }

    /** Feeds a length-prefixed UTF-8 string into the digest to prevent delimiter collisions. */
    private static void updateLengthPrefixed(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        byte[] length = Integer.toString(bytes.length).getBytes(StandardCharsets.UTF_8);
        digest.update(length);
        digest.update((byte) ':');
        digest.update(bytes);
    }

    /** Adds non-negative token counts with saturation instead of wrapping negative. */
    private static long safeAdd(long left, long right) {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }
}
