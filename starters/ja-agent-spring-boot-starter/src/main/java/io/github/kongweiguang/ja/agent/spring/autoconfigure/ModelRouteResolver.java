/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.PrimaryRouteSpec;
import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.SummaryRouteSpec;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.Objects;

/**
 * Thin Spring Boot adapter delegating primary and summary route resolution to the shared
 * framework-neutral {@link io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver}.
 *
 * @author kongweiguang
 */
final class ModelRouteResolver {
    /** Forwarded route-scoped credential id for explicit inline API keys. */
    static final String EXPLICIT_API_KEY_CREDENTIAL_ID =
            io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver
                    .EXPLICIT_API_KEY_CREDENTIAL_ID;

    private ModelRouteResolver() {
    }

    /** Resolves the primary model reference from bound Spring Boot model properties. */
    static ModelRef resolvePrimary(JaAgentProperties.ModelProperties model) {
        return io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.resolvePrimary(
                primarySpec(model));
    }

    /** Resolves the optional dedicated summary route against the resolved primary model. */
    static ModelRef resolveSummary(
            JaAgentProperties.CompactionProperties.SummaryProperties summary,
            ModelRef primaryModel) {
        return io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.resolveSummary(
                summarySpec(summary), primaryModel);
    }

    /** Resolves the credential id for an explicit inline API key with core parity. */
    static String explicitCredentialId(JaAgentProperties.ModelProperties model) {
        return io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.explicitCredentialId(
                primarySpec(model));
    }

    /** Projects bound model properties into the shared primary route specification. */
    private static PrimaryRouteSpec primarySpec(JaAgentProperties.ModelProperties model) {
        Objects.requireNonNull(model, "model");
        String apiKey = model.getApiKey();
        boolean hasInlineApiKey = apiKey != null && !apiKey.isBlank();
        return new PrimaryRouteSpec(
                model.getApi(),
                model.getProvider(),
                model.getName(),
                model.getBaseUrl(),
                model.getCredentialId(),
                hasInlineApiKey,
                model.isAnonymous());
    }

    /** Projects bound summary properties into the shared summary route specification. */
    private static SummaryRouteSpec summarySpec(
            JaAgentProperties.CompactionProperties.SummaryProperties summary) {
        Objects.requireNonNull(summary, "summary");
        return new SummaryRouteSpec(
                summary.getModelApi(),
                summary.getModelProvider(),
                summary.getModelName(),
                summary.getModelBaseUrl(),
                summary.getModelCredentialId(),
                summary.isModelAnonymous());
    }
}
