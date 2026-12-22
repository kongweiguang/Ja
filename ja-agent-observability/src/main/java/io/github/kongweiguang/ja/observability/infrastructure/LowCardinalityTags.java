/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.infrastructure;

import io.github.kongweiguang.ja.agent.domain.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionKind;
import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Maps event metadata onto strictly bounded, low-cardinality metric tags and observation keys,
 * alongside OpenTelemetry {@code gen_ai.*} semantic convention attribute names.
 *
 * <p>Identities ({@code sessionId}, {@code runId}, {@code toolCallId}), prompts, raw tool
 * arguments, exception messages, URLs, file names, contract ids, and unlisted tool names are never
 * emitted on Meter tags. Every unknown value collapses to {@code other}.
 *
 * @author kongweiguang
 */
public final class LowCardinalityTags {

    /** OpenTelemetry GenAI system/provider attribute name. */
    public static final String GEN_AI_SYSTEM = "gen_ai.system";
    /** OpenTelemetry GenAI requested model identifier attribute name. */
    public static final String GEN_AI_REQUEST_MODEL = "gen_ai.request.model";
    /** OpenTelemetry GenAI operation name attribute name. */
    public static final String GEN_AI_OPERATION_NAME = "gen_ai.operation.name";
    /** OpenTelemetry GenAI input token usage attribute name (span-only high-cardinality). */
    public static final String GEN_AI_USAGE_INPUT_TOKENS = "gen_ai.usage.input_tokens";
    /** OpenTelemetry GenAI output token usage attribute name (span-only high-cardinality). */
    public static final String GEN_AI_USAGE_OUTPUT_TOKENS = "gen_ai.usage.output_tokens";
    /** OpenTelemetry GenAI response finish reasons attribute name. */
    public static final String GEN_AI_RESPONSE_FINISH_REASONS = "gen_ai.response.finish_reasons";
    /** OpenTelemetry GenAI tool name attribute name. */
    public static final String GEN_AI_TOOL_NAME = "gen_ai.tool.name";
    /**
     * OpenTelemetry GenAI tool call identifier attribute name.
     *
     * <p>Strictly reserved for span-level high-cardinality attributes; never attach to Meter tags.
     */
    public static final String GEN_AI_TOOL_CALL_ID = "gen_ai.tool.call.id";

    /** Provider tag value used for unknown or disallowed providers. */
    public static final String OTHER = "other";
    /** Outcome tag value used for successful operations. */
    public static final String SUCCESS = "success";
    /** Outcome tag value used for failed operations. */
    public static final String ERROR = "error";
    /** Outcome tag value used for cancelled operations. */
    public static final String CANCELLED = "cancelled";
    /** Outcome tag value used for denied operations. */
    public static final String DENIED = "denied";
    /** Outcome tag value used for expired operations. */
    public static final String EXPIRED = "expired";
    /** Tag value used when optional metadata such as legacy compaction details is absent. */
    public static final String UNKNOWN = "unknown";

    private static final Set<String> KNOWN_APIS = Set.of(
            "openai-completions",
            "openai-responses",
            "anthropic-messages",
            "google-gemini",
            "mock");
    private static final Set<String> KNOWN_KINDS = Set.of(
            "input",
            "output",
            "reasoning",
            "cache_read",
            "cache_write",
            "total");
    private static final Set<String> KNOWN_STRATEGIES = Set.of(
            "native_json_schema",
            "tool_fallback",
            "auto");
    private static final Set<String> KNOWN_REASONS = Set.of(
            "schema_violation",
            "json_syntax",
            "decode_error",
            "empty");
    private static final Set<String> KNOWN_COMPACTION_TRIGGERS = Set.of(
            "manual",
            "threshold",
            "overflow");
    private static final Set<String> KNOWN_COMPACTION_STRATEGIES = Set.of(
            "default",
            "deterministic",
            "model",
            "summary",
            "sliding_window",
            "truncate",
            "custom");
    private static final Set<String> KNOWN_COMPACTION_SKIP_REASONS = Set.of(
            "disabled",
            "below_threshold",
            "nothing_to_compact",
            "no_safe_boundary",
            "already_compacted",
            "no_token_gain");
    private static final Set<String> KNOWN_ESTIMATE_SOURCES = Set.of(
            "heuristic",
            "calibrated",
            "provider_plus_delta");
    private static final Set<String> KNOWN_OPERATION_NAMES = Set.of(
            "chat",
            "execute_tool",
            "invoke_agent",
            "compaction");
    private static final Set<String> KNOWN_FINISH_REASONS = Set.of(
            "stop",
            "length",
            "tool_calls",
            "content_filter",
            "error",
            "aborted");
    private static final Set<String> KNOWN_LOOP_GUARD_ACTIONS = Set.of(
            "self_correct",
            "warn",
            "terminate",
            "pause");

