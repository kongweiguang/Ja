/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import java.net.URI;
import java.util.Objects;

/**
 * Shared framework-neutral resolver for primary and compaction summary model routes.
 *
 * <p>Centralizing route resolution in core keeps Spring Boot, Solon, and direct
 * {@link RuntimeSettings} bindings aligned on protocol defaults, origin-aware credential
 * identifiers, and Gemini endpoint retargeting. Official vendor credential identifiers are
 * assigned strictly when the normalized endpoint origin matches the official vendor origin;
 * custom or compatible proxies never silently receive vendor keys. Summary routes never inherit
 * the primary route's credential identifier across protocol or trust-origin boundaries.
 *
 * @author kongweiguang
 */
public final class ModelRouteResolver {
    /** Fallback credential id binding an explicit inline API key to a route-scoped lookup. */
    public static final String EXPLICIT_API_KEY_CREDENTIAL_ID = "JA_AGENT_EXPLICIT_API_KEY";

    private static final URI LOCAL_ENDPOINT = URI.create("http://localhost/ja-agent");

    private ModelRouteResolver() {
    }

    /**
     * Primary route inputs bound from starter properties or core runtime settings.
     *
     * @param api wire protocol identifier, trimmed before resolution
     * @param provider optional provider label; defaults from {@code api} when blank
     * @param modelName optional upstream model name; protocol defaults apply when blank
     * @param baseUrl optional base URL, versioned base, template, or complete endpoint
     * @param credentialId optional explicit credential lookup id
     * @param inlineApiKey optional inline API key bound to a route-scoped credential id
     */
    public record PrimaryRouteSpec(
            String api,
            String provider,
            String modelName,
            String baseUrl,
            String credentialId,
            String inlineApiKey) {
    }

    /**
     * Compaction summary route inputs bound from starter properties.
     *
     * @param api optional summary protocol; inherits the primary protocol when blank
     * @param provider optional provider label; defaults from the protocol or primary route
     * @param modelName optional upstream model name; inherits the primary model when blank
     * @param baseUrl optional summary base URL, versioned base, template, or endpoint
     * @param credentialId optional explicit summary credential lookup id
     */
    public record SummaryRouteSpec(
            String api,
            String provider,
            String modelName,
            String baseUrl,
            String credentialId) {
    }

    /**
     * Resolves the primary {@link ModelRef} from a structured route specification.
     *
     * <p>Provider and model name are inferred when omitted so zero-config OpenAI
     * completions/responses routes retain their defaults while other protocols fail fast.
     * An explicit inline API key always binds to {@link #EXPLICIT_API_KEY_CREDENTIAL_ID} so it
     * never shadows global vendor environment lookup on official origins.
     *
     * @param spec primary route inputs
     * @return resolved primary model reference
     * @throws IllegalArgumentException when required route fields are blank or malformed
     */
    public static ModelRef resolvePrimary(PrimaryRouteSpec spec) {
        Objects.requireNonNull(spec, "spec");
        String api = requireApi(spec.api());
        String baseUrl = normalizeOptional(spec.baseUrl());
        String provider = hasText(spec.provider())
                ? spec.provider().strip()
                : ModelRouteSupport.defaultProvider(api);
        String name = resolvePrimaryName(spec, api, baseUrl);
        String credentialId = normalizeOptional(spec.credentialId());
        String inlineApiKey = normalizeOptional(spec.inlineApiKey());
        if (isBuiltInApi(api)) {
            URI endpoint = ModelRouteSupport.resolveEndpoint(api, name, baseUrl);
            if (ModelApi.GOOGLE_GEMINI.equals(api)) {
                name = ModelRouteSupport.normalizeGeminiModelName(name);
            }
            String resolvedCredentialId =
                    resolvePrimaryCredentialId(api, endpoint, credentialId, inlineApiKey);
            return new ModelRef(
                    provider,
                    name,
                    api,
                    endpoint,
                    resolvedCredentialId,
                    ModelRouteSupport.defaultCompatibility(api, endpoint),
                    ModelRouteSupport.defaultCapabilities(api, endpoint));
        }
        URI endpoint = baseUrl == null ? LOCAL_ENDPOINT : parseCustomUri(baseUrl);
        String resolvedCredentialId =
                resolvePrimaryCredentialId(api, endpoint, credentialId, inlineApiKey);
        return new ModelRef(
                provider,
                name,
                api,
                endpoint,
                resolvedCredentialId,
                ModelRouteSupport.defaultCompatibility(api, endpoint),
                ModelRouteSupport.defaultCapabilities(api, endpoint));
    }

