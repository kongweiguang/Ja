/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies SSE serialization never exposes raw credentials, unprojected tool arguments, or inline
 * image/document base64 payloads, and reports all Phase 8 stable error codes.
 *
 * @author kongweiguang
 */
class AgentEventRedactionTest {
    private static final String SESSION_ID = "session-1";
    private static final String RUN_ID = "run-1";
    private static final Instant NOW = Instant.parse("2026-06-01T08:00:00Z");
    private final AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);

    /** Redacts credential-shaped keys and values in approval argument summaries and resolutions. */
    @Test
    void redactsSecretsInApprovalArgumentSummaryAndResolution() throws Exception {
        JsonObject argumentSummary = JsonObject.builder()
                .put("orderId", "ORD-123")
                .put("apiKey", "raw-api-key-secret")
                .put("x-auth-token", "raw-auth-token")
                .put("maxTokens", 1024)
                .put("command", "curl -H 'Authorization: Bearer abc.def.ghi' sk-live-secret-123")
                .build();
        ApprovalRequest request = new ApprovalRequest(
                "approval-1",
                "batch-1",
                SessionKey.of(SESSION_ID),
                RUN_ID,
                1,
                0,
                "call-1",
                "refund_order",
                argumentSummary,
                "Refund requires review",
                7L,
                "entry-7",
                NOW,
                NOW.plus(Duration.ofMinutes(10)));
        ApprovalResolution resolution = new ApprovalResolution(
                "approval-1",
                ApprovalDecision.DENY,
                "operator",
                "denied token=raw-resolution-token Bearer abc.def.ghi",
                NOW.plusSeconds(5));
        ApprovalBatchView batch = new ApprovalBatchView(
                "batch-1",
                RUN_ID,
                1L,
                7L,
                List.of(new ApprovalView(request, ApprovalStatus.PENDING, null)),
                NOW);
        ApprovalView resolved = new ApprovalView(request, ApprovalStatus.DENIED, resolution);

        String requestedJson = serializer.serialize(
                new AgentEvent.ApprovalRequested(SESSION_ID, RUN_ID, batch));
        String resolvedJson = serializer.serialize(
                new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, resolved, 2L));

        assertThat(requestedJson)
                .doesNotContain("raw-api-key-secret", "raw-auth-token", "abc.def.ghi",
                        "sk-live-secret-123", "raw-resolution-token")
                .contains("\"orderId\":\"ORD-123\"", "\"maxTokens\":1024", "[redacted]");
        JsonNode requested = MAPPER.readTree(requestedJson);
        JsonNode summary = requested.path("batch").path("approvals").get(0).path("argumentSummary");
        assertThat(summary.path("orderId").asText()).isEqualTo("ORD-123");
        assertThat(summary.path("apiKey").asText()).isEqualTo("[redacted]");
        assertThat(summary.path("x-auth-token").asText()).isEqualTo("[redacted]");
        assertThat(summary.path("maxTokens").asLong()).isEqualTo(1024L);

        assertThat(resolvedJson)
                .doesNotContain("raw-api-key-secret", "raw-auth-token", "abc.def.ghi",
                        "sk-live-secret-123", "raw-resolution-token")
                .contains("[redacted]");
        JsonNode resolvedReason = MAPPER.readTree(resolvedJson)
                .path("approval").path("resolution").path("reason");
        assertThat(resolvedReason.asText()).contains("[redacted]");
    }

    /** Never reads or emits inline image/document base64 payloads while keeping safe metadata. */
    @Test
    void neverExposesAttachmentBase64InMessagesOrToolResults() throws Exception {
        String imageBase64 = Base64.getEncoder().encodeToString(
                "super-secret-image-payload".getBytes(StandardCharsets.UTF_8));
        String pdfBase64 = Base64.getEncoder().encodeToString(
                "super-secret-pdf-payload".getBytes(StandardCharsets.UTF_8));
        ImageContent image = new ImageContent(imageBase64, "image/png");
        DocumentContent document = new DocumentContent(pdfBase64, "application/pdf", "invoice.pdf");

        UserMessage userMessage = new UserMessage(
                List.of(TextContent.of("please inspect attachments"), image, document), NOW);
        String userStartJson = serializer.serialize(
                new AgentEvent.MessageStart(SESSION_ID, RUN_ID, userMessage));
        String userEndJson = serializer.serialize(
                new AgentEvent.MessageEnd(SESSION_ID, RUN_ID, userMessage));
        assertSafeAttachments(userStartJson, imageBase64, pdfBase64, "user-start");
        assertSafeAttachments(userEndJson, imageBase64, pdfBase64, "user-end");

        ToolResultMessage toolMessage = new ToolResultMessage(
                "call-1",
                "read_file",
                List.of(TextContent.of("loaded"), image, document),
                false,
                NOW,
                Duration.ofMillis(5));
        String toolMessageJson = serializer.serialize(
                new AgentEvent.MessageEnd(SESSION_ID, RUN_ID, toolMessage));
        assertSafeAttachments(toolMessageJson, imageBase64, pdfBase64, "tool-message");

        AssistantMessage assistantMessage = new AssistantMessage(
                List.of(TextContent.of("done"), image, document),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.STOP,
                null,
                NOW,
                Duration.ofMillis(1));
        String assistantJson = serializer.serialize(
                new AgentEvent.MessageEnd(SESSION_ID, RUN_ID, assistantMessage));
        assertSafeAttachments(assistantJson, imageBase64, pdfBase64, "assistant");

        ToolResult toolResult = ToolResult.of(
                List.of(TextContent.of("ok"), image, document), null, false);
        String toolResultJson = serializer.serialize(
                new AgentEvent.ToolExecutionEnd(SESSION_ID, RUN_ID, "call-1", "read_file", toolResult));
        assertSafeAttachments(toolResultJson, imageBase64, pdfBase64, "tool-result");
    }

    /** Verifies every Phase 8 error code serializes its stable external code and safe message. */
    @Test
    void serializesAllPhase8ErrorCodesInRunFailed() throws Exception {
        Map<JaErrorCode, String> phase8Codes = new LinkedHashMap<>();
        phase8Codes.put(JaErrorCode.UNSUPPORTED_MEDIA, "A0415");
        phase8Codes.put(JaErrorCode.ATTACHMENT_TOO_LARGE, "A0702");
        phase8Codes.put(JaErrorCode.INVALID_ATTACHMENT, "A0701");
        phase8Codes.put(JaErrorCode.OUTPUT_VALIDATION_FAILED, "C0210");
        phase8Codes.put(JaErrorCode.APPROVAL_CONFLICT, "A0409");
        phase8Codes.put(JaErrorCode.APPROVAL_EXPIRED, "A0410");
        phase8Codes.put(JaErrorCode.RUN_OUTCOME_UNKNOWN, "B0400");

        for (Map.Entry<JaErrorCode, String> entry : phase8Codes.entrySet()) {
            JaException failure = JaException.of(
                    entry.getKey(),
                    false,
                    null,
                    null,
                    "phase8 failure Bearer abc.def.ghi",
                    null);
            String json = serializer.serialize(
                    new AgentEvent.RunFailed(SESSION_ID, RUN_ID, failure, RunState.FAILED));
            JsonNode node = MAPPER.readTree(json);
            assertThat(node.path("type").asText()).isEqualTo("run_failed");
            assertThat(node.path("state").asText()).isEqualTo("FAILED");
            assertThat(node.path("errorCode").asText())
                    .as("errorCode for %s", entry.getKey())
                    .isEqualTo(entry.getValue());
            assertThat(node.path("code").asText()).isEqualTo(entry.getValue());
            assertThat(node.path("error").asText()).contains("[redacted]");
            assertThat(json).doesNotContain("abc.def.ghi");
        }
    }

    /** Asserts base64 payloads never appear and safe metadata is projected for every attachment. */
    private static void assertSafeAttachments(
            String json, String imageBase64, String pdfBase64, String context) throws Exception {
        assertThat(json)
                .as(context)
                .doesNotContain(imageBase64, pdfBase64, "\"base64Data\"");
        JsonNode attachments = MAPPER.readTree(json).path("attachments");
        assertThat(attachments.isArray()).as(context).isTrue();
        assertThat(attachments.size()).as(context).isEqualTo(2);
        assertThat(attachments.get(0).path("type").asText()).isEqualTo("image");
        assertThat(attachments.get(0).path("mimeType").asText()).isEqualTo("image/png");
        assertThat(attachments.get(1).path("type").asText()).isEqualTo("document");
        assertThat(attachments.get(1).path("mimeType").asText()).isEqualTo("application/pdf");
        assertThat(attachments.get(1).path("fileName").asText()).isEqualTo("invoice.pdf");
    }
}