    private final Set<String> allowedProviders;
    private final Set<String> allowedModels;
    private final Set<String> allowedToolNames;

    /** Creates a tag normalizer using the secure default options. */
    public LowCardinalityTags() {
        this(JaObservabilityOptions.defaults());
    }

    /** Creates a tag normalizer bound to one immutable options snapshot. */
    public LowCardinalityTags(JaObservabilityOptions options) {
        JaObservabilityOptions effective =
                options == null ? JaObservabilityOptions.defaults() : options;
        this.allowedProviders = effective.allowedProviders();
        this.allowedModels = effective.allowedModels();
        this.allowedToolNames = effective.allowedToolNames();
    }

    /** Returns the default tag normalizer. */
    public static LowCardinalityTags defaults() {
        return new LowCardinalityTags(JaObservabilityOptions.defaults());
    }

    /** Creates a tag normalizer bound to the supplied options. */
    public static LowCardinalityTags of(JaObservabilityOptions options) {
        return new LowCardinalityTags(options);
    }

    /** Normalizes a provider against the configured allowlist. */
    public String provider(String raw) {
        return allowlisted(raw, allowedProviders);
    }

    /** Normalizes a model identifier against the configured allowlist. */
    public String model(String raw) {
        return allowlisted(raw, allowedModels);
    }

    /** Normalizes a tool name against the configured allowlist. */
    public String tool(String raw) {
        return allowlisted(raw, allowedToolNames);
    }

    /** Normalizes a protocol API identifier to the fixed low-cardinality vocabulary. */
    public String api(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('_', '-').replace(' ', '-');
        String mapped = switch (canonical) {
            case "openai-completions", "completions", "chat-completions",
                    "openai-chat-completions" -> "openai-completions";
            case "openai-responses", "responses" -> "openai-responses";
            case "anthropic-messages", "messages" -> "anthropic-messages";
            case "google-gemini", "gemini" -> "google-gemini";
            case "mock" -> "mock";
            default -> canonical;
        };
        return KNOWN_APIS.contains(mapped) ? mapped : OTHER;
    }

    /** Normalizes an OTel {@code gen_ai.operation.name} value into the bounded vocabulary. */
    public String operationName(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        return KNOWN_OPERATION_NAMES.contains(canonical) ? canonical : OTHER;
    }

    /** Normalizes a provider stop/finish reason for {@code gen_ai.response.finish_reasons}. */
    public String finishReason(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return UNKNOWN;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String mapped = switch (canonical) {
            case "stop", "end_turn", "completed", "complete", "stop_sequence" -> "stop";
            case "length", "max_tokens", "truncated" -> "length";
            case "tool_calls", "tool_use", "function_call" -> "tool_calls";
            case "content_filter", "safety", "refusal" -> "content_filter";
            case "error", "failed" -> "error";
            case "aborted", "abort", "cancelled", "canceled" -> "aborted";
            default -> canonical;
        };
        return KNOWN_FINISH_REASONS.contains(mapped) ? mapped : OTHER;
    }

    /** Normalizes an arbitrary outcome label into success/error/cancelled/denied/expired/other. */
    public String outcome(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String exact = switch (canonical) {
            case "success", "succeeded", "completed", "complete", "ok", "done" -> SUCCESS;
            case "error", "failed", "failure", "fail", "exception", "timeout", "timed_out" ->
                    ERROR;
            case "cancelled", "canceled", "cancel", "aborted", "abort" -> CANCELLED;
            case "denied", "deny", "rejected", "reject" -> DENIED;
            case "expired", "expire", "expiration" -> EXPIRED;
            default -> null;
        };
        if (exact != null) {
            return exact;
        }
        if (canonical.contains("cancel") || canonical.contains("abort")) {
            return CANCELLED;
        }
        if (canonical.contains("deny") || canonical.contains("denied")
                || canonical.contains("reject")) {
            return DENIED;
        }
        if (canonical.contains("expir")) {
            return EXPIRED;
        }
        if (canonical.contains("fail") || canonical.contains("error")
                || canonical.contains("exception")) {
            return ERROR;
        }
        if (canonical.contains("success") || canonical.contains("complet")) {
            return SUCCESS;
        }
        return OTHER;
    }

