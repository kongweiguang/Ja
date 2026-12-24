/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.profile.ValidationReport;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Verifies explicit keyless routes build and execute through {@link AgentRuntime} without
 * requiring a credential lookup or emitting {@code UNAUTHORIZED}.
 *
 * @author kongweiguang
 */
class AnonymousModelRouteRuntimeTest {
    /** Accepts an anonymous OpenAI route at startup and executes with no Authorization header. */
    @Test
    void anonymousOpenAiRouteValidatesAndCompletesKeyless() throws Exception {
        MockWebServer server = new MockWebServer();
        server.start();
        try {
            server.enqueue(new MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                            + "data: [DONE]\n\n"));
            ModelRef model = ModelRef.openAi("qwen3", server.url("/v1").toString())
                    .withoutCredential();
            assertTrue(model.isAnonymous());
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .model(model)
                    .credentialResolver(Credentials.ofMap(Map.of()))
                    .autoRecovery(false)
                    .build()) {
                ValidationReport report = runtime.validate();
                assertTrue(report.isValid());
                assertTrue(report.issues().stream()
                        .noneMatch(issue -> "CREDENTIAL_MISSING".equals(issue.code())));

                AgentRun<String> run = runtime.openSession().prompt("ping");
                AgentResult<String> result =
                        run.result().toCompletableFuture().get(5, TimeUnit.SECONDS);
                assertTrue(result.isSuccess());
                assertEquals("ok", result.finalMessage().text());
                RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
                assertNull(request.getHeader("Authorization"));
                assertEquals("/v1/chat/completions", request.getPath());
            }
        } finally {
            server.shutdown();
        }
    }

    /** Honors RuntimeSettings provider, credentialId, anonymous, zero-config default, and validation. */
    @Test
    void runtimeSettingsHonorsAuthFieldsZeroConfigDefaultAndCompactionValidation() {
        assertThrows(
                JaException.class,
                () -> RuntimeSettings.defaults().toBuilder()
                        .anonymous(true)
                        .apiKey("sk-contradict")
                        .build());
        assertThrows(
                JaException.class,
                () -> RuntimeSettings.defaults().toBuilder()
                        .anonymous(true)
                        .credentialId("OPENAI_API_KEY")
                        .build());

        RuntimeSettings settings = RuntimeSettings.defaults().toBuilder()
                .apiProtocol(ModelApi.OPENAI_COMPLETIONS)
                .provider("openai-zero")
                .baseUrl(null)
                .model(null)
                .apiKey("sk-inline-secret")
                .build();
        assertFalse(settings.toString().contains("sk-inline-secret"));
        assertTrue(settings.toString().contains("provider=openai-zero"));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .settings(settings)
                .autoRecovery(false)
                .build()) {
            assertEquals("gpt-4.1-mini", runtime.model().model());
            assertEquals("openai-zero", runtime.model().provider());
            assertEquals(
                    ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID,
                    runtime.model().credentialId());
            assertTrue(runtime.validate().isValid());
        }

        ModelRef missingCredId = ModelRef.openAi("qwen3", "http://localhost:8000/v1", null);
        ModelRef missingSummaryCred = ModelRef.openAi("gpt-4.1-mini", "https://api.openai.com/v1", "MISSING_SUM_KEY");
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(missingCredId)
                .credentialResolver(id -> null)
                .compaction(
                        io.github.kongweiguang.ja.agent.context.ContextPolicy.defaults(),
                        new DefaultCompactionStrategy(
                                new DefaultTokenEstimator(),
                                new ModelSummaryGenerator(
                                        ProviderRegistry.createDefault(
                                                id -> java.util.Optional.empty()).resolve(missingSummaryCred),
                                        missingSummaryCred,
                                        ThinkingLevel.OFF)))
                .autoRecovery(false)
                .build()) {
            ValidationReport report = runtime.validate();
            assertTrue(report.issues().stream()
                    .anyMatch(issue -> "CREDENTIAL_ID_MISSING".equals(issue.code())));
            assertTrue(report.issues().stream()
                    .anyMatch(issue -> "CREDENTIAL_MISSING".equals(issue.code())
                            && "compaction.summaryModel.credentialId".equals(issue.field())));
        }
    }
}