    /**
     * Resolves a dedicated summary route while preventing implicit credential inheritance
     * across protocol or trust-origin changes.
     *
     * <p>An unchanged protocol and trust origin preserve the primary compatibility,
     * capabilities, and credential id. Gemini name-only overrides retarget the primary endpoint
     * in place so custom paths keep their prefix without injecting a duplicate version segment.
     *
     * @param spec summary route inputs
     * @param primaryModel resolved primary model reference
     * @return resolved summary model reference
     * @throws IllegalArgumentException when route fields are malformed
     */
    public static ModelRef resolveSummary(SummaryRouteSpec spec, ModelRef primaryModel) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(primaryModel, "primaryModel");
        String api = hasText(spec.api()) ? spec.api().strip() : primaryModel.api();
        boolean apiChanged = !api.equals(primaryModel.api());
        String provider = hasText(spec.provider())
                ? spec.provider().strip()
                : (apiChanged ? ModelRouteSupport.defaultProvider(api) : primaryModel.provider());
        String name = hasText(spec.modelName())
                ? spec.modelName().strip()
                : primaryModel.model();
        String summaryBaseUrl = normalizeOptional(spec.baseUrl());
        URI endpoint;
        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            if (summaryBaseUrl != null) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, summaryBaseUrl);
            } else if (apiChanged) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, null);
            } else {
                endpoint = ModelRouteSupport.retargetGeminiEndpoint(
                        primaryModel.endpoint(), name);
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
        } else if (summaryBaseUrl != null) {
            endpoint = parseCustomUri(summaryBaseUrl);
        } else if (apiChanged) {
            endpoint = LOCAL_ENDPOINT;
        } else {
            endpoint = primaryModel.endpoint();
        }
        boolean trustOriginChanged =
                !ModelRouteSupport.sameTrustOrigin(endpoint, primaryModel.endpoint());
        String credentialId = hasText(spec.credentialId())
                ? spec.credentialId().strip()
                : (!apiChanged && !trustOriginChanged
                        ? primaryModel.credentialId()
                        : ModelRouteSupport.defaultCredentialId(api, endpoint));
        CompatibilityProfile compatibility = !apiChanged && !trustOriginChanged
                ? primaryModel.compatibility()
                : ModelRouteSupport.defaultCompatibility(api, endpoint);
        ModelCapabilities capabilities = !apiChanged && !trustOriginChanged
                ? primaryModel.capabilities()
                : ModelRouteSupport.defaultCapabilities(api, endpoint);
        return new ModelRef(
                provider, name, api, endpoint, credentialId, compatibility, capabilities);
    }

    /**
     * Resolves the concrete credential id used to bind an explicit inline API key.
     *
     * <p>Explicit credential ids win first, then any inline API key binds to
     * {@link #EXPLICIT_API_KEY_CREDENTIAL_ID} exactly like {@link #resolvePrimary}, and otherwise
     * the effective endpoint selects the official vendor default when applicable.
     *
     * @param spec primary route inputs
     * @return resolved credential id, or {@code null} when the route has no default
     * @throws IllegalArgumentException when the route endpoint is malformed
     */
    public static String explicitCredentialId(PrimaryRouteSpec spec) {
        Objects.requireNonNull(spec, "spec");
        if (hasText(spec.credentialId())) {
            return spec.credentialId().strip();
        }
        if (hasText(spec.inlineApiKey())) {
            return EXPLICIT_API_KEY_CREDENTIAL_ID;
        }
        String api = hasText(spec.api()) ? spec.api().strip() : null;
        URI endpoint = resolveEffectiveEndpoint(spec, api);
        return ModelRouteSupport.defaultCredentialId(api, endpoint);
    }

    /** Resolves the effective endpoint for credential-id selection without requiring a model. */
    private static URI resolveEffectiveEndpoint(PrimaryRouteSpec spec, String api) {
        if (api == null) {
            return LOCAL_ENDPOINT;
        }
        String baseUrl = normalizeOptional(spec.baseUrl());
        if (!isBuiltInApi(api)) {
            return baseUrl == null ? LOCAL_ENDPOINT : parseCustomUri(baseUrl);
        }
        String name = hasText(spec.modelName()) ? spec.modelName().strip() : null;
        if (ModelApi.GOOGLE_GEMINI.equals(api) && name == null) {
            name = "gemini";
        }
        return ModelRouteSupport.resolveEndpoint(api, name, baseUrl);
    }

    /** Resolves the primary model name with zero-config protocol defaults only. */
    private static String resolvePrimaryName(
            PrimaryRouteSpec spec, String api, String baseUrl) {
        if (hasText(spec.modelName())) {
            return spec.modelName().strip();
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

    /**
     * Resolves the primary credential id with inline keys strictly route-scoped so official
     * vendor environment lookups remain intact.
     */
    private static String resolvePrimaryCredentialId(
            String api, URI endpoint, String configuredId, String inlineApiKey) {
        if (hasText(configuredId)) {
            return configuredId.strip();
        }
        if (hasText(inlineApiKey)) {
            return EXPLICIT_API_KEY_CREDENTIAL_ID;
        }
        return ModelRouteSupport.defaultCredentialId(api, endpoint);
    }

    /** Returns whether the protocol has first-class routing defaults in model routing support. */
    private static boolean isBuiltInApi(String api) {
        return ModelApi.OPENAI_COMPLETIONS.equals(api)
                || ModelApi.OPENAI_RESPONSES.equals(api)
                || ModelApi.ANTHROPIC_MESSAGES.equals(api)
                || ModelApi.GOOGLE_GEMINI.equals(api)
                || ModelApi.MOCK.equals(api);
    }

    /** Parses a custom extension base URL, rejecting embedded userinfo with a redacted error. */
    private static URI parseCustomUri(String raw) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(
                    "ja.agent.model.base-url must be a valid URI: "
                            + ModelRouteSupport.redactEndpoint(raw),
                    error);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                    "ja.agent.model.base-url must not contain embedded userinfo: "
                            + ModelRouteSupport.redactEndpoint(uri));
        }
        return uri;
    }

    /** Trims optional configuration text, mapping blank values to {@code null}. */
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

    /** Trims and validates the required protocol identifier with a configuration-specific message. */
    private static String requireApi(String value) {
        String trimmed = value == null ? null : value.strip();
        if (trimmed == null || trimmed.isEmpty()) {
            throw new IllegalArgumentException("ja.agent.model.api must not be blank");
        }
        return trimmed;
    }
}