    /** Normalizes a token kind into one of the six bounded Usage dimensions. */
    public String kind(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String mapped = switch (canonical.replace("_", "")) {
            case "input", "inputtokens" -> "input";
            case "output", "outputtokens" -> "output";
            case "reasoning", "reasoningtokens" -> "reasoning";
            case "cacheread", "cachereadtokens" -> "cache_read";
            case "cachewrite", "cachewritetokens" -> "cache_write";
            case "total", "totaltokens" -> "total";
            default -> canonical;
        };
        return KNOWN_KINDS.contains(mapped) ? mapped : OTHER;
    }

    /** Normalizes a structured-output strategy into the fixed bounded vocabulary. */
    public String strategy(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String mapped = switch (canonical) {
            case "native_json_schema", "nativejsonschema", "native", "json_schema" ->
                    "native_json_schema";
            case "tool_fallback", "toolfallback", "fallback" -> "tool_fallback";
            case "auto" -> "auto";
            default -> canonical;
        };
        return KNOWN_STRATEGIES.contains(mapped) ? mapped : OTHER;
    }

    /**
     * Normalizes a compaction trigger into the bounded enum vocabulary, reserving {@code unknown}
     * for absent legacy metadata and collapsing unrecognized strings to {@code other}.
     */
    public String compactionTrigger(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return UNKNOWN;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        return KNOWN_COMPACTION_TRIGGERS.contains(canonical) ? canonical : OTHER;
    }

    /**
     * Normalizes a compaction strategy identifier into a bounded vocabulary so arbitrary names or
     * instructions cannot inflate metric cardinality.
     */
    public String compactionStrategy(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return UNKNOWN;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String mapped = switch (canonical) {
            case "default", "default_compaction", "defaultcompactionstrategy" -> "default";
            case "deterministic", "heuristic" -> "deterministic";
            case "model", "model_summary", "llm", "llm_summary", "summarizer" -> "model";
            case "summary" -> "summary";
            case "sliding_window", "slidingwindow" -> "sliding_window";
            case "truncate", "truncation" -> "truncate";
            case "custom" -> "custom";
            default -> canonical;
        };
        return KNOWN_COMPACTION_STRATEGIES.contains(mapped) ? mapped : OTHER;
    }

    /** Normalizes a {@link CompactionStatus} to its lowercase bounded outcome tag. */
    public String compactionStatus(CompactionStatus status) {
        if (status == null) {
            return UNKNOWN;
        }
        return switch (status) {
            case APPLIED -> "applied";
            case SKIPPED -> "skipped";
            case FAILED -> "failed";
            case CANCELLED -> "cancelled";
            default -> OTHER;
        };
    }

    /** Normalizes a compaction skip reason to the bounded vocabulary. */
    public String compactionSkipReason(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return UNKNOWN;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        return KNOWN_COMPACTION_SKIP_REASONS.contains(canonical) ? canonical : OTHER;
    }

    /** Normalizes a context token estimate provenance name into the fixed enum vocabulary. */
    public String estimateSource(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return UNKNOWN;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        return KNOWN_ESTIMATE_SOURCES.contains(canonical) ? canonical : OTHER;
    }

    /** Buckets a free-form validation reason so arbitrary provider text never becomes a tag. */
    public String reason(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        if (KNOWN_REASONS.contains(canonical)) {
            return canonical;
        }
        if (canonical.contains("schema") || canonical.contains("required")
                || canonical.contains("violation")) {
            return "schema_violation";
        }
        if (canonical.contains("decode") || canonical.contains("deserial")
                || canonical.contains("type_mismatch")) {
            return "decode_error";
        }
        if ((canonical.contains("json") && (canonical.contains("syntax")
                || canonical.contains("parse") || canonical.contains("malformed")))
                || canonical.contains("syntax")) {
            return "json_syntax";
        }
        if (canonical.equals("empty") || canonical.contains("empty_output")
                || canonical.equals("blank")) {
            return "empty";
        }
        return OTHER;
    }

    /** Buckets a draft reset diagnostic string so free-form text never explodes cardinality. */
    public String draftResetReason(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        if (canonical.contains("timeout") || canonical.contains("timed_out")) {
            return "timeout";
        }
        if (canonical.contains("fallback") || canonical.contains("route")) {
            return "model_fallback";
        }
        if (canonical.contains("cancel") || canonical.contains("abort")) {
            return "aborted";
        }
        if (canonical.contains("retry") || canonical.contains("regenerate")) {
            return "retry";
        }
        if (canonical.contains("error") || canonical.contains("fail")) {
            return "error";
        }
        return OTHER;
    }

