/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.profile.ValidationReport;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.spi.Credentials;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;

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
}
