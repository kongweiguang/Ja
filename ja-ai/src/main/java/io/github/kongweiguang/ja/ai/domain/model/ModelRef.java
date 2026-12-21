/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.net.URI;
import java.util.Objects;

/**
 * Model routing and endpoint reference; credentials are referenced by id and never stored here.
 *
 * @author kongweiguang
 * @param provider provider identifier
 * @param model upstream model identifier
 * @param api protocol identifier
 * @param endpoint complete protocol endpoint
 * @param credentialId credential lookup key, not a secret
 * @param compatibility vendor compatibility settings
 */
public record ModelRef(
        String provider,
        String model,
        String api,
        URI endpoint,
        String credentialId,
        CompatibilityProfile compatibility) {
    /** Validates required routing data without accepting plaintext credentials. */
    public ModelRef {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(compatibility, "compatibility");
    }

    /** Creates an OpenAI chat-completions reference using OPENAI_API_KEY. */
    public static ModelRef openAi(String model) {
        return new ModelRef(
                "openai",
                model,
                ModelApi.OPENAI_COMPLETIONS,
                URI.create("https://api.openai.com/v1/chat/completions"),
                "OPENAI_API_KEY",
                CompatibilityProfile.standard());
    }

    /** Creates an OpenAI responses reference using OPENAI_API_KEY. */
    public static ModelRef openAiResponses(String model) {
        return new ModelRef(
                "openai",
                model,
                ModelApi.OPENAI_RESPONSES,
                URI.create("https://api.openai.com/v1/responses"),
                "OPENAI_API_KEY",
                CompatibilityProfile.standard());
    }

    /** Creates an Anthropic messages reference using ANTHROPIC_API_KEY. */
    public static ModelRef anthropic(String model) {
        return new ModelRef(
                "anthropic",
                model,
                ModelApi.ANTHROPIC_MESSAGES,
                URI.create("https://api.anthropic.com/v1/messages"),
                "ANTHROPIC_API_KEY",
                CompatibilityProfile.standard());
    }

    /** Creates an OpenAI-compatible chat-completions reference from a base URL. */
    public static ModelRef openAiCompatible(
            String provider, String model, String baseUrl, String credentialId) {
        return openAiCompatible(provider, model, parseUri(baseUrl), credentialId);
    }

    /** Creates an OpenAI-compatible chat-completions reference from a base URI. */
    public static ModelRef openAiCompatible(
            String provider, String model, URI baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        String value = baseUrl.toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        URI endpoint = value.endsWith("/chat/completions")
                ? parseUri(value)
                : parseUri(value + "/chat/completions");
        return new ModelRef(
                provider,
                model,
                ModelApi.OPENAI_COMPLETIONS,
                endpoint,
                credentialId,
                CompatibilityProfile.openAiCompatible());
    }

    /** Creates a local mock reference which requires no credential. */
    public static ModelRef mock(String model) {
        return new ModelRef(
                "mock",
                model,
                ModelApi.MOCK,
                URI.create("http://localhost/mock"),
                null,
                CompatibilityProfile.standard());
    }

    /** Returns a copy with a different complete endpoint, useful for private gateways and tests. */
    public ModelRef withEndpoint(URI endpoint) {
        return new ModelRef(provider, model, api, endpoint, credentialId, compatibility);
    }

    /** Returns a copy with different vendor compatibility settings. */
    public ModelRef withCompatibility(CompatibilityProfile compatibility) {
        return new ModelRef(provider, model, api, endpoint, credentialId, compatibility);
    }

    /** Parses a URI and translates syntax failures into the module's client error. */
    private static URI parseUri(String value) {
        Objects.requireNonNull(value, "baseUrl");
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid model endpoint: " + value);
        }
    }
}
