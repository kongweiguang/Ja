/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.net.URI;
import java.util.Locale;

/**
 * Safe protocol- and origin-aware resolver for primary and summary {@link ModelRef} routes.
 *
 * <p>Default vendor credential identifiers are assigned strictly when the normalized endpoint
 * origin ({@code scheme://host:effectivePort}) matches the official vendor origin. Custom or
 * OpenAI-compatible proxies never silently receive {@code OPENAI_API_KEY}, and summary routes never
 * inherit the primary route's credential identifier across protocol or origin boundaries.
 *
 * @author kongweiguang
 */
final class ModelRouteResolver {
    /** Fallback credential id binding an explicit {@code model.api-key} on non-official routes. */
    static final String EXPLICIT_API_KEY_CREDENTIAL_ID = "JA_AGENT_EXPLICIT_API_KEY";

    private static final String OPENAI_ORIGIN = "https://api.openai.com:443";
    private static final String ANTHROPIC_ORIGIN = "https://api.anthropic.com:443";
    private static final String GEMINI_ORIGIN = "https://generativelanguage.googleapis.com:443";

    private static final URI LOCAL_ENDPOINT = URI.create("http://localhost/ja-agent");
    private static final URI OPENAI_COMPLETIONS_ENDPOINT =
            URI.create("https://api.openai.com/v1/chat/completions");
    private static final URI OPENAI_RESPONSES_ENDPOINT =
            URI.create("https://api.openai.com/v1/responses");
    private static final URI ANTHROPIC_ENDPOINT =
            URI.create("https://api.anthropic.com/v1/messages");
    private static final URI GEMINI_DEFAULT_ENDPOINT =
            URI.create("https://generativelanguage.googleapis.com/v1beta");
    private static final URI MOCK_ENDPOINT = URI.create("http://localhost/mock");

    private ModelRouteResolver() {
    }

