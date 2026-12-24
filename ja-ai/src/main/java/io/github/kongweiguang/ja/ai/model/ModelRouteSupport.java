/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java routing helpers for official vendor origin verification, protocol defaults, and
 * deterministic endpoint expansion across the built-in wire protocols.
 *
 * <p>Centralizing origin checks ensures default vendor credential identifiers are never assigned
 * to custom or official-compatible proxy origins. Centralizing endpoint resolution expands bare
 * bases, versioned bases, templates, and complete endpoints exactly once, preserving raw query
 * parameters while failing fast on conflicting protocol suffixes or Gemini model URLs.
 *
 * @author kongweiguang
 */
public final class ModelRouteSupport {
    /** Default credential identifier for official OpenAI endpoints. */
    public static final String OPENAI_CREDENTIAL_ID = "OPENAI_API_KEY";
    /** Default credential identifier for official Anthropic endpoints. */
    public static final String ANTHROPIC_CREDENTIAL_ID = "ANTHROPIC_API_KEY";
    /** Default credential identifier for official Google Gemini endpoints. */
    public static final String GEMINI_CREDENTIAL_ID = "GEMINI_API_KEY";
    /** Canonical OpenAI API base URI. */
    public static final URI DEFAULT_OPENAI_BASE_URL = URI.create("https://api.openai.com/v1");
    /** Canonical Anthropic API base URI. */
    public static final URI DEFAULT_ANTHROPIC_BASE_URL = URI.create("https://api.anthropic.com/v1");
    /** Canonical Google Gemini API base URI. */
    public static final URI DEFAULT_GEMINI_BASE_URL =
            URI.create("https://generativelanguage.googleapis.com/v1beta");

    private static final String OPENAI_ORIGIN = "https://api.openai.com:443";
    private static final String ANTHROPIC_ORIGIN = "https://api.anthropic.com:443";
    private static final String GEMINI_ORIGIN = "https://generativelanguage.googleapis.com:443";

    private static final String OPENAI_COMPLETIONS_SUFFIX = "/chat/completions";
    private static final String OPENAI_RESPONSES_SUFFIX = "/responses";
    private static final String ANTHROPIC_MESSAGES_SUFFIX = "/messages";
    private static final List<String> TERMINAL_SUFFIXES = List.of(
            OPENAI_COMPLETIONS_SUFFIX, OPENAI_RESPONSES_SUFFIX, ANTHROPIC_MESSAGES_SUFFIX);
    private static final String STREAM_GENERATE_ACTION = ":streamGenerateContent";
    private static final String MODEL_PLACEHOLDER = "{model}";
    private static final String MODEL_ID_PLACEHOLDER = "{modelId}";
    private static final String MOCK_ENDPOINT = "http://localhost/mock";
    private static final Pattern GEMINI_MODEL_ACTION =
            Pattern.compile("/models/([^/?#:]+):streamGenerateContent");
    private static final Pattern VERSION_SEGMENT =
            Pattern.compile("v\\d+(?:(?:alpha|beta)\\d*)?");
    private static final Pattern ENCODED_PATH_BREAKER =
            Pattern.compile("%2f|%5c", Pattern.CASE_INSENSITIVE);

    /** Prevents instantiation of this static utility class. */
    private ModelRouteSupport() {
    }

