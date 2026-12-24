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
 * Pure Java 21 routing helpers for official vendor origin verification and Gemini endpoint
 * normalization.
 *
 * <p>Centralizing origin checks ensures default vendor credential identifiers are never assigned
 * to custom or OpenAI-compatible proxy origins. Centralizing Gemini endpoint resolution ensures
 * model-specific {@code :streamGenerateContent} paths are constructed once for the requested model
 * and fail fast when a caller supplies a conflicting explicit model URL.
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
    /** Canonical Google Gemini API base URI. */
    public static final URI DEFAULT_GEMINI_BASE_URL =
            URI.create("https://generativelanguage.googleapis.com/v1beta");

    private static final String OPENAI_ORIGIN = "https://api.openai.com:443";
    private static final String ANTHROPIC_ORIGIN = "https://api.anthropic.com:443";
    private static final String GEMINI_ORIGIN = "https://generativelanguage.googleapis.com:443";

    private static final String STREAM_GENERATE_ACTION = ":streamGenerateContent";
    private static final String MODEL_PLACEHOLDER = "{model}";
    private static final String MODEL_ID_PLACEHOLDER = "{modelId}";
    private static final Pattern GEMINI_MODEL_ACTION =
            Pattern.compile("/models/([^/?#:]+):streamGenerateContent");

    /** Prevents instantiation of this static utility class. */
    private ModelRouteSupport() {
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
     * Selects protocol defaults, restricting OpenAI completions to declared official origins.
     *
     * <p>Protocols without endpoint-specific capability presets retain their factory defaults;
     * missing or non-official OpenAI completion endpoints use the conservative preset.
     *
     * @param api protocol identifier
     * @param endpoint complete protocol endpoint, or {@code null} when unavailable
     * @return the capability preset for the protocol and endpoint
     * @throws NullPointerException when {@code api} is {@code null}
     */
    public static ModelCapabilities defaultCapabilities(String api, URI endpoint) {
        Objects.requireNonNull(api, "api");
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS -> isOfficialOrigin(api, endpoint)
                    ? ModelCapabilities.openAiOfficialDefaults()
                    : ModelCapabilities.openAiCompatibleConservative();
            case ModelApi.OPENAI_RESPONSES -> ModelCapabilities.openAiOfficialDefaults();
            case ModelApi.ANTHROPIC_MESSAGES -> ModelCapabilities.anthropicOfficialDefaults();
            case ModelApi.GOOGLE_GEMINI -> ModelCapabilities.geminiOfficialDefaults();
            case ModelApi.MOCK -> ModelCapabilities.openAiOfficialDefaults();
            default -> ModelCapabilities.builderDefaults();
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
     * {@code models/} prefix, rejecting blank or path-breaking values.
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
     * <p>Bare base URLs are expanded once to {@code <base>/models/<modelName>:streamGenerateContent?alt=sse}.
     * Templates substitute the requested model name. Explicit {@code /models/<other>:streamGenerateContent}
     * endpoints that conflict with {@code modelName} fail fast with {@link JaException#invalidArgument}
     * so a summary or alternate model route can never silently hit another model's URL.
     */
    public static URI resolveGeminiEndpoint(String modelName, String baseOrEndpoint) {
        String normalizedModel = normalizeGeminiModelName(modelName);
        String raw = baseOrEndpoint == null || baseOrEndpoint.isBlank()
                ? DEFAULT_GEMINI_BASE_URL.toString()
                : baseOrEndpoint.strip();
        String withoutFragment = stripFragment(raw);
        int queryIndex = withoutFragment.indexOf('?');
        String basePart = queryIndex < 0 ? withoutFragment : withoutFragment.substring(0, queryIndex);
        String query = queryIndex < 0 ? null : withoutFragment.substring(queryIndex + 1);

        String resolvedPathPart;
        Matcher matcher = GEMINI_MODEL_ACTION.matcher(basePart);
        if (matcher.find()) {
            String segment = matcher.group(1);
            int segmentStart = matcher.start(1);
            int segmentEnd = matcher.end(1);
            if (matcher.find()) {
                throw JaException.invalidArgument(
                        "Gemini endpoint must contain at most one /models/{model}:streamGenerateContent segment");
            }
            if (isModelPlaceholder(segment)) {
                resolvedPathPart = basePart.substring(0, segmentStart)
                        + normalizedModel
                        + basePart.substring(segmentEnd);
            } else if (segment.equals(normalizedModel)) {
                resolvedPathPart = basePart;
            } else {
                throw JaException.invalidArgument(
                        "Gemini endpoint model '" + segment
                                + "' conflicts with requested model '" + normalizedModel + "'");
            }
        } else if (basePart.contains(MODEL_PLACEHOLDER) || basePart.contains(MODEL_ID_PLACEHOLDER)) {
            resolvedPathPart = basePart
                    .replace(MODEL_PLACEHOLDER, normalizedModel)
                    .replace(MODEL_ID_PLACEHOLDER, normalizedModel);
        } else if (basePart.contains(STREAM_GENERATE_ACTION)) {
            resolvedPathPart = basePart;
        } else {
            resolvedPathPart = stripTrailingSlashes(basePart)
                    + "/models/" + normalizedModel + STREAM_GENERATE_ACTION;
        }

        String finalQuery = resolvedPathPart.contains(STREAM_GENERATE_ACTION)
                ? ensureAltSse(query)
                : query;
        String resolved = finalQuery == null || finalQuery.isBlank()
                ? resolvedPathPart
                : resolvedPathPart + "?" + finalQuery;
        return parseUri(resolved);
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

    /** Appends {@code alt=sse} once when absent, preserving any other query parameters. */
    private static String ensureAltSse(String query) {
        if (query == null || query.isBlank()) {
            return "alt=sse";
        }
        for (String param : query.split("&")) {
            if ("alt=sse".equalsIgnoreCase(param)) {
                return query;
            }
        }
        return query + "&alt=sse";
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

    /** Parses a URI and translates syntax failures into the module's client error. */
    private static URI parseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid Gemini model endpoint: " + value);
        }
    }
}
