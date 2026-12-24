/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import java.net.URI;

/**
 * Safe protocol- and origin-aware resolver for primary and summary {@link ModelRef} routes.
 *
 * <p>Default vendor credential identifiers are assigned strictly when the normalized endpoint
 * origin ({@code scheme://host:effectivePort}) matches the official vendor origin. Custom or
 * compatible proxies never silently receive {@code OPENAI_API_KEY}, and summary routes never
 * inherit the primary route's credential identifier across protocol or origin boundaries.
 *
 * @author kongweiguang
 */
final class ModelRouteResolver {
    /** Fallback credential id binding an explicit {@code model.api-key} on non-official routes. */
    static final String EXPLICIT_API_KEY_CREDENTIAL_ID = "JA_AGENT_EXPLICIT_API_KEY";

    private static final URI LOCAL_ENDPOINT = URI.create("http://localhost/ja-agent");

    private ModelRouteResolver() {
    }

    /**
     * Resolves the primary {@link ModelRef} from bound model properties.
     *
     * <p>Capabilities follow the effective API and endpoint so official OpenAI defaults do not
     * leak to compatible proxies. Provider and model name are inferred when omitted so zero-config
     * OpenAI completions/responses routes retain their defaults while other protocols fail fast.
     *
     * <p>Official endpoints receive their standard vendor credential id when neither
     * {@code credentialId} nor {@code apiKey} is specified. Custom endpoints keep {@code null}
     * unless an explicit credential id or inline {@code apiKey} is provided.
     */
    static ModelRef resolvePrimary(JaAgentProperties.ModelProperties model) {
        String api = requireText(model.getApi(), "ja.agent.model.api");
        String baseUrl = normalizeOptional(model.getBaseUrl());
        String provider = hasText(model.getProvider())
                ? model.getProvider().strip()
                : ModelRouteSupport.defaultProvider(api);
        String name = resolvePrimaryName(model, api, baseUrl);
        if (isBuiltInApi(api)) {
            URI endpoint = ModelRouteSupport.resolveEndpoint(api, name, baseUrl);
            if (ModelApi.GOOGLE_GEMINI.equals(api)) {
                name = ModelRouteSupport.normalizeGeminiModelName(name);
            }
            String credentialId = resolvePrimaryCredentialId(
                    api, endpoint, model.getCredentialId(), model.getApiKey());
            return new ModelRef(
                    provider,
                    name,
                    api,
                    endpoint,
                    credentialId,
                    ModelRouteSupport.defaultCompatibility(api, endpoint),
                    ModelRouteSupport.defaultCapabilities(api, endpoint));
        }
        URI endpoint = baseUrl == null ? LOCAL_ENDPOINT : parseCustomUri(baseUrl);
        String credentialId = resolvePrimaryCredentialId(
                api, endpoint, model.getCredentialId(), model.getApiKey());
        return new ModelRef(
                provider,
                name,
                api,
                endpoint,
                credentialId,
                ModelRouteSupport.defaultCompatibility(api, endpoint),
                ModelRouteSupport.defaultCapabilities(api, endpoint));
    }

