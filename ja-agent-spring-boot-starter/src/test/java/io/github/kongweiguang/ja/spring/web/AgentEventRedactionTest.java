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
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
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
                        "sk-live-secret-123", "raw-resolution-token", "1024")
                .contains("\"orderId\":\"ORD-123\"", "[redacted]");
        JsonNode requested = MAPPER.readTree(requestedJson);
        JsonNode summary = requested.path("batch").path("approvals").get(0).path("argumentSummary");
        assertThat(summary.path("orderId").asText()).isEqualTo("ORD-123");
        assertThat(summary.path("apiKey").asText()).isEqualTo("[redacted]");
        assertThat(summary.path("x-auth-token").asText()).isEqualTo("[redacted]");
        assertThat(summary.path("maxTokens").path("redacted").asBoolean()).isTrue();
        assertThat(summary.path("maxTokens").path("type").asText()).isEqualTo("number");
        assertThat(summary.path("maxTokens").path("length").asLong()).isEqualTo(4L);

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

    /** Verifies ToolCallEnd emits only bounded argument metadata and never raw argument values. */
    @Test
    void toolCallEndProjectsSafeArgumentSummaryWithoutRawValues() throws Exception {
        String base64 = Base64.getEncoder().encodeToString(
                "binary-tool-argument-payload".repeat(40).getBytes(StandardCharsets.UTF_8));
        JsonObject arguments = JsonObject.builder()
                .put("expression", "1 + 1")
                .put("city", "Shanghai")
                .put("orderId", "ORD-123")
                .put("apiKey", "secret-token-value")
                .put("body", "raw-body-secret-value")
                .put("query", "select-secret-query")
                .put("document", "raw-document-secret")
                .put("data", base64)
                .put("blob", "raw-blob-secret")
                .put("content", "raw-content-secret")
                .put("large", "z".repeat(300))
                .build();
        ToolCall call = ToolCall.of("call-1", "upload_document", arguments);
        AssistantMessage partial = new AssistantMessage(
                List.of(TextContent.of("working")),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);

        String json = serializer.serialize(new AgentEvent.MessageDelta(
                SESSION_ID,
                RUN_ID,
                new AssistantMessageEvent.ToolCallEnd(0, call, partial)));

        assertThat(json)
                .doesNotContain("secret-token-value", "raw-body-secret-value", "select-secret-query",
                        "raw-document-secret", base64, "raw-blob-secret", "raw-content-secret",
                        "z".repeat(300));
        JsonNode node = MAPPER.readTree(json);
        assertThat(node.path("deltaType").asText()).isEqualTo("tool_call_end");
        assertThat(node.path("toolCallId").asText()).isEqualTo("call-1");
        assertThat(node.path("toolName").asText()).isEqualTo("upload_document");
        JsonNode projected = node.path("arguments");
        assertThat(projected.path("expression").path("redacted").asBoolean()).isTrue();
        assertThat(projected.path("expression").path("type").asText()).isEqualTo("string");
        assertThat(projected.path("expression").path("length").asLong()).isEqualTo(5L);
        assertThat(projected.path("city").path("redacted").asBoolean()).isTrue();
        assertThat(projected.path("city").path("length").asLong()).isEqualTo(8L);
        assertThat(projected.path("orderId").asText()).isEqualTo("ORD-123");
        assertThat(projected.path("apiKey").asText()).isEqualTo("[redacted]");
        for (String payloadKey : List.of("body", "query", "document", "data", "blob", "content")) {
            assertThat(projected.path(payloadKey).path("type").asText()).isEqualTo("string");
            assertThat(projected.path(payloadKey).path("length").asLong()).isPositive();
        }
        assertThat(projected.path("large").path("type").asText()).isEqualTo("string");
        assertThat(projected.path("large").path("length").asLong()).isEqualTo(300L);
        assertThat(node.path("argumentKeys").isArray()).isTrue();
        assertThat(node.path("argumentKeys").size()).isEqualTo(11);
        assertThat(node.path("argumentSummary").size()).isEqualTo(projected.size());
    }

    /** Verifies ToolExecutionStart redacts payload fields and summarizes large strings while keeping short scalars. */
    @Test
    void toolExecutionStartProjectsSafeArgumentSummary() throws Exception {
        String base64 = Base64.getEncoder().encodeToString(
                "execution-binary-payload".repeat(40).getBytes(StandardCharsets.UTF_8));
        JsonObject arguments = JsonObject.builder()
                .put("expression", "price * 2")
                .put("city", "Hangzhou")
                .put("orderId", "ORD-456")
                .put("secret", "top-secret-value")
                .put("data", base64)
                .put("blob", "blob-secret-value")
                .put("base64", "base64-secret-value")
                .put("body", "body-secret-value")
                .put("document", "document-secret-value")
                .put("content", "content-secret-value")
                .put("large", "q".repeat(300))
                .build();

        String json = serializer.serialize(new AgentEvent.ToolExecutionStart(
                SESSION_ID, RUN_ID, "call-2", "analyze", arguments));

        assertThat(json)
                .doesNotContain("top-secret-value", base64, "blob-secret-value", "base64-secret-value",
                        "body-secret-value", "document-secret-value", "content-secret-value",
                        "q".repeat(300));
        JsonNode projected = MAPPER.readTree(json).path("arguments");
        assertThat(projected.path("expression").path("redacted").asBoolean()).isTrue();
        assertThat(projected.path("expression").path("type").asText()).isEqualTo("string");
        assertThat(projected.path("expression").path("length").asLong()).isEqualTo(9L);
        assertThat(projected.path("city").path("redacted").asBoolean()).isTrue();
        assertThat(projected.path("orderId").asText()).isEqualTo("ORD-456");
        assertThat(projected.path("secret").asText()).isEqualTo("[redacted]");
        assertThat(projected.path("data").path("type").asText()).isEqualTo("string");
        assertThat(projected.path("large").path("length").asLong()).isEqualTo(300L);
    }

    /**
     * Verifies every non-allowlisted scalar field collapses to metadata in both tool-call and
     * execution-start SSE frames, closing the arbitrary-field leak from the old denylist projection.
     */
    @Test
    void nonAllowlistedConfidentialScalarFieldsNeverReachSseFrames() throws Exception {
        JsonObject arguments = JsonObject.builder()
                .put("orderId", "ORD-900")
                .put("memo", "confidential-salary-42")
                .put("internalComment", "vip-secret")
                .put("customerNote", "SSN-123")
                .build();
        ToolCall call = ToolCall.of("call-9", "annotate_order", arguments);
        AssistantMessage partial = new AssistantMessage(
                List.of(TextContent.of("working")),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);

        String toolCallEndJson = serializer.serialize(new AgentEvent.MessageDelta(
                SESSION_ID,
                RUN_ID,
                new AssistantMessageEvent.ToolCallEnd(0, call, partial)));
        String executionStartJson = serializer.serialize(new AgentEvent.ToolExecutionStart(
                SESSION_ID, RUN_ID, "call-9", "annotate_order", arguments));

        for (String json : List.of(toolCallEndJson, executionStartJson)) {
            assertThat(json)
                    .doesNotContain(
                            "confidential-salary-42",
                            "vip-secret",
                            "SSN-123");
            JsonNode projected = MAPPER.readTree(json).path("arguments");
            assertThat(projected.path("orderId").asText()).isEqualTo("ORD-900");
            for (String unknown : List.of("memo", "internalComment", "customerNote")) {
                JsonNode metadata = projected.path(unknown);
                assertThat(metadata.path("redacted").asBoolean())
                        .as("redacted metadata for %s", unknown)
                        .isTrue();
                assertThat(metadata.path("type").asText()).isEqualTo("string");
                assertThat(metadata.path("length").asLong()).isPositive();
            }
        }
        JsonNode memo = MAPPER.readTree(toolCallEndJson).path("arguments").path("memo");
        assertThat(memo.path("length").asLong()).isEqualTo("confidential-salary-42".length());
    }

    /**
     * Verifies that allowlist-key normalization never strips Unicode letters, punctuation, or
     * separators during authorization. Unknown fields like {@code "name备注"} or
     * {@code "id_秘密"} must never collide with allowlisted {@code "name"} or {@code "id"}
     * and expose their raw confidential scalar values (P0-03 regression).
     */
    @Test
    void unicodeSuffixedAllowlistCollisionsNeverExposeRawScalars() throws Exception {
        JsonObject arguments = JsonObject.builder()
                .put("name", "safe-public-name")
                .put("id", "safe-public-id")
                .put("orderId", "ORD-100")
                .put("order_id", "ORD-200")
                .put("name备注", "secret-vip-42")
                .put("id_秘密", "confidential-99")
                .put("name!", "another-secret-7")
                .put("id-备注", "final-secret-9")
                .build();
        ToolCall call = ToolCall.of("call-unicode", "annotate_order", arguments);
        AssistantMessage partial = new AssistantMessage(
                List.of(TextContent.of("working")),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);

        String toolCallEndJson = serializer.serialize(new AgentEvent.MessageDelta(
                SESSION_ID,
                RUN_ID,
                new AssistantMessageEvent.ToolCallEnd(0, call, partial)));
        String executionStartJson = serializer.serialize(new AgentEvent.ToolExecutionStart(
                SESSION_ID, RUN_ID, "call-unicode", "annotate_order", arguments));

        for (String json : List.of(toolCallEndJson, executionStartJson)) {
            assertThat(json)
                    .doesNotContain(
                            "secret-vip-42",
                            "confidential-99",
                            "another-secret-7",
                            "final-secret-9");
            JsonNode projected = MAPPER.readTree(json).path("arguments");
            // Exact allowlisted names still match cleanly after lowercase-only normalization.
            assertThat(projected.path("name").asText()).isEqualTo("safe-public-name");
            assertThat(projected.path("id").asText()).isEqualTo("safe-public-id");
            assertThat(projected.path("orderId").asText()).isEqualTo("ORD-100");
            assertThat(projected.path("order_id").asText()).isEqualTo("ORD-200");
            // Unicode-suffixed and punctuation-suffixed keys never collide with allowlisted names.
            for (String collisionKey : List.of("name备注", "id_秘密", "name!", "id-备注")) {
                JsonNode metadata = projected.path(collisionKey);
                assertThat(metadata.path("redacted").asBoolean())
                        .as("redacted metadata for collision key %s", collisionKey)
                        .isTrue();
                assertThat(metadata.path("type").asText()).isEqualTo("string");
                assertThat(metadata.path("length").asLong()).isPositive();
            }
        }
    }

    /** Verifies callers can explicitly allowlist an otherwise metadata-only custom diagnostic field. */
    @Test
    void explicitAllowlistConfigurationExposesOnlyConfiguredFields() throws Exception {
        AgentEventSerializer custom =
                new AgentEventSerializer(MAPPER, java.util.Set.of("memo", "orderId"));
        JsonObject arguments = JsonObject.builder()
                .put("memo", "approved-memo")
                .put("internalComment", "still-secret")
                .build();

        String json = custom.serialize(new AgentEvent.ToolExecutionStart(
                SESSION_ID, RUN_ID, "call-10", "annotate_order", arguments));

        assertThat(json).contains("approved-memo").doesNotContain("still-secret");
        JsonNode projected = MAPPER.readTree(json).path("arguments");
        assertThat(projected.path("memo").asText()).isEqualTo("approved-memo");
        assertThat(projected.path("internalComment").path("redacted").asBoolean()).isTrue();
    }

    /** Verifies ToolExecutionEnd and Update details recursively redact Base64 and raw binary fields. */
    @Test
    void toolExecutionDetailsRecursivelyRedactBinaryAndBase64Fields() throws Exception {
        String base64 = Base64.getEncoder().encodeToString(
                "details-secret-binary-bytes".repeat(40).getBytes(StandardCharsets.UTF_8));
        JsonObject details = JsonObject.builder()
                .put("orderId", "ORD-789")
                .put("data", base64)
                .put("blob", "blob-secret-value")
                .put("base64Data", base64)
                .put("rawPayload", "raw-payload-secret")
                .put("image", base64)
                .put("bytes", "bytes-secret-value")
                .put("body", "body-secret-value")
                .put("query", "query-secret-value")
                .put("document", "document-secret-value")
                .put("content", "content-secret-value")
                .put("thumbnail", base64)
                .put("nested", JsonObject.builder()
                        .put("data", base64)
                        .put("secret", "nested-secret-value")
                        .put("safe", "nested-safe-value")
                        .build())
                .build();
        ToolResult result = ToolResult.of(List.of(TextContent.of("ok")), details, false);

        String endJson = serializer.serialize(
                new AgentEvent.ToolExecutionEnd(SESSION_ID, RUN_ID, "call-3", "inspect", result));
        String updateJson = serializer.serialize(
                new AgentEvent.ToolExecutionUpdate(SESSION_ID, RUN_ID, "call-3", "inspect", result));

        for (String json : List.of(endJson, updateJson)) {
            assertThat(json)
                    .doesNotContain(base64, "blob-secret-value", "raw-payload-secret",
                            "bytes-secret-value", "body-secret-value", "query-secret-value",
                            "document-secret-value", "content-secret-value", "nested-secret-value");
            JsonNode projected = MAPPER.readTree(json).path("details");
            assertThat(projected.path("orderId").asText()).isEqualTo("ORD-789");
            for (String payloadKey : List.of(
                    "data", "blob", "base64Data", "rawPayload", "image", "bytes",
                    "body", "query", "document", "content", "thumbnail")) {
                assertThat(projected.path(payloadKey).asText())
                        .as("redacted details field %s", payloadKey)
                        .isEqualTo("[redacted]");
            }
            assertThat(projected.path("nested").path("data").asText()).isEqualTo("[redacted]");
            assertThat(projected.path("nested").path("secret").asText()).isEqualTo("[redacted]");
            assertThat(projected.path("nested").path("safe").asText()).isEqualTo("nested-safe-value");
        }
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
