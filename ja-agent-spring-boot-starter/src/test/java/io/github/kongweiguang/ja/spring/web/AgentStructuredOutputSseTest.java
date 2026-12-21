/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.FakeRun;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.RecordingEmitter;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.TestSseBridge;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies structured-output observability events and the final structured JSON remain visible and
 * correctly projected over the SSE bridge.
 *
 * @author kongweiguang
 */
class AgentStructuredOutputSseTest {
    private static final String SESSION_ID = "session-1";
    private static final String RUN_ID = "run-1";
    private static final Instant NOW = Instant.parse("2026-06-01T08:00:00Z");

    /** Serializes all new model-call, correction, and sub-run events with explicit safe fields. */
    @Test
    void serializesStructuredOutputLifecycleEvents() throws Exception {
        AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);
        AgentEvent.ModelCallStarted started = new AgentEvent.ModelCallStarted(
                SESSION_ID, RUN_ID, 1, 1, "openai", "openai-completions", "gpt-4.1-mini");
        AgentEvent.ModelCallEnded ended = new AgentEvent.ModelCallEnded(
                SESSION_ID,
                RUN_ID,
                1,
                2,
                new Usage(120, 30, 10, 5, 3, 150),
                Duration.ofMillis(125),
                "completed");
        AgentEvent.OutputCorrectionRequested correction = new AgentEvent.OutputCorrectionRequested(
                SESSION_ID, RUN_ID, 1, 2, "native-json-schema",
                "missing required field total");
        AgentEvent.SubRunEnded subRun = new AgentEvent.SubRunEnded(
                SESSION_ID, RUN_ID, "child-session", "child-run", "completed");

        assertThat(AgentEventSerializer.eventName(started)).isEqualTo("model_call_started");
        assertThat(AgentEventSerializer.eventName(ended)).isEqualTo("model_call_ended");
        assertThat(AgentEventSerializer.eventName(correction))
                .isEqualTo("output_correction_requested");
        assertThat(AgentEventSerializer.eventName(subRun)).isEqualTo("sub_run_ended");

        JsonNode startedNode = MAPPER.readTree(serializer.serialize(started));
        assertThat(startedNode.path("type").asText()).isEqualTo("model_call_started");
        assertThat(startedNode.path("turnIndex").asInt()).isEqualTo(1);
        assertThat(startedNode.path("attempt").asInt()).isEqualTo(1);
        assertThat(startedNode.path("provider").asText()).isEqualTo("openai");
        assertThat(startedNode.path("api").asText()).isEqualTo("openai-completions");
        assertThat(startedNode.path("model").asText()).isEqualTo("gpt-4.1-mini");

        JsonNode endedNode = MAPPER.readTree(serializer.serialize(ended));
        assertThat(endedNode.path("type").asText()).isEqualTo("model_call_ended");
        assertThat(endedNode.path("turnIndex").asInt()).isEqualTo(1);
        assertThat(endedNode.path("attempt").asInt()).isEqualTo(2);
        assertThat(endedNode.path("durationMs").asLong()).isEqualTo(125L);
        assertThat(endedNode.path("outcome").asText()).isEqualTo("completed");
        JsonNode usage = endedNode.path("usage");
        assertThat(usage.path("inputTokens").asLong()).isEqualTo(120L);
        assertThat(usage.path("outputTokens").asLong()).isEqualTo(30L);
        assertThat(usage.path("cacheReadTokens").asLong()).isEqualTo(10L);
        assertThat(usage.path("cacheWriteTokens").asLong()).isEqualTo(5L);
        assertThat(usage.path("reasoningTokens").asLong()).isEqualTo(3L);
        assertThat(usage.path("totalTokens").asLong()).isEqualTo(150L);