    /**
     * Resolves an optional dedicated summary route while blocking implicit credential inheritance
     * whenever the summary protocol or normalized endpoint origin differs from the primary route.
     *
     * <p>An unchanged API and origin preserve the primary capabilities; a changed route derives
     * endpoint-aware defaults so custom compatible endpoints stay conservative.
     */
    static ModelRef resolveSummary(
            JaAgentProperties.CompactionProperties.SummaryProperties summary,
            ModelRef primaryModel) {
        String api = hasText(summary.getModelApi())
                ? summary.getModelApi().strip()
                : primaryModel.api();
        boolean apiChanged = !api.equals(primaryModel.api());
        String provider = hasText(summary.getModelProvider())
                ? summary.getModelProvider().strip()
                : (apiChanged ? ModelRouteSupport.defaultProvider(api) : primaryModel.provider());
        String name = hasText(summary.getModelName())
                ? summary.getModelName().strip()
                : primaryModel.model();
        String summaryBaseUrl = normalizeOptional(summary.getModelBaseUrl());
        URI endpoint;
        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            if (summaryBaseUrl != null) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, summaryBaseUrl);
            } else if (apiChanged) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, null);
            } else {
                endpoint = ModelRouteSupport.resolveEndpoint(
                        api,
                        name,
                        ModelRouteSupport.extractGeminiBaseUrl(
                                primaryModel.endpoint().toString()));
            }
            name = ModelRouteSupport.normalizeGeminiModelName(name);
        } else if (isBuiltInApi(api)) {
            if (summaryBaseUrl != null) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, summaryBaseUrl);
            } else if (apiChanged) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, null);
            } else {
                endpoint = primaryModel.endpoint();
            }
        } else {
            if (summaryBaseUrl != null) {
                endpoint = parseCustomUri(summaryBaseUrl);
            } else if (apiChanged) {
                endpoint = LOCAL_ENDPOINT;
            } else {
                endpoint = primaryModel.endpoint();
            }
        }
        boolean originChanged = !sameOrigin(endpoint, primaryModel.endpoint());
        String credentialId = resolveSummaryCredentialId(
                api, endpoint, summary.getModelCredentialId(), primaryModel, apiChanged, originChanged);
        CompatibilityProfile compatibility = !apiChanged && !originChanged
                ? primaryModel.compatibility()
                : ModelRouteSupport.defaultCompatibility(api, endpoint);
        ModelCapabilities capabilities = !apiChanged && !originChanged
                ? primaryModel.capabilities()
                : ModelRouteSupport.defaultCapabilities(api, endpoint);
        return new ModelRef(
                provider, name, api, endpoint, credentialId, compatibility, capabilities);
    }

    /**
     * Resolves the specific credential id to bind an explicit inline {@code model.apiKey} to so it
     * never acts as a wildcard matching unrelated provider lookups.
     */
    static String explicitCredentialId(JaAgentProperties.ModelProperties model) {
        String api = hasText(model.getApi()) ? model.getApi().strip() : null;
        String explicitId = model.getCredentialId();
        if (hasText(explicitId)) {
            return explicitId;
        }
        URI endpoint = resolveEffectiveEndpoint(model, api);
        String official = api != null ? officialDefaultCredentialId(api, endpoint) : null;
        return official != null ? official : EXPLICIT_API_KEY_CREDENTIAL_ID;
    }

    /**
     * Resolves the effective endpoint for explicit credential id selection without requiring a
     * model name except for Gemini origin expansion where a placeholder is sufficient.
     */
    private static URI resolveEffectiveEndpoint(
            JaAgentProperties.ModelProperties model, String api) {
        if (api == null) {
            return LOCAL_ENDPOINT;
        }
        String baseUrl = normalizeOptional(model.getBaseUrl());
        if (!isBuiltInApi(api)) {
            return baseUrl == null ? LOCAL_ENDPOINT : parseCustomUri(baseUrl);
        }
        String name = hasText(model.getName()) ? model.getName().strip() : null;
        if (ModelApi.GOOGLE_GEMINI.equals(api) && name == null) {
            name = "gemini";
        }
        return ModelRouteSupport.resolveEndpoint(api, name, baseUrl);
    }

    /**
     * Returns the official vendor credential id only when both protocol and normalized origin match
     * the official vendor host over HTTPS on its canonical port.
     */
    static String officialDefaultCredentialId(String api, URI endpoint) {
        return ModelRouteSupport.defaultCredentialId(api, endpoint);
    }

    /** Computes {@code scheme://host:effectivePort} in lower case, or {@code null} when incomplete. */
    static String normalizedOrigin(URI uri) {
        return ModelRouteSupport.normalizedOrigin(uri);
    }

    /** Compares two endpoints by normalized origin, treating missing origins as distinct. */
    static boolean sameOrigin(URI left, URI right) {
        return ModelRouteSupport.sameOrigin(left, right);
    }

    /** Resolves the primary model name with zero-config OpenAI completion defaults only. */
    private static String resolvePrimaryName(
            JaAgentProperties.ModelProperties model, String api, String baseUrl) {
        if (hasText(model.getName())) {
            return model.getName().strip();
        }
        if (ModelApi.MOCK.equals(api)) {
            return "mock";
        }
        if ((ModelApi.OPENAI_COMPLETIONS.equals(api) || ModelApi.OPENAI_RESPONSES.equals(api))
                && baseUrl == null) {
            return "gpt-4.1-mini";
        }
        throw new IllegalArgumentException("ja.agent.model.name must not be blank");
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

    /** Returns whether the protocol has first-class route defaults in {@link ModelRouteSupport}. */
    private static boolean isBuiltInApi(String api) {
        return ModelApi.OPENAI_COMPLETIONS.equals(api)
                || ModelApi.OPENAI_RESPONSES.equals(api)
                || ModelApi.ANTHROPIC_MESSAGES.equals(api)
                || ModelApi.GOOGLE_GEMINI.equals(api)
                || ModelApi.MOCK.equals(api);
    }

    /** Parses an extension-defined base URL and reports syntax errors as configuration failures. */
    private static URI parseCustomUri(String raw) {
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(
                    "ja.agent.model.base-url must be a valid URI: " + raw, error);
        }
    }

    /** Normalizes optional configuration text, mapping blank values to {@code null}. */
    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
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
