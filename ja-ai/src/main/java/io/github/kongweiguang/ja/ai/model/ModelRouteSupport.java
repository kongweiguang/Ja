/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
 * to custom or official-compatible proxy origins. Centralizing endpoint resolution parses each
 * endpoint URI once, inspects only raw URI components, and expands bare bases, versioned bases,
 * templates, and complete endpoints exactly once while failing fast on conflicting protocol
 * suffixes, embedded userinfo, invalid ports, or invalid Gemini model URLs.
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
    private static final String GENERATE_CONTENT_ACTION = ":generateContent";
    private static final String MODEL_PLACEHOLDER = "{model}";
    private static final String MODEL_ID_PLACEHOLDER = "{modelId}";
    private static final String MOCK_ENDPOINT = "http://localhost/mock";
    private static final String REDACTED_ENDPOINT = "<invalid-endpoint>";
    private static final Pattern GEMINI_MODEL_ACTION =
            Pattern.compile("/models/([^/?#:]+):streamGenerateContent$");
    private static final Pattern GEMINI_PLACEHOLDER_PATH = Pattern.compile(
            "/models/(?:\\{model}|\\{modelId\\}):streamGenerateContent$");
    private static final Pattern VERSION_SEGMENT =
            Pattern.compile("v\\d+(?:(?:alpha|beta)\\d*)?", Pattern.CASE_INSENSITIVE);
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
        if (api == null || endpoint == null || endpoint.getRawUserInfo() != null) {
            return null;
        }
        String origin = normalizedOrigin(endpoint);
        if (origin == null) {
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
     * Compares two endpoints by normalized origin and raw userinfo so embedded credentials are
     * never treated as the same trust origin as an unauthenticated authority.
     */
    public static boolean sameTrustOrigin(URI left, URI right) {
        if (left == null || right == null || !sameOrigin(left, right)) {
            return false;
        }
        return Objects.equals(left.getRawUserInfo(), right.getRawUserInfo());
    }

    /**
     * Redacts embedded userinfo and non-harmless query content from a URI for logs and errors,
     * keeping only the harmless {@code alt=sse} query intact.
     */
    public static String redactEndpoint(URI uri) {
        if (uri == null) {
            return REDACTED_ENDPOINT;
        }
        try {
            StringBuilder result = new StringBuilder();
            String scheme = uri.getScheme();
            String authority = uri.getRawAuthority();
            if (scheme != null && authority != null) {
                result.append(scheme).append("://");
                int userInfoSeparator = authority.lastIndexOf('@');
                if (userInfoSeparator >= 0) {
                    authority = authority.substring(userInfoSeparator + 1);
                }
                result.append(authority);
                String rawPath = uri.getRawPath();
                if (rawPath != null) {
                    result.append(rawPath);
                }
            } else {
                String rawPath = uri.getRawPath();
                if (rawPath != null) {
                    result.append(rawPath);
                }
            }
            String rawQuery = uri.getRawQuery();
            if (rawQuery != null && !rawQuery.isEmpty()) {
                result.append('?');
                result.append(isHarmlessAltSseQuery(rawQuery) ? rawQuery : "<redacted>");
            }
            return result.toString();
        } catch (RuntimeException error) {
            return REDACTED_ENDPOINT;
        }
    }

    /**
     * Parses and redacts a raw endpoint string for safe diagnostics; malformed input returns a
     * fixed placeholder instead of echoing possible secret fragments.
     */
    public static String redactEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return REDACTED_ENDPOINT;
        }
        try {
            return redactEndpoint(URI.create(raw.strip()));
        } catch (IllegalArgumentException error) {
            return REDACTED_ENDPOINT;
        }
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
            if (ch == '/' || ch == '\\' || ch == ':' || ch == '?' || ch == '#'
                    || Character.isWhitespace(ch)) {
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
     * Validates that {@code endpoint} is non-null without embedded userinfo and, for built-in HTTP
     * protocols (or when {@code api} is {@code null}), enforces an absolute {@code http}/{@code
     * https} scheme, non-blank host, and explicit TCP port in {@code 1..65535}.
     *
     * @param api protocol identifier, or {@code null} to always enforce HTTP(S) rules
     * @param endpoint endpoint URI to validate
     * @return validated endpoint URI
     * @throws NullPointerException when {@code endpoint} is {@code null}
     * @throws JaException when the endpoint violates scheme, host, port, or userinfo constraints
     */
    public static URI validateEndpoint(String api, URI endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        if (endpoint.getRawUserInfo() != null) {
            throw JaException.invalidArgument("Model endpoint must not contain embedded userinfo");
        }
        if (api == null || isBuiltInHttpProtocol(api)) {
            String scheme = endpoint.getScheme();
            String host = endpoint.getHost();
            if (scheme == null
                    || host == null
                    || host.isBlank()
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw JaException.invalidArgument(
                        "Model endpoint must be an absolute http(s) URI: " + redactEndpoint(endpoint));
            }
            validateExplicitPort(endpoint);
        }
        return endpoint;
    }

    /** Returns whether {@code api} is one of the four built-in HTTP streaming protocols. */
    private static boolean isBuiltInHttpProtocol(String api) {
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES,
                    ModelApi.ANTHROPIC_MESSAGES, ModelApi.GOOGLE_GEMINI -> true;
            default -> false;
        };
    }

    /**
     * Retargets an already resolved Gemini streaming endpoint to another model without re-expanding
     * its path. Concrete {@code /models/<model>:streamGenerateContent} paths keep their prefix and
     * query normalization; opaque custom action paths cannot be retargeted safely.
     */
    public static URI retargetGeminiEndpoint(URI primaryEndpoint, String targetModel) {
        Objects.requireNonNull(primaryEndpoint, "primaryEndpoint");
        String normalizedTarget = normalizeGeminiModelName(targetModel);
        validateEndpoint(ModelApi.GOOGLE_GEMINI, primaryEndpoint);
        String rawPath = primaryEndpoint.getRawPath();
        if (rawPath == null) {
            rawPath = "";
        }
        Matcher matcher = GEMINI_MODEL_ACTION.matcher(rawPath);
        if (!matcher.find()) {
            throw JaException.invalidArgument(
                    "Cannot retarget opaque Gemini endpoint to another model; configure an explicit baseUrl");
        }
        String existingModel = matcher.group(1);
        String normalizedQuery = normalizeGeminiQuery(primaryEndpoint.getRawQuery());
        String rawQuery = primaryEndpoint.getRawQuery();
        if (existingModel.equals(normalizedTarget)
                && Objects.equals(rawQuery, normalizedQuery)) {
            return primaryEndpoint;
        }
        String targetPath = existingModel.equals(normalizedTarget)
                ? rawPath
                : rawPath.substring(0, matcher.start(1))
                        + normalizedTarget
                        + rawPath.substring(matcher.end(1));
        return buildEndpointUri(primaryEndpoint, targetPath, normalizedQuery);
    }

    /**
     * Ensures a resolved Gemini endpoint carries the normalized {@code alt=sse} query without
     * touching its path or re-expanding any model action.
     */
    public static URI ensureGeminiStreamQuery(URI endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        String rawQuery = endpoint.getRawQuery();
        String normalizedQuery = normalizeGeminiQuery(rawQuery);
        if (Objects.equals(rawQuery, normalizedQuery)) {
            return endpoint;
        }
        return buildEndpointUri(endpoint, endpoint.getRawPath(), normalizedQuery);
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
        String normalizedBasePart = normalizeRawPath(basePart);
        Matcher matcher = GEMINI_MODEL_ACTION.matcher(normalizedBasePart);
        if (matcher.find()) {
            String prefix = stripTrailingSlashes(
                    normalizedBasePart.substring(0, matcher.start()));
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
        return parseHttpUri(baseOrEndpoint.strip());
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
        URI uri = parseHttpUri(raw);
        String path = normalizeRawPath(uri.getRawPath());
        String lowerPath = path.toLowerCase(Locale.ROOT);
        if (endsWithOtherTerminalSuffix(lowerPath, suffix)
                || lowerPath.contains(":streamgeneratecontent")
                || lowerPath.contains(":generatecontent")) {
            throw JaException.invalidArgument(
                    "Endpoint path conflicts with protocol " + api + ": " + redactEndpoint(uri));
        }
        String resolvedPath;
        if (lowerPath.endsWith(suffix)) {
            resolvedPath = path.substring(0, path.length() - suffix.length()) + suffix;
        } else if (endsWithVersionSegment(path)) {
            resolvedPath = path + suffix;
        } else {
            resolvedPath = path + "/v1" + suffix;
        }
        return buildEndpointUri(uri, resolvedPath, uri.getRawQuery());
    }

    /** Resolves a Gemini endpoint through explicit model actions, templates, or base expansion. */
    private static URI resolveGeminiEndpointInternal(String modelName, String baseOrEndpoint) {
        String normalizedModel = normalizeGeminiModelName(modelName);
        String raw = baseOrEndpoint == null || baseOrEndpoint.isBlank()
                ? DEFAULT_GEMINI_BASE_URL.toString()
                : baseOrEndpoint.strip();
        boolean hasTemplatePlaceholder = raw.contains(MODEL_PLACEHOLDER)
                || raw.contains(MODEL_ID_PLACEHOLDER);
        if (hasTemplatePlaceholder) {
            validateGeminiPlaceholderPath(raw);
        }
        String sanitized = stripFragment(raw)
                .replace(MODEL_PLACEHOLDER, normalizedModel)
                .replace(MODEL_ID_PLACEHOLDER, normalizedModel);
        URI uri = parseHttpUri(sanitized);
        String rawPath = normalizeRawPath(uri.getRawPath());
        String lowerPath = rawPath.toLowerCase(Locale.ROOT);
        if (ENCODED_PATH_BREAKER.matcher(rawPath).find()) {
            throw JaException.invalidArgument(
                    "Gemini endpoint path must not contain encoded path separators: "
                            + redactEndpoint(uri));
        }
        for (String terminal : TERMINAL_SUFFIXES) {
            if (lowerPath.endsWith(terminal)) {
                throw JaException.invalidArgument(
                        "Gemini endpoint path conflicts with protocol suffix "
                                + terminal + ": " + redactEndpoint(uri));
            }
        }
        if (lowerPath.contains(":generatecontent")
                || (lowerPath.contains(":streamgeneratecontent")
                        && !rawPath.endsWith(STREAM_GENERATE_ACTION))) {
            throw JaException.invalidArgument(
                    "Gemini endpoint path has an invalid streaming action: " + redactEndpoint(uri));
        }
        int streamActionIndex = rawPath.indexOf(STREAM_GENERATE_ACTION);
        if (streamActionIndex >= 0
                && streamActionIndex != rawPath.length() - STREAM_GENERATE_ACTION.length()) {
            throw JaException.invalidArgument(
                    "Gemini endpoint path must end with :streamGenerateContent: "
                            + redactEndpoint(uri));
        }
        String resolvedPath;
        Matcher matcher = GEMINI_MODEL_ACTION.matcher(rawPath);
        if (matcher.find()) {
            String segment = matcher.group(1);
            if (!hasTemplatePlaceholder && !segment.equals(normalizedModel)) {
                throw JaException.invalidArgument(
                        "Gemini endpoint model '" + segment
                                + "' conflicts with requested model '" + normalizedModel + "'");
            }
            resolvedPath = rawPath;
        } else if (hasTemplatePlaceholder) {
            throw JaException.invalidArgument(
                    "Gemini model template must end with /models/{model}:streamGenerateContent");
        } else if (rawPath.endsWith(STREAM_GENERATE_ACTION)) {
            resolvedPath = rawPath;
        } else {
            resolvedPath = appendGeminiAction(rawPath, normalizedModel);
        }
        String finalQuery = normalizeGeminiQuery(uri.getRawQuery());
        return buildEndpointUri(uri, resolvedPath, finalQuery);
    }

    /**
     * Validates that Gemini placeholders appear only in the raw path and that the template path
     * ends with a complete {@code /models/{model}:streamGenerateContent} action.
     */
    private static void validateGeminiPlaceholderPath(String raw) {
        int schemeSeparator = raw.indexOf("://");
        String pathPart = "";
        if (schemeSeparator >= 0) {
            int authorityStart = schemeSeparator + 3;
            int pathStart = raw.length();
            for (int index = authorityStart; index < raw.length(); index++) {
                char ch = raw.charAt(index);
                if (ch == '/' || ch == '?' || ch == '#') {
                    pathStart = index;
                    break;
                }
            }
            if (pathStart < raw.length()) {
                int pathEnd = raw.length();
                for (int index = pathStart; index < raw.length(); index++) {
                    char ch = raw.charAt(index);
                    if (ch == '?' || ch == '#') {
                        pathEnd = index;
                        break;
                    }
                }
                pathPart = raw.substring(pathStart, pathEnd);
            }
        }
        int rawPlaceholders = countOccurrences(raw, MODEL_PLACEHOLDER)
                + countOccurrences(raw, MODEL_ID_PLACEHOLDER);
        int pathPlaceholders = countOccurrences(pathPart, MODEL_PLACEHOLDER)
                + countOccurrences(pathPart, MODEL_ID_PLACEHOLDER);
        if (rawPlaceholders != pathPlaceholders) {
            throw JaException.invalidArgument(
                    "Gemini model placeholders are only allowed in the endpoint path");
        }
        if (rawPlaceholders != 1) {
            throw JaException.invalidArgument(
                    "Gemini model template must contain exactly one {model} or {modelId} placeholder");
        }
        String normalizedPath = normalizeRawPath(pathPart);
        if (!GEMINI_PLACEHOLDER_PATH.matcher(normalizedPath).find()) {
            throw JaException.invalidArgument(
                    "Gemini model template must end with /models/{model}:streamGenerateContent");
        }
    }

    /** Counts literal occurrences of {@code needle} in {@code text}. */
    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    /** Appends a Gemini streaming action relative to a versioned segment or canonical v1beta base. */
    private static String appendGeminiAction(String path, String normalizedModel) {
        if (endsWithVersionSegment(path)) {
            return path + "/models/" + normalizedModel + STREAM_GENERATE_ACTION;
        }
        return path + "/v1beta/models/" + normalizedModel + STREAM_GENERATE_ACTION;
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

    /** Normalizes a raw path by dropping null and trailing slashes. */
    private static String normalizeRawPath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String result = rawPath;
        while (!result.isEmpty() && result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    /** Returns whether the final path segment matches a version marker such as v1beta. */
    private static boolean endsWithVersionSegment(String path) {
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

    /** Rebuilds an endpoint from its original scheme and authority plus normalized path/query. */
    private static URI buildEndpointUri(URI original, String rawPath, String rawQuery) {
        StringBuilder value = new StringBuilder();
        value.append(original.getScheme()).append("://").append(original.getRawAuthority());
        if (rawPath != null && !rawPath.isEmpty()) {
            if (rawPath.charAt(0) != '/') {
                value.append('/');
            }
            value.append(rawPath);
        }
        if (rawQuery != null && !rawQuery.isEmpty()) {
            value.append('?').append(rawQuery);
        }
        return parseUri(value.toString());
    }

    /**
     * Normalizes Gemini's query string: rejects conflicting {@code alt} values, collapses duplicate
     * {@code alt=sse} entries into one, preserves all other raw parameters in order, and appends
     * {@code alt=sse} when absent. Parameter names and values are percent-decoded exactly once.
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
                String rawName = equalsIndex < 0 ? param : param.substring(0, equalsIndex);
                String rawValue = equalsIndex < 0 ? null : param.substring(equalsIndex + 1);
                String name = percentDecodeOnce(rawName);
                if ("alt".equalsIgnoreCase(name)) {
                    String value = rawValue == null ? null : percentDecodeOnce(rawValue);
                    if (!"sse".equalsIgnoreCase(value)) {
                        throw JaException.invalidArgument(
                                "Gemini endpoint alt parameter must be sse");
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

    /** Drops percent-encoded {@code alt=sse} pairs when converting an action URL back to a base. */
    private static String removeAltSse(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        for (String param : query.split("&")) {
            if (param.isEmpty()) {
                continue;
            }
            int equalsIndex = param.indexOf('=');
            String rawName = equalsIndex < 0 ? param : param.substring(0, equalsIndex);
            String rawValue = equalsIndex < 0 ? null : param.substring(equalsIndex + 1);
            String name = percentDecodeOnce(rawName);
            String value = rawValue == null ? null : percentDecodeOnce(rawValue);
            if ("alt".equalsIgnoreCase(name) && "sse".equalsIgnoreCase(value)) {
                continue;
            }
            kept.add(param);
        }
        return kept.isEmpty() ? null : String.join("&", kept);
    }

    /** Returns whether every query pair decodes to {@code alt=sse} at least once. */
    private static boolean isHarmlessAltSseQuery(String rawQuery) {
        boolean sawAltSse = false;
        for (String param : rawQuery.split("&", -1)) {
            if (param.isEmpty()) {
                continue;
            }
            int equalsIndex = param.indexOf('=');
            String rawName = equalsIndex < 0 ? param : param.substring(0, equalsIndex);
            String rawValue = equalsIndex < 0 ? null : param.substring(equalsIndex + 1);
            String name = percentDecodeOnce(rawName);
            String value = rawValue == null ? null : percentDecodeOnce(rawValue);
            if (!"alt".equalsIgnoreCase(name) || !"sse".equalsIgnoreCase(value)) {
                return false;
            }
            sawAltSse = true;
        }
        return sawAltSse;
    }

    /** Decodes percent-encoded UTF-8 octets exactly once, leaving malformed escapes literal. */
    public static String percentDecodeOnce(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        StringBuilder result = new StringBuilder(value.length());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current == '%' && index + 2 < value.length()) {
                int high = hexDigit(value.charAt(index + 1));
                int low = hexDigit(value.charAt(index + 2));
                if (high >= 0 && low >= 0) {
                    bytes.write((high << 4) | low);
                    index += 2;
                    continue;
                }
            }
            if (bytes.size() > 0) {
                result.append(bytes.toString(StandardCharsets.UTF_8));
                bytes.reset();
            }
            result.append(current);
        }
        if (bytes.size() > 0) {
            result.append(bytes.toString(StandardCharsets.UTF_8));
        }
        return result.toString();
    }

    /** Returns the hexadecimal digit value, or {@code -1} for non-hex characters. */
    private static int hexDigit(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch - '0';
        }
        if (ch >= 'a' && ch <= 'f') {
            return ch - 'a' + 10;
        }
        if (ch >= 'A' && ch <= 'F') {
            return ch - 'A' + 10;
        }
        return -1;
    }

    /**
     * Parses an absolute HTTP(S) URI once, rejecting embedded userinfo and out-of-range explicit
     * ports without echoing secret components in diagnostics.
     */
    private static URI parseHttpUri(String raw) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument(
                    "Invalid model endpoint: " + redactEndpoint(raw));
        }
        return validateEndpoint(null, uri);
    }

    /** Validates any explicitly declared port against the TCP port range {@code 1..65535}. */
    private static void validateExplicitPort(URI uri) {
        String authority = uri.getRawAuthority();
        if (authority == null || authority.isEmpty()) {
            throw JaException.invalidArgument(
                    "Model endpoint must include a host: " + redactEndpoint(uri));
        }
        String hostAndPort = authority;
        int userInfoSeparator = hostAndPort.lastIndexOf('@');
        if (userInfoSeparator >= 0) {
            hostAndPort = hostAndPort.substring(userInfoSeparator + 1);
        }
        String portText = null;
        if (hostAndPort.startsWith("[")) {
            int closingBracket = hostAndPort.indexOf(']');
            if (closingBracket < 0) {
                throw JaException.invalidArgument(
                        "Model endpoint host is malformed: " + redactEndpoint(uri));
            }
            if (closingBracket + 1 < hostAndPort.length()) {
                if (hostAndPort.charAt(closingBracket + 1) != ':') {
                    throw JaException.invalidArgument(
                            "Model endpoint port is malformed: " + redactEndpoint(uri));
                }
                portText = hostAndPort.substring(closingBracket + 2);
            }
        } else {
            int firstColon = hostAndPort.indexOf(':');
            if (firstColon >= 0) {
                if (hostAndPort.indexOf(':', firstColon + 1) >= 0) {
                    throw JaException.invalidArgument(
                            "Model endpoint host is malformed: " + redactEndpoint(uri));
                }
                portText = hostAndPort.substring(firstColon + 1);
            }
        }
        if (portText != null) {
            if (portText.isEmpty()) {
                throw JaException.invalidArgument(
                        "Model endpoint port must be between 1 and 65535");
            }
            long parsedPort;
            try {
                parsedPort = Long.parseLong(portText);
            } catch (NumberFormatException error) {
                throw JaException.invalidArgument(
                        "Model endpoint port must be between 1 and 65535");
            }
            if (parsedPort <= 0 || parsedPort > 65_535L) {
                throw JaException.invalidArgument(
                        "Model endpoint port must be between 1 and 65535");
            }
        }
        int uriPort = uri.getPort();
        if (uriPort != -1 && (uriPort <= 0 || uriPort > 65_535)) {
            throw JaException.invalidArgument("Model endpoint port must be between 1 and 65535");
        }
    }

    /** Parses a URI and translates syntax failures into the module's client error. */
    private static URI parseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument(
                    "Invalid model endpoint: " + redactEndpoint(value));
        }
    }
}