    /**
     * Resolves the primary {@link ModelRef} from bound model properties.
     *
     * <p>Official endpoints receive their standard vendor credential id when neither
     * {@code credentialId} nor {@code apiKey} is specified. Custom endpoints keep {@code null}
     * unless an explicit credential id or inline {@code apiKey} is provided.
     */
    static ModelRef resolvePrimary(JaAgentProperties.ModelProperties model) {
        String api = requireText(model.getApi(), "ja.agent.model.api");
        String provider = requireText(model.getProvider(), "ja.agent.model.provider");
        String name = requireText(model.getName(), "ja.agent.model.name");
        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            ModelRef gemini = model.getEndpoint() == null
                    ? ModelRef.gemini(name)
                    : ModelRef.gemini(name, model.getEndpoint());
            String credentialId = resolvePrimaryCredentialId(
                    api, gemini.endpoint(), model.getCredentialId(), model.getApiKey());
            return new ModelRef(
                    provider,
                    gemini.model(),
                    gemini.api(),
                    gemini.endpoint(),
                    credentialId,
                    gemini.compatibility(),
                    gemini.capabilities());
        }
        URI endpoint = model.getEndpoint() == null ? defaultEndpoint(api) : model.getEndpoint();
        String credentialId = resolvePrimaryCredentialId(
                api, endpoint, model.getCredentialId(), model.getApiKey());
        CompatibilityProfile compatibility = resolveCompatibility(api, endpoint);
        return new ModelRef(provider, name, api, endpoint, credentialId, compatibility);
    }

    /**
     * Resolves an optional dedicated summary route while blocking implicit credential inheritance
     * whenever the summary protocol or normalized endpoint origin differs from the primary route.
     */
    static ModelRef resolveSummary(
            JaAgentProperties.CompactionProperties.SummaryProperties summary,
            ModelRef primaryModel) {
        String provider = hasText(summary.getModelProvider())
                ? summary.getModelProvider()
                : primaryModel.provider();
        String name = hasText(summary.getModelName())
                ? summary.getModelName()
                : primaryModel.model();
        String api = hasText(summary.getModelApi())
                ? summary.getModelApi()
                : primaryModel.api();
        boolean apiChanged = !api.equals(primaryModel.api());
        URI endpoint = summary.getModelEndpoint() != null
                ? summary.getModelEndpoint()
                : (apiChanged ? defaultEndpoint(api) : primaryModel.endpoint());

        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            ModelRef gemini = summary.getModelEndpoint() != null
                    ? ModelRef.gemini(name, summary.getModelEndpoint())
                    : (apiChanged ? ModelRef.gemini(name) : ModelRef.gemini(name, primaryModel.endpoint()));
            boolean originChanged = !sameOrigin(gemini.endpoint(), primaryModel.endpoint());
            String credentialId = resolveSummaryCredentialId(
                    api, gemini.endpoint(), summary.getModelCredentialId(), primaryModel, apiChanged, originChanged);
            return new ModelRef(
                    provider,
                    gemini.model(),
                    gemini.api(),
                    gemini.endpoint(),
                    credentialId,
                    gemini.compatibility(),
                    gemini.capabilities());
        }

        boolean originChanged = !sameOrigin(endpoint, primaryModel.endpoint());
        String credentialId = resolveSummaryCredentialId(
                api, endpoint, summary.getModelCredentialId(), primaryModel, apiChanged, originChanged);
        CompatibilityProfile compatibility = !apiChanged && !originChanged
                ? primaryModel.compatibility()
                : resolveCompatibility(api, endpoint);
        return new ModelRef(provider, name, api, endpoint, credentialId, compatibility);
    }

    /**
     * Resolves the specific credential id to bind an explicit inline {@code model.apiKey} to so it
     * never acts as a wildcard matching unrelated provider lookups.
     */
    static String explicitCredentialId(JaAgentProperties.ModelProperties model) {
        String api = model.getApi();
        String explicitId = model.getCredentialId();
        if (hasText(explicitId)) {
            return explicitId;
        }
        URI endpoint = model.getEndpoint();
        if (endpoint == null && hasText(api)) {
            endpoint = defaultEndpoint(api);
        }
        String official = hasText(api) ? officialDefaultCredentialId(api, endpoint) : null;
        return official != null ? official : EXPLICIT_API_KEY_CREDENTIAL_ID;
    }

    /**
     * Returns the official vendor credential id only when both protocol and normalized origin match
     * the official vendor host over HTTPS on its canonical port.
     */
    static String officialDefaultCredentialId(String api, URI endpoint) {
        String origin = normalizedOrigin(endpoint);
        if (origin == null || endpoint.getUserInfo() != null) {
            return null;
        }
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS, ModelApi.OPENAI_RESPONSES ->
                    OPENAI_ORIGIN.equals(origin) ? "OPENAI_API_KEY" : null;
            case ModelApi.ANTHROPIC_MESSAGES ->
                    ANTHROPIC_ORIGIN.equals(origin) ? "ANTHROPIC_API_KEY" : null;
            case ModelApi.GOOGLE_GEMINI ->
                    GEMINI_ORIGIN.equals(origin) ? "GEMINI_API_KEY" : null;
            default -> null;
        };
    }

    /** Computes {@code scheme://host:effectivePort} in lower case, or {@code null} when incomplete. */
    static String normalizedOrigin(URI uri) {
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
    static boolean sameOrigin(URI left, URI right) {
        String leftOrigin = normalizedOrigin(left);
        String rightOrigin = normalizedOrigin(right);
        return leftOrigin != null && leftOrigin.equals(rightOrigin);
    }

    /** Returns the standard endpoint for built-in protocols and a harmless local route for extensions. */
    static URI defaultEndpoint(String api) {
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS -> OPENAI_COMPLETIONS_ENDPOINT;
            case ModelApi.OPENAI_RESPONSES -> OPENAI_RESPONSES_ENDPOINT;
            case ModelApi.ANTHROPIC_MESSAGES -> ANTHROPIC_ENDPOINT;
            case ModelApi.GOOGLE_GEMINI -> GEMINI_DEFAULT_ENDPOINT;
            case ModelApi.MOCK -> MOCK_ENDPOINT;
            default -> LOCAL_ENDPOINT;
        };
    }

    /** Resolves the primary credential id without falling back to vendor keys on custom origins. */
    private static String resolvePrimaryCredentialId(
            String api, URI endpoint, String configuredId, String apiKey) {
        if (hasText(configuredId)) {
            return configuredId;
        }
        String official = officialDefaultCredentialId(api, endpoint);
        if (official != null) {
            return official;
        }
        return hasText(apiKey) ? EXPLICIT_API_KEY_CREDENTIAL_ID : null;
    }

    /** Prevents summary routes from reusing primary credentials across protocol or origin changes. */
    private static String resolveSummaryCredentialId(
            String api,
            URI endpoint,
            String configuredId,
            ModelRef primaryModel,
            boolean apiChanged,
            boolean originChanged) {
        if (hasText(configuredId)) {
            return configuredId;
        }
        if (!apiChanged && !originChanged) {
            return primaryModel.credentialId();
        }
        return officialDefaultCredentialId(api, endpoint);
    }

    /** Selects the conservative compatibility preset for non-official or extension endpoints. */
    private static CompatibilityProfile resolveCompatibility(String api, URI endpoint) {
        if (ModelApi.MOCK.equals(api)) {
            return CompatibilityProfile.standard();
        }
        return officialDefaultCredentialId(api, endpoint) != null
                ? CompatibilityProfile.standard()
                : CompatibilityProfile.openAiCompatible();
    }

    /** Returns whether an optional configuration value contains non-whitespace text. */
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Rejects blank required route fields with a configuration-specific message. */
    private static String requireText(String value, String propertyName) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(propertyName + " must not be blank");
        }
        return value;
    }
}