    /** Normalizes a {@code LoopGuard} intervention action into the bounded vocabulary. */
    public String loopGuardAction(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        if (KNOWN_LOOP_GUARD_ACTIONS.contains(canonical)) {
            return canonical;
        }
        if (canonical.contains("correct")) {
            return "self_correct";
        }
        if (canonical.contains("terminat") || canonical.contains("stop")
                || canonical.contains("abort")) {
            return "terminate";
        }
        if (canonical.contains("warn")) {
            return "warn";
        }
        if (canonical.contains("pause") || canonical.contains("suspend")) {
            return "pause";
        }
        return OTHER;
    }

    /** Normalizes a {@link SuspensionKind} into its low-cardinality tag value. */
    public String suspensionKind(SuspensionKind kind) {
        if (kind == null) {
            return OTHER;
        }
        return switch (kind) {
            case APPROVAL -> "approval";
            case USER_INPUT -> "user_input";
            case CHILD_WAIT -> "child_wait";
            default -> OTHER;
        };
    }

    /** Normalizes an approval or suspension decision string into bounded tags. */
    public String decision(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String exact = switch (canonical) {
            case "approve", "approved", "approval", "allow", "allowed" -> "approve";
            case "answered", "answer", "submitted", "submit" -> "answered";
            case "deny", "denied", "reject", "rejected" -> "deny";
            case "expired", "expire" -> "expired";
            case "cancelled", "canceled", "cancel", "aborted" -> "cancelled";
            default -> null;
        };
        if (exact != null) {
            return exact;
        }
        if (canonical.contains("approv") || canonical.contains("allow")) {
            return "approve";
        }
        if (canonical.contains("answer") || canonical.contains("submit")) {
            return "answered";
        }
        if (canonical.contains("deny") || canonical.contains("denied")
                || canonical.contains("reject")) {
            return "deny";
        }
        if (canonical.contains("expir")) {
            return "expired";
        }
        if (canonical.contains("cancel") || canonical.contains("abort")) {
            return "cancelled";
        }
        return OTHER;
    }

    /** Maps a 1.0 {@link SuspensionItem} to its low-cardinality resolution decision tag. */
    public String decision(SuspensionItem item) {
        if (item == null || item.state() == null) {
            return OTHER;
        }
        return decision(item.kind(), item.state());
    }

    /** Maps a suspension kind and item state to a bounded decision tag. */
    public String decision(SuspensionKind kind, ItemState state) {
        if (state == null) {
            return OTHER;
        }
        return switch (state) {
            case ANSWERED -> kind == SuspensionKind.APPROVAL ? "approve" : "answered";
            case DENIED -> "deny";
            case EXPIRED -> "expired";
            case CANCELLED -> "cancelled";
            case PENDING -> OTHER;
            default -> OTHER;
        };
    }

    /** Normalizes an {@link OutcomeDisposition} to its lowercase bounded tag value. */
    public String disposition(OutcomeDisposition disposition) {
        if (disposition == null) {
            return OTHER;
        }
        return switch (disposition) {
            case CONFIRM_SUCCEEDED -> "confirm_succeeded";
            case CONFIRM_FAILED -> "confirm_failed";
            case AUTHORIZE_RETRY -> "authorize_retry";
            case TERMINATE_RUN -> "terminate_run";
            default -> OTHER;
        };
    }

    /**
     * Normalizes an ISO 4217 three-letter currency code to lowercase, collapsing absent values to
     * {@code unknown} and malformed codes to {@code other}.
     */
    public String currency(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return UNKNOWN;
        }
        if (cleaned.length() != 3) {
            return OTHER;
        }
        for (int index = 0; index < cleaned.length(); index++) {
            char ch = cleaned.charAt(index);
            if (ch < 'a' || ch > 'z') {
                return OTHER;
            }
        }
        return cleaned;
    }

    /** Returns the immutable allowed provider set. */
    public Set<String> allowedProviders() {
        return allowedProviders;
    }

    /** Returns the immutable allowed model set. */
    public Set<String> allowedModels() {
        return allowedModels;
    }

    /** Returns the immutable allowed tool name set. */
    public Set<String> allowedToolNames() {
        return allowedToolNames;
    }

    /** Trims and lowercases text using a locale-independent rule. */
    private static String clean(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    /** Returns the normalized value only when it is present in the immutable allowlist. */
    private static String allowlisted(String raw, Set<String> allowlist) {
        Objects.requireNonNull(allowlist, "allowlist");
        String normalized = clean(raw);
        if (normalized.isEmpty() || !allowlist.contains(normalized)) {
            return OTHER;
        }
        return normalized;
    }
}
