/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.infrastructure;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Maps event metadata onto strictly bounded, low-cardinality metric tags and observation keys.
 *
 * <p>Identities, prompts, raw tool arguments, exception messages, URLs, file names, and unlisted
 * tool names are never emitted. Every unknown value collapses to {@code other}.
 *
 * @author kongweiguang
 */
public final class LowCardinalityTags {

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
    private static final Set<String> KNOWN_ESTIMATE_SOURCES = Set.of(
            "heuristic",
            "calibrated",
            "provider_plus_delta");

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
            case "mock" -> "mock";
            default -> canonical;
        };
        return KNOWN_APIS.contains(mapped) ? mapped : OTHER;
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

    /** Normalizes an approval decision string into approve/deny/expired/cancelled/other. */
    public String decision(String raw) {
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) {
            return OTHER;
        }
        String canonical = cleaned.replace('-', '_').replace(' ', '_');
        String exact = switch (canonical) {
            case "approve", "approved", "approval", "allow", "allowed" -> "approve";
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

    /** Maps an approval view to its low-cardinality resolution decision. */
    public String decision(ApprovalView view) {
        if (view == null) {
            return OTHER;
        }
        if (view.status() == ApprovalStatus.CANCELLED) {
            return "cancelled";
        }
        if (view.resolution() != null) {
            ApprovalDecision decision = view.resolution().decision();
            return switch (decision) {
                case APPROVE -> "approve";
                case DENY -> "deny";
                case EXPIRED -> "expired";
            };
        }
        return switch (view.status()) {
            case APPROVED -> "approve";
            case DENIED -> "deny";
            case EXPIRED -> "expired";
            case CANCELLED -> "cancelled";
            case PENDING -> OTHER;
        };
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