    /**
     * Returns the default provider identifier for a protocol, using {@code custom} for unknown or
     * extension-defined protocols.
     *
     * @param api protocol identifier
     * @return default provider identifier
     * @throws NullPointerException when {@code api} is {@code null}
     */
    public static String defaultProvider(String api) {
        Objects.requireNonNull(api, "api");
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES -> "openai";
            case ModelApi.ANTHROPIC_MESSAGES -> "anthropic";
            case ModelApi.GOOGLE_GEMINI -> "google";
            case ModelApi.MOCK -> "mock";
            default -> "custom";
        };
    }

    /**
     * Selects the compatibility profile appropriate to a protocol and endpoint. Official vendor
     * HTTPS origins use {@link CompatibilityProfile#standard()}; custom origins stay conservative.
     *
     * @param api protocol identifier
     * @param endpoint complete protocol endpoint, or {@code null} when unavailable
     * @return compatibility profile matching the protocol origin
     * @throws NullPointerException when {@code api} is {@code null}
     */
    public static CompatibilityProfile defaultCompatibility(String api, URI endpoint) {
        Objects.requireNonNull(api, "api");
        return switch (api) {
            case ModelApi.MOCK -> CompatibilityProfile.standard();
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES,
                    ModelApi.ANTHROPIC_MESSAGES, ModelApi.GOOGLE_GEMINI ->
                    isOfficialOrigin(api, endpoint)
                            ? CompatibilityProfile.standard()
                            : CompatibilityProfile.conservative();
            default -> CompatibilityProfile.conservative();
        };
    }

    /**
     * Returns whether {@code endpoint} matches the canonical official HTTPS origin (with no
     * embedded userinfo) for {@code api}.
     */
    public static boolean isOfficialOrigin(String api, URI endpoint) {
        return defaultCredentialId(api, endpoint) != null;
    }

    /**
     * Returns the official vendor credential identifier only when both protocol and normalized
     * origin ({@code scheme://host:effectivePort}) match the canonical vendor origin over HTTPS
     * without embedded userinfo; otherwise returns {@code null}.
     */
    public static String defaultCredentialId(String api, URI endpoint) {
        if (api == null) {
            return null;
        }
        String origin = normalizedOrigin(endpoint);
        if (origin == null || endpoint.getUserInfo() != null) {
            return null;
        }
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES ->
                    OPENAI_ORIGIN.equals(origin) ? OPENAI_CREDENTIAL_ID : null;
            case ModelApi.ANTHROPIC_MESSAGES ->
                    ANTHROPIC_ORIGIN.equals(origin) ? ANTHROPIC_CREDENTIAL_ID : null;
            case ModelApi.GOOGLE_GEMINI ->
                    GEMINI_ORIGIN.equals(origin) ? GEMINI_CREDENTIAL_ID : null;
            default -> null;
        };
    }

    /**
     * Selects protocol defaults with origin-aware presets for all built-in protocols: official
     * origins receive protocol-specific capabilities while custom origins stay conservative.
     *
     * @param api protocol identifier
     * @param endpoint complete protocol endpoint, or {@code null} when unavailable
     * @return the capability preset for the protocol and endpoint
     * @throws NullPointerException when {@code api} is {@code null}
     */
    public static ModelCapabilities defaultCapabilities(String api, URI endpoint) {
        Objects.requireNonNull(api, "api");
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES ->
                    isOfficialOrigin(api, endpoint)
                            ? ModelCapabilities.openAiOfficialDefaults()
                            : ModelCapabilities.conservative();
            case ModelApi.ANTHROPIC_MESSAGES ->
                    isOfficialOrigin(api, endpoint)
                            ? ModelCapabilities.anthropicOfficialDefaults()
                            : ModelCapabilities.conservative();
            case ModelApi.GOOGLE_GEMINI ->
                    isOfficialOrigin(api, endpoint)
                            ? ModelCapabilities.geminiOfficialDefaults()
                            : ModelCapabilities.conservative();
            case ModelApi.MOCK -> ModelCapabilities.openAiOfficialDefaults();
            default -> ModelCapabilities.conservative();
        };
    }

    /**
     * Resolves a complete endpoint for one built-in protocol from an optional base URL, versioned
     * base, template, or complete endpoint. Expansion is deterministic and idempotent, strips
     * fragments, preserves raw query parameters for HTTP protocols, and normalizes Gemini's single
     * {@code alt=sse} parameter.
     *
     * @param api protocol identifier
     * @param model upstream model identifier used by Gemini action paths
     * @param baseOrEndpoint optional base URL, versioned base, template, or complete endpoint;
     *     {@code null} or blank selects the protocol's canonical official base
     * @return resolved absolute HTTP(S) endpoint
     * @throws JaException when the protocol is unsupported, the URI is malformed or non-HTTP(S),
     *     or the path/query conflicts with protocol rules
     */
    public static URI resolveEndpoint(String api, String model, String baseOrEndpoint) {
        if (api == null || api.isBlank()) {
            throw JaException.invalidArgument("Unsupported model api: " + api);
        }
        return switch (api) {
            case ModelApi.MOCK -> resolveMockEndpoint(baseOrEndpoint);
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES,
                    ModelApi.ANTHROPIC_MESSAGES -> resolveStandardEndpoint(api, baseOrEndpoint);
            case ModelApi.GOOGLE_GEMINI -> resolveGeminiEndpointInternal(model, baseOrEndpoint);
            default -> throw JaException.invalidArgument("Unsupported model api: " + api);
        };
    }

    /**
     * Computes {@code scheme://host:effectivePort} in lower case, or {@code null} when the URI is
     * missing a scheme or host.
     */
    public static String normalizedOrigin(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            return null;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port == -1) {
            if ("https".equals(scheme)) {
                port = 443;
            } else if ("http".equals(scheme)) {
                port = 80;
            }
        }
        return scheme + "://" + host + ":" + port;
    }

    /** Compares two endpoints by normalized origin, treating missing origins as distinct. */
    public static boolean sameOrigin(URI left, URI right) {
        String leftOrigin = normalizedOrigin(left);
        String rightOrigin = normalizedOrigin(right);
        return leftOrigin != null && leftOrigin.equals(rightOrigin);
    }

    /**
     * Normalizes a Gemini model identifier by trimming whitespace and stripping a single leading
     * {@code models/} prefix, rejecting blank, path-breaking, or encoded-separator values.
     */
    public static String normalizeGeminiModelName(String modelName) {
        Objects.requireNonNull(modelName, "modelName");
        String trimmed = modelName.strip();
        String normalized = trimmed.startsWith("models/")
                ? trimmed.substring("models/".length())
                : trimmed;
        if (normalized.isEmpty()) {
            throw JaException.invalidArgument("Gemini model name must not be blank");
        }
        if (ENCODED_PATH_BREAKER.matcher(normalized).find()) {
            throw JaException.invalidArgument(
                    "Invalid encoded character in Gemini model name: " + normalized);
        }
        for (int index = 0; index < normalized.length(); index++) {
            char ch = normalized.charAt(index);
            if (ch == '/' || ch == '\\' || ch == '?' || ch == '#' || Character.isWhitespace(ch)) {
                throw JaException.invalidArgument(
                        "Invalid character in Gemini model name: " + normalized);
            }
        }
        return normalized;
    }

    /**
     * Resolves a canonical Gemini streaming endpoint for {@code modelName} from a base URL, a
     * {@code {model}}/{@code {modelId}} template, or an explicit model-specific endpoint.
     *
     * <p>Delegates to {@link #resolveEndpoint(String, String, String)} so Gemini shares the same
     * validation, origin expansion, query normalization, and idempotence contract as every other
     * protocol.
     */
    public static URI resolveGeminiEndpoint(String modelName, String baseOrEndpoint) {
        return resolveEndpoint(ModelApi.GOOGLE_GEMINI, modelName, baseOrEndpoint);
    }

    /**
     * Extracts the base URL from an expanded Gemini {@code /models/<model>:streamGenerateContent}
     * endpoint (dropping {@code alt=sse} and any fragment) so derived model references such as
     * compaction summary routes never inherit another model's concrete action path.
     *
     * <p>Returns {@code null} for {@code null} or blank input, which composes directly with
     * {@link #resolveGeminiEndpoint(String, String)}.
     */
    public static String extractGeminiBaseUrl(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return null;
        }
        String withoutFragment = stripFragment(endpoint.strip());
        int queryIndex = withoutFragment.indexOf('?');
        String basePart = queryIndex < 0 ? withoutFragment : withoutFragment.substring(0, queryIndex);
        String query = queryIndex < 0 ? null : withoutFragment.substring(queryIndex + 1);
        Matcher matcher = GEMINI_MODEL_ACTION.matcher(basePart);
        if (matcher.find()) {
            String prefix = stripTrailingSlashes(basePart.substring(0, matcher.start()));
            String remainingQuery = removeAltSse(query);
            return remainingQuery == null ? prefix : prefix + "?" + remainingQuery;
        }
        String normalizedBase = stripTrailingSlashes(basePart);
        return query == null || query.isBlank() ? normalizedBase : normalizedBase + "?" + query;
    }

    /** Resolves a mock endpoint, validating any explicit HTTP(S) URI. */
    private static URI resolveMockEndpoint(String baseOrEndpoint) {
        if (baseOrEndpoint == null || baseOrEndpoint.isBlank()) {
            return URI.create(MOCK_ENDPOINT);
        }
        String raw = baseOrEndpoint.strip();
        validateHttpUri(raw);
        return parseUri(raw);
    }

    /** Resolves a non-Gemini HTTP protocol endpoint with idempotent path and raw query handling. */
    private static URI resolveStandardEndpoint(String api, String baseOrEndpoint) {
        String defaultBase = ModelApi.ANTHROPIC_MESSAGES.equals(api)
                ? DEFAULT_ANTHROPIC_BASE_URL.toString()
                : DEFAULT_OPENAI_BASE_URL.toString();
        String suffix = switch (api) {
            case ModelApi.OPENAI_COMPLETIONS -> OPENAI_COMPLETIONS_SUFFIX;
            case ModelApi.OPENAI_RESPONSES -> OPENAI_RESPONSES_SUFFIX;
            case ModelApi.ANTHROPIC_MESSAGES -> ANTHROPIC_MESSAGES_SUFFIX;
            default -> throw JaException.invalidArgument("Unsupported model api: " + api);
        };
        String raw = baseOrEndpoint == null || baseOrEndpoint.isBlank()
                ? defaultBase
                : baseOrEndpoint.strip();
        String withoutFragment = stripFragment(raw);
        int queryIndex = withoutFragment.indexOf('?');
        String basePart = queryIndex < 0 ? withoutFragment : withoutFragment.substring(0, queryIndex);
        String query = queryIndex < 0 ? null : withoutFragment.substring(queryIndex + 1);

        validateHttpUri(withoutFragment);
        String pathPart = stripTrailingSlashes(basePart);
        String lowerPath = pathPart.toLowerCase(Locale.ROOT);
        if (lowerPath.endsWith(suffix)) {
            return reattachQuery(pathPart, query);
        }
        if (endsWithOtherTerminalSuffix(lowerPath, suffix)
                || pathPart.contains(STREAM_GENERATE_ACTION)) {
            throw JaException.invalidArgument(
                    "Endpoint path conflicts with protocol " + api + ": " + basePart);
        }
        if (endsWithVersionSegment(pathPart)) {
            pathPart = pathPart + suffix;
        } else {
            pathPart = pathPart + "/v1" + suffix;
        }
        return reattachQuery(pathPart, query);
    }

    /** Resolves a Gemini endpoint through explicit model actions, templates, or base expansion. */
    private static URI resolveGeminiEndpointInternal(String modelName, String baseOrEndpoint) {
        String normalizedModel = normalizeGeminiModelName(modelName);
        String raw = baseOrEndpoint == null || baseOrEndpoint.isBlank()
                ? DEFAULT_GEMINI_BASE_URL.toString()
                : baseOrEndpoint.strip();
        String withoutFragment = stripFragment(raw);
        int queryIndex = withoutFragment.indexOf('?');
        String basePart = queryIndex < 0 ? withoutFragment : withoutFragment.substring(0, queryIndex);
        String query = queryIndex < 0 ? null : withoutFragment.substring(queryIndex + 1);

        validateHttpUri(withoutFragment
                .replace(MODEL_PLACEHOLDER, "model")
                .replace(MODEL_ID_PLACEHOLDER, "model"));
        String pathPart = stripTrailingSlashes(basePart);
        String rawPath = rawPath(pathPart);
        if (ENCODED_PATH_BREAKER.matcher(rawPath).find()) {
            throw JaException.invalidArgument(
                    "Gemini endpoint path must not contain encoded path separators: " + basePart);
        }
        String lowerPath = rawPath.toLowerCase(Locale.ROOT);
        for (String terminal : TERMINAL_SUFFIXES) {
            if (lowerPath.endsWith(terminal)) {
                throw JaException.invalidArgument(
                        "Gemini endpoint path conflicts with protocol suffix "
                                + terminal + ": " + basePart);
            }
        }

        String resolvedPathPart;
        Matcher matcher = GEMINI_MODEL_ACTION.matcher(pathPart);
        if (matcher.find()) {
            String segment = matcher.group(1);
            int segmentStart = matcher.start(1);
            int segmentEnd = matcher.end(1);
            if (matcher.find()) {
                throw JaException.invalidArgument(
                        "Gemini endpoint must contain at most one /models/{model}:streamGenerateContent segment");
            }
            if (isModelPlaceholder(segment)) {
                resolvedPathPart = pathPart.substring(0, segmentStart)
                        + normalizedModel
                        + pathPart.substring(segmentEnd);
            } else if (segment.equals(normalizedModel)) {
                resolvedPathPart = pathPart;
            } else {
                throw JaException.invalidArgument(
                        "Gemini endpoint model '" + segment
                                + "' conflicts with requested model '" + normalizedModel + "'");
            }
        } else if (pathPart.contains(MODEL_PLACEHOLDER) || pathPart.contains(MODEL_ID_PLACEHOLDER)) {
            resolvedPathPart = pathPart
                    .replace(MODEL_PLACEHOLDER, normalizedModel)
                    .replace(MODEL_ID_PLACEHOLDER, normalizedModel);
            if (!resolvedPathPart.contains(STREAM_GENERATE_ACTION)) {
                resolvedPathPart = appendGeminiAction(resolvedPathPart, normalizedModel);
            }
        } else if (pathPart.contains(STREAM_GENERATE_ACTION)) {
            resolvedPathPart = pathPart;
        } else {
            resolvedPathPart = appendGeminiAction(pathPart, normalizedModel);
        }

        String finalQuery = normalizeGeminiQuery(query);
        return parseUri(resolvedPathPart + "?" + finalQuery);
    }

    /** Appends a Gemini streaming action relative to a versioned segment or canonical v1beta base. */
    private static String appendGeminiAction(String path, String normalizedModel) {
        if (endsWithVersionSegment(path)) {
            return path + "/models/" + normalizedModel + STREAM_GENERATE_ACTION;
        }
        return path + "/v1beta/models/" + normalizedModel + STREAM_GENERATE_ACTION;
    }

    /** Returns whether a matched path segment is a supported model template placeholder. */
    private static boolean isModelPlaceholder(String segment) {
        return MODEL_PLACEHOLDER.equals(segment) || MODEL_ID_PLACEHOLDER.equals(segment);
    }

    /** Removes any RFC 3986 fragment component before path/query manipulation. */
    private static String stripFragment(String value) {
        int fragmentIndex = value.indexOf('#');
        return fragmentIndex < 0 ? value : value.substring(0, fragmentIndex);
    }

    /** Removes trailing slashes while preserving the scheme delimiter ({@code ://}). */
    private static String stripTrailingSlashes(String value) {
        int schemeEnd = value.indexOf("://");
        int minLength = schemeEnd < 0 ? 0 : schemeEnd + 3;
        String result = value;
        while (result.length() > minLength && result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    /** Extracts the raw path portion from a validated hierarchical HTTP(S) URI string. */
    private static String rawPath(String uriText) {
        int schemeEnd = uriText.indexOf("://");
        if (schemeEnd < 0) {
            return "";
        }
        int pathStart = uriText.indexOf('/', schemeEnd + 3);
        return pathStart < 0 ? "" : uriText.substring(pathStart);
    }

    /** Returns whether the final raw path segment matches a version marker such as v1beta. */
    private static boolean endsWithVersionSegment(String pathPart) {
        String path = rawPath(pathPart);
        int lastSlash = path.lastIndexOf('/');
        String segment = lastSlash < 0 ? path : path.substring(lastSlash + 1);
        return VERSION_SEGMENT.matcher(segment).matches();
    }

    /** Returns whether the lower-case path ends with another protocol's terminal suffix. */
    private static boolean endsWithOtherTerminalSuffix(String lowerPath, String ownSuffix) {
        for (String terminal : TERMINAL_SUFFIXES) {
            if (!terminal.equals(ownSuffix) && lowerPath.endsWith(terminal)) {
                return true;
            }
        }
        return false;
    }

    /** Reattaches a raw query string verbatim when present. */
    private static URI reattachQuery(String pathPart, String query) {
        String value = query == null || query.isEmpty() ? pathPart : pathPart + "?" + query;
        return parseUri(value);
    }

    /**
     * Normalizes Gemini's query string: rejects conflicting {@code alt} values, collapses duplicate
     * {@code alt=sse} entries into one, preserves all other raw parameters in order, and appends
     * {@code alt=sse} when absent.
     */
    private static String normalizeGeminiQuery(String query) {
        List<String> params = new ArrayList<>();
        boolean altSeen = false;
        if (query != null && !query.isEmpty()) {
            for (String param : query.split("&", -1)) {
                if (param.isEmpty()) {
                    continue;
                }
                int equalsIndex = param.indexOf('=');
                String name = equalsIndex < 0 ? param : param.substring(0, equalsIndex);
                String value = equalsIndex < 0 ? null : param.substring(equalsIndex + 1);
                if ("alt".equalsIgnoreCase(name)) {
                    if (!"sse".equalsIgnoreCase(value)) {
                        throw JaException.invalidArgument(
                                "Gemini endpoint alt parameter must be sse: " + param);
                    }
                    if (!altSeen) {
                        params.add("alt=sse");
                        altSeen = true;
                    }
                    continue;
                }
                params.add(param);
            }
        }
        if (!altSeen) {
            params.add("alt=sse");
        }
        return String.join("&", params);
    }

    /** Drops {@code alt=sse} and empty segments when converting an action URL back to a base URL. */
    private static String removeAltSse(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String param : query.split("&")) {
            if (!param.isEmpty() && !"alt=sse".equalsIgnoreCase(param)) {
                kept.add(param);
            }
        }
        return kept.isEmpty() ? null : String.join("&", kept);
    }

    /** Validates that a URI is absolute HTTP(S) with a non-null host, allowing embedded userinfo. */
    private static void validateHttpUri(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid model endpoint: " + value);
        }
        String scheme = uri.getScheme();
        if (scheme == null || uri.getHost() == null
                || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw JaException.invalidArgument(
                    "Model endpoint must be an absolute http(s) URI: " + value);
        }
    }

    /** Parses a URI and translates syntax failures into the module's client error. */
    private static URI parseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid model endpoint: " + value);
        }
    }
}
