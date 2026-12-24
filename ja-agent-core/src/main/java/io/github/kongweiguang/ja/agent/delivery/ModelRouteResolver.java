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
 * identifiers, keyless anonymous routing, and Gemini endpoint retargeting. Route specifications
 * never store plaintext API keys; inline keys are signaled only via a boolean flag and bound
 * uniformly to {@link #EXPLICIT_API_KEY_CREDENTIAL_ID} unless an explicit credential id wins.
 * Official vendor credential identifiers are assigned strictly when the normalized endpoint origin
 * matches the official vendor origin; custom or compatible proxies never silently receive vendor
 * keys. Summary routes never inherit the primary route's credential identifier across protocol or
 * trust-origin boundaries.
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
     * Primary route inputs bound from starter properties or core runtime settings without
     * retaining plaintext secrets.
     *
     * <p>Migration note: replaces the legacy {@code String inlineApiKey} component with
     * {@code boolean hasInlineApiKey} and adds {@code boolean anonymous}.
     *
     * @param api wire protocol identifier, trimmed before resolution
     * @param provider optional provider label; defaults from {@code api} when blank
     * @param modelName optional upstream model name; protocol defaults apply when blank
     * @param baseUrl optional base URL, versioned base, template, or complete endpoint
     * @param credentialId optional explicit credential lookup id
     * @param hasInlineApiKey whether an inline API key was configured for route-scoped binding
     * @param anonymous whether this route intentionally sends no credential
     */
    public record PrimaryRouteSpec(
            String api,
            String provider,
            String modelName,
            String baseUrl,
            String credentialId,
            boolean hasInlineApiKey,
            boolean anonymous) {
        /** Rejects contradictory anonymous and credential combinations fail-fast. */
        public PrimaryRouteSpec {
            validateAuthCombination(anonymous, credentialId, hasInlineApiKey);
        }

        /** Redacts {@code baseUrl} so diagnostic logs never expose embedded URI secrets. */
        @Override
        public String toString() {
            return "PrimaryRouteSpec["
                    + "api=" + api
                    + ", provider=" + provider
                    + ", modelName=" + modelName
                    + ", baseUrl=" + (baseUrl == null
                            ? null
                            : ModelRouteSupport.redactEndpoint(baseUrl))
                    + ", credentialId=" + credentialId
                    + ", hasInlineApiKey=" + hasInlineApiKey
                    + ", anonymous=" + anonymous
                    + "]";
        }
    }

    /**
     * Compaction summary route inputs bound from starter properties.
     *
     * <p>Migration note: adds {@code boolean anonymous} so summary routes can opt out of
     * inheriting primary credentials even on the same origin.
     *
     * @param api optional summary protocol; inherits the primary protocol when blank
     * @param provider optional provider label; defaults from the protocol or primary route
     * @param modelName optional upstream model name; inherits the primary model when blank
     * @param baseUrl optional summary base URL, versioned base, template, or endpoint
     * @param credentialId optional explicit summary credential lookup id
     * @param anonymous whether this summary route intentionally sends no credential
     */
    public record SummaryRouteSpec(
            String api,
            String provider,
            String modelName,
            String baseUrl,
            String credentialId,
            boolean anonymous) {
        /** Rejects contradictory anonymous and explicit credential combinations fail-fast. */
        public SummaryRouteSpec {
            validateAuthCombination(anonymous, credentialId, false);
        }

        /** Redacts {@code baseUrl} so diagnostic logs never expose embedded URI secrets. */
        @Override
        public String toString() {
            return "SummaryRouteSpec["
                    + "api=" + api
                    + ", provider=" + provider
                    + ", modelName=" + modelName
                    + ", baseUrl=" + (baseUrl == null
                            ? null
                            : ModelRouteSupport.redactEndpoint(baseUrl))
                    + ", credentialId=" + credentialId
                    + ", anonymous=" + anonymous
                    + "]";
        }
    }

    /**
     * Resolves the primary {@link ModelRef} from a structured route specification.
     *
     * <p>Provider and model name are inferred when omitted so zero-config OpenAI
     * completions/responses routes retain their defaults while other protocols fail fast.
     * Anonymous routes bind strictly to {@link ModelRef#ANONYMOUS_CREDENTIAL_ID}; inline API keys
     * bind to {@link #EXPLICIT_API_KEY_CREDENTIAL_ID} so they never shadow global vendor
     * environment lookups on official origins.
     *
     * @param spec primary route inputs
     * @return resolved primary model reference
     * @throws IllegalArgumentException when required route fields are blank, contradictory, or malformed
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
        validateAuthCombination(spec.anonymous(), credentialId, spec.hasInlineApiKey());
        URI endpoint;
        if (isBuiltInApi(api)) {
            endpoint = ModelRouteSupport.resolveEndpoint(api, name, baseUrl);
            if (ModelApi.GOOGLE_GEMINI.equals(api)) {
                name = ModelRouteSupport.normalizeGeminiModelName(name);
            }
        } else {
            endpoint = baseUrl == null ? LOCAL_ENDPOINT : parseCustomUri(baseUrl);
        }
        String resolvedCredentialId = resolvePrimaryCredentialId(
                api, endpoint, credentialId, spec.hasInlineApiKey(), spec.anonymous());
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
     * capabilities, and credential id unless the summary route explicitly declares anonymous mode
     * or a different credential id. Gemini name-only overrides normalize the target model name
     * before retargeting so unchanged opaque endpoints are reused safely without failing.
     *
     * @param spec summary route inputs
     * @param primaryModel resolved primary model reference
     * @return resolved summary model reference
     * @throws IllegalArgumentException when route fields are contradictory or malformed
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
        String summaryCredentialId = normalizeOptional(spec.credentialId());
        validateAuthCombination(spec.anonymous(), summaryCredentialId, false);
        URI endpoint;
        if (ModelApi.GOOGLE_GEMINI.equals(api)) {
            if (summaryBaseUrl != null) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, summaryBaseUrl);
                name = ModelRouteSupport.normalizeGeminiModelName(name);
            } else if (apiChanged) {
                endpoint = ModelRouteSupport.resolveEndpoint(api, name, null);
                name = ModelRouteSupport.normalizeGeminiModelName(name);
            } else {
                String normalizedName = ModelRouteSupport.normalizeGeminiModelName(name);
                String normalizedPrimary =
                        ModelRouteSupport.normalizeGeminiModelName(primaryModel.model());
                if (normalizedName.equals(normalizedPrimary)) {
                    endpoint = primaryModel.endpoint();
                } else {
                    endpoint = ModelRouteSupport.retargetGeminiEndpoint(
                            primaryModel.endpoint(), normalizedName);
                }
                name = normalizedName;
            }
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
        String credentialId;
        if (spec.anonymous() || ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(summaryCredentialId)) {
            credentialId = ModelRef.ANONYMOUS_CREDENTIAL_ID;
        } else if (summaryCredentialId != null) {
            credentialId = summaryCredentialId;
        } else if (!apiChanged && !trustOriginChanged) {
            credentialId = primaryModel.credentialId();
        } else {
            credentialId = ModelRouteSupport.defaultCredentialId(api, endpoint);
        }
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
     * <p>Follows the exact same precedence rule as {@link #resolvePrimary}: anonymous routes
     * return {@link ModelRef#ANONYMOUS_CREDENTIAL_ID}, explicit credential ids win next, inline
     * API keys bind to {@link #EXPLICIT_API_KEY_CREDENTIAL_ID}, and otherwise the effective
     * endpoint selects the official vendor default when applicable.
     *
     * @param spec primary route inputs
     * @return resolved credential id, or {@code null} when the route has no default
     * @throws IllegalArgumentException when the route endpoint is malformed or auth is contradictory
     */
    public static String explicitCredentialId(PrimaryRouteSpec spec) {
        Objects.requireNonNull(spec, "spec");
        String credentialId = normalizeOptional(spec.credentialId());
        validateAuthCombination(spec.anonymous(), credentialId, spec.hasInlineApiKey());
        if (spec.anonymous() || ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(credentialId)) {
            return ModelRef.ANONYMOUS_CREDENTIAL_ID;
        }
        if (credentialId != null) {
            return credentialId;
        }
        if (spec.hasInlineApiKey()) {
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
     * Resolves the primary credential id uniformly across anonymous, explicit-id, inline-key, and
     * official-origin default routes.
     */
    private static String resolvePrimaryCredentialId(
            String api,
            URI endpoint,
            String configuredId,
            boolean hasInlineApiKey,
            boolean anonymous) {
        if (anonymous || ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(configuredId)) {
            return ModelRef.ANONYMOUS_CREDENTIAL_ID;
        }
        if (configuredId != null) {
            return configuredId;
        }
        if (hasInlineApiKey) {
            return EXPLICIT_API_KEY_CREDENTIAL_ID;
        }
        return ModelRouteSupport.defaultCredentialId(api, endpoint);
    }

    /** Rejects combining anonymous routing with inline keys or non-anonymous credential ids. */
    private static void validateAuthCombination(
            boolean anonymous, String credentialId, boolean hasInlineApiKey) {
        String normalizedId = normalizeOptional(credentialId);
        boolean isAnonymous = anonymous || ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(normalizedId);
        if (!isAnonymous) {
            return;
        }
        if (hasInlineApiKey) {
            throw new IllegalArgumentException(
                    "Anonymous model route cannot be combined with an inline API key");
        }
        if (normalizedId != null && !ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(normalizedId)) {
            throw new IllegalArgumentException(
                    "Anonymous model route cannot be combined with explicit credentialId '"
                            + normalizedId + "'");
        }
    }

    /** Returns whether the protocol has first-class routing defaults in model routing support. */
    private static boolean isBuiltInApi(String api) {
        return ModelApi.OPENAI_COMPLETIONS.equals(api)
                || ModelApi.OPENAI_RESPONSES.equals(api)
                || ModelApi.ANTHROPIC_MESSAGES.equals(api)
                || ModelApi.GOOGLE_GEMINI.equals(api)
                || ModelApi.MOCK.equals(api);
    }

    /** Parses a custom extension base URL, rejecting malformed URIs and embedded userinfo cleanly. */
    private static URI parseCustomUri(String raw) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException ignored) {
            // Omit the raw URI.create exception cause so embedded secrets never leak in stack traces.
            throw new IllegalArgumentException(
                    "ja.agent.model.base-url must be a valid URI: "
                            + ModelRouteSupport.redactEndpoint(raw));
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