        JsonNode correctionNode = MAPPER.readTree(serializer.serialize(correction));
        assertThat(correctionNode.path("type").asText()).isEqualTo("output_correction_requested");
        assertThat(correctionNode.path("turnIndex").asInt()).isEqualTo(1);
        assertThat(correctionNode.path("attempt").asInt()).isEqualTo(2);
        assertThat(correctionNode.path("strategy").asText()).isEqualTo("native-json-schema");
        assertThat(correctionNode.path("reason").asText())
                .isEqualTo("missing required field total");

        JsonNode subRunNode = MAPPER.readTree(serializer.serialize(subRun));
        assertThat(subRunNode.path("type").asText()).isEqualTo("sub_run_ended");
        assertThat(subRunNode.path("childSessionId").asText()).isEqualTo("child-session");
        assertThat(subRunNode.path("childRunId").asText()).isEqualTo("child-run");
        assertThat(subRunNode.path("outcome").asText()).isEqualTo("completed");
    }

    /** Streams the structured lifecycle events and the final JSON answer through the SSE bridge. */
    @Test
    void streamsStructuredLifecycleAndFinalJsonOverSse() throws Exception {
        String finalJson = "{\"total\":42,\"currency\":\"CNY\"}";
        AssistantMessage finalMessage = new AssistantMessage(
                List.of(TextContent.of(finalJson)),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                new Usage(120, 30, 10, 5, 3, 150),
                StopReason.STOP,
                null,
                NOW,
                Duration.ofMillis(125));
        AgentResult result = new AgentResult(
                SESSION_ID,
                RUN_ID,
                RunState.COMPLETED,
                finalMessage,
                List.of(finalMessage),
                new Usage(120, 30, 10, 5, 3, 150),
                1,
                Duration.ofMillis(200),
                null);
        FakeRun run = new FakeRun(SESSION_ID, RUN_ID);
        RecordingEmitter emitter = new RecordingEmitter();
        try (TestSseBridge bridge = new TestSseBridge(Duration.ofSeconds(15), emitter)) {
            bridge.bridge(run, 0, Duration.ofSeconds(5));
            run.emit(new AgentEvent.ModelCallStarted(
                    SESSION_ID, RUN_ID, 1, 1, "mock", "mock", "test-model"));
            run.emit(new AgentEvent.ModelCallEnded(
                    SESSION_ID,
                    RUN_ID,
                    1,
                    1,
                    new Usage(120, 30, 10, 5, 3, 150),
                    Duration.ofMillis(125),
                    "completed"));
            run.emit(new AgentEvent.OutputCorrectionRequested(
                    SESSION_ID, RUN_ID, 1, 1, "native-json-schema",
                    "missing required field total"));
            run.emit(new AgentEvent.SubRunEnded(
                    SESSION_ID, RUN_ID, "child-session", "child-run", "completed"));
            run.complete(result);

            emitter.awaitFrames(5);
            emitter.awaitCompletion();
            assertThat(emitter.frames()).extracting(AgentSseTestSupport::eventNameOf)
                    .containsExactly(
                            "model_call_started",
                            "model_call_ended",
                            "output_correction_requested",
                            "sub_run_ended",
                            "run_completed");
            assertThat(emitter.frames().get(1)).contains("\"totalTokens\":150")
                    .contains("\"durationMs\":125");
            assertThat(emitter.frames().get(2)).contains("output_correction_requested")
                    .contains("\"strategy\":\"native-json-schema\"");

            String completedData = emitter.frames().get(4).lines()
                    .filter(line -> line.startsWith("data:"))
                    .findFirst()
                    .orElseThrow();
            JsonNode completed = MAPPER.readTree(
                    completedData.substring("data:".length()).stripLeading());
            assertThat(completed.path("state").asText()).isEqualTo("COMPLETED");
            assertThat(completed.path("text").asText()).isEqualTo(finalJson);
            assertThat(MAPPER.readTree(completed.path("text").asText()).path("total").asInt())
                    .isEqualTo(42);
            assertThat(completed.path("totalTokens").asLong()).isEqualTo(150L);
            assertThat(run.abortInvocations).hasValue(0);
        } finally {
            run.close();
        }
    }
}
