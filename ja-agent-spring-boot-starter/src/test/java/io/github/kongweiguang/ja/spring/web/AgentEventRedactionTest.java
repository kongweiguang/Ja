/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.MAPPER;
import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.dataOf;
import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.eventNameOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.kongweiguang.ja.agent.application.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.application.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.infrastructure.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.RecordingEmitter;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.RecordingJournal;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.TestSseBridge;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies Golden Wire event names, recursive credential redaction, attachment base64 omission, and
 * stable error codes delivered through {@link AgentSseBridge} and core {@link AgentEventWireCodec}
 * (SP04).
 *
 * @author kongweiguang
 */
class AgentEventRedactionTest {
    private static final Instant NOW = Instant.parse("2026-12-22T07:00:00Z");
    private static final RunKey RUN_KEY = RunKey.of(new SessionKey("t1", "u1", "s1"), "run-redact");
    private final AgentEventWireCodec codec = new AgentEventWireCodec(new JacksonJsonCodec());

    /** Redacts secrets inside suspension requests and answers on the SSE wire. */
    @Test
    void redactsSecretsInSuspensionFramesViaSseBridge() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, channel, codec, 64, 10L);

        ApprovalRequest request = new ApprovalRequest(
                "call-1",
                "refund_order",
                JsonObject.builder()
                        .put("orderId", "ORD-123")
                        .put("apiKey", "raw-api-key-secret")
                        .put("x-auth-token", "raw-auth-token")
                        .put("note", "Authorization: Bearer abc.def.ghi")
                        .build(),
                "Review token=raw-reason-secret");
        SuspensionItem item = new SuspensionItem(
                "item-1",
                0,
                "intent-1",
                request,
                NOW.plus(Duration.ofMinutes(10L)),
                ItemState.DENIED,
                new ApprovalAnswer(false, "denied Bearer xyz.secret.token"),
                "operator-1",
                "op-1",
                NOW);
        SuspensionBatch batch = new SuspensionBatch(
                "batch-1", RUN_KEY, 1L, SuspensionState.READY, List.of(item), NOW, NOW);

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            RecordingEmitter emitter = bridge.emitter();
            bridge.bridge(RUN_KEY, (String) null, Duration.ofSeconds(5L));
            channel.publish(RUN_KEY, new SequencedEvent<>(
                    1L, NOW, new AgentEvent.SuspensionOpened(RUN_KEY, batch)));
            emitter.awaitFrames(1);

            String frame = emitter.frames().get(0);
            assertThat(eventNameOf(frame)).isEqualTo("suspension.opened");
            String data = dataOf(frame);
            assertThat(data)
                    .doesNotContain(
                            "raw-api-key-secret",
                            "raw-auth-token",
                            "abc.def.ghi",
                            "raw-reason-secret",
                            "xyz.secret.token")
                    .contains("[redacted]", "ORD-123");
            JsonNode root = MAPPER.readTree(data);
            JsonNode summary = root.path("payload").path("batch").path("items").get(0)
                    .path("request").path("argumentSummary");
            assertThat(summary.path("apiKey").asText()).isEqualTo("[redacted]");
            assertThat(summary.path("x-auth-token").asText()).isEqualTo("[redacted]");
        }
    }

    /** Omits inline image/document base64 payloads and redacts tool execution secrets. */
    @Test
    void omitsAttachmentBase64AndRedactsNestedToolSecrets() throws Exception {
        String imageBase64 = Base64.getEncoder().encodeToString(
                "secret-image-bytes".getBytes(StandardCharsets.UTF_8));
        String pdfBase64 = Base64.getEncoder().encodeToString(
                "secret-pdf-bytes".getBytes(StandardCharsets.UTF_8));
        UserMessage userMessage = new UserMessage(
                List.of(
                        TextContent.of("inspect"),
                        new ImageContent(imageBase64, "image/png"),
                        new DocumentContent(pdfBase64, "application/pdf", "invoice.pdf")),
                NOW);
        String messageJson = codec.encodeEvent(
                new AgentEvent.MessageEnd(RUN_KEY, "att-1", userMessage), 1L, 10L, 1L);
        assertThat(messageJson).doesNotContain(imageBase64, pdfBase64).contains("dataRedacted");

        ToolResult result = ToolResult.of(
                List.of(TextContent.of("ok")),
                JsonObject.builder()
                        .put("orderId", "ORD-789")
                        .put("nested", JsonObject.builder()
                                .put("secret", "nested-secret-value")
                                .put("safe", "visible-value")
                                .build())
                        .build(),
                false);
        String toolJson = codec.encodeEvent(
                new AgentEvent.ToolExecutionEnd(RUN_KEY, "call-2", "inspect", "exec-2", result),
                2L,
                10L,
                2L);
        assertThat(toolJson)
                .doesNotContain("nested-secret-value")
                .contains("ORD-789", "visible-value", "[redacted]");
    }

    /** Preserves stable 1.0 five-character error codes while redacting bearer tokens in messages. */
    @Test
    void preservesStableErrorCodesAndRedactsFailureText() throws Exception {
        JaException failure = JaException.of(
                JaErrorCode.SUSPENSION_CONFLICT,
                false,
                409,
                null,
                "conflict with Bearer abc.def.ghi",
                null);
        String json = codec.encodeEvent(
                new AgentEvent.RunFailed(RUN_KEY, failure, RunState.FAILED), 3L, 10L, 3L);
        assertThat(json).doesNotContain("abc.def.ghi");
        JsonNode root = MAPPER.readTree(json);
        assertThat(root.path("event").asText()).isEqualTo("run.failed");
        assertThat(root.path("payload").path("error").path("code").asText()).isEqualTo("A0409");
        assertThat(root.path("payload").path("error").path("message").asText())
                .contains("[redacted]");
    }
}
