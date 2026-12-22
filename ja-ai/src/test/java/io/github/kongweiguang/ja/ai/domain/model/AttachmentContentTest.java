/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for multimodal attachment content, DocumentContent MIME mapping and safety rules,
 * and the stable Phase 8 error code factories.
 *
 * @author kongweiguang
 */
class AttachmentContentTest {
    private static final String SECRET_PAYLOAD = "c2VjcmV0LWF0dGFjaG1lbnQtYnl0ZXM=";

    /** Verifies ImageContent participates in the attachment union and never leaks its payload. */
    @Test
    void imageContentIsAttachmentAndRedactsPayload() {
        ImageContent image = new ImageContent(SECRET_PAYLOAD, "image/png");

        assertInstanceOf(AttachmentContent.class, image);
        assertInstanceOf(ContentBlock.class, image);
        assertEquals(SECRET_PAYLOAD, image.base64Data());
        assertEquals("image/png", image.mimeType());
        assertEquals(MediaModality.IMAGE, image.modality());
        assertFalse(image.toString().contains(SECRET_PAYLOAD));
        assertTrue(image.toString().contains("<redacted>"));
        assertTrue(image.toString().contains("image/png"));

        assertThrows(NullPointerException.class, () -> new ImageContent(null, "image/png"));
        assertThrows(NullPointerException.class, () -> new ImageContent(SECRET_PAYLOAD, null));
    }

    /** Verifies every supported document MIME normalizes and maps to the expected modality. */
    @Test
    void documentContentMapsSupportedMimeTypesToModalities() {
        assertEquals(
                MediaModality.PDF,
                new DocumentContent(SECRET_PAYLOAD, "application/pdf", "report.pdf").modality());
        assertEquals(
                MediaModality.TEXT_DOCUMENT,
                new DocumentContent(SECRET_PAYLOAD, "text/plain", "notes.txt").modality());
        assertEquals(
                MediaModality.TEXT_DOCUMENT,
                new DocumentContent(SECRET_PAYLOAD, "text/markdown", "readme.md").modality());
        assertEquals(
                MediaModality.TEXT_DOCUMENT,
                new DocumentContent(SECRET_PAYLOAD, "text/csv", "rows.csv").modality());
        assertEquals(
                MediaModality.TEXT_DOCUMENT,
                new DocumentContent(SECRET_PAYLOAD, "application/json", "data.json").modality());

        DocumentContent normalized =
                new DocumentContent(SECRET_PAYLOAD, "  APPLICATION/PDF  ", "report.pdf");
        assertEquals("application/pdf", normalized.mimeType());
        assertEquals(MediaModality.PDF, normalized.modality());
        assertEquals("report.pdf", normalized.fileName());
        assertEquals(SECRET_PAYLOAD, normalized.base64Data());
        assertFalse(normalized.toString().contains(SECRET_PAYLOAD));
        assertTrue(normalized.toString().contains("<redacted>"));
        assertTrue(normalized.toString().contains("application/pdf"));
        assertTrue(normalized.toString().contains("report.pdf"));

        ImageContent image = new ImageContent(SECRET_PAYLOAD, "image/png");
        UserMessage message = new UserMessage(List.of(
                TextContent.of("Please inspect these files"),
                normalized,
                image));
        assertEquals(3, message.content().size());
        assertInstanceOf(AttachmentContent.class, message.content().get(1));
    }

    /** Verifies unsupported MIME types, blank payloads, and unsafe file names fail eagerly. */
    @Test
    void documentContentRejectsUnsupportedMimeAndUnsafeNames() {
        List<String> unsupportedMimes = List.of(
                "",
                "   ",
                "image/png",
                "text/html",
                "application/msword",
                "application/zip");
        for (String mimeType : unsupportedMimes) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> new DocumentContent(SECRET_PAYLOAD, mimeType, "report.pdf"));
            assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        }
        JaException nullMime = assertThrows(
                JaException.class,
                () -> new DocumentContent(SECRET_PAYLOAD, null, "report.pdf"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, nullMime.errorCode());

        List<String> blankPayloads = List.of("", "   ", "\t\n");
        for (String payload : blankPayloads) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> new DocumentContent(payload, "application/pdf", "report.pdf"));
            assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        }
        JaException nullPayload = assertThrows(
                JaException.class,
                () -> new DocumentContent(null, "application/pdf", "report.pdf"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, nullPayload.errorCode());

        List<String> invalidNames = List.of(
                "",
                "   ",
                ".",
                "..",
                "../secret.pdf",
                "dir/report.pdf",
                "dir\\report.pdf",
                "bad\nname.pdf",
                "bad\rname.pdf",
                "bad\u0000name.pdf",
                "bad\u007fname.pdf");
        for (String fileName : invalidNames) {
            JaException error = assertThrows(
                    JaException.class,
                    () -> new DocumentContent(SECRET_PAYLOAD, "application/pdf", fileName));
            assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
            assertFalse(error.getMessage().contains(SECRET_PAYLOAD));
        }
        JaException nullName = assertThrows(
                JaException.class,
                () -> new DocumentContent(SECRET_PAYLOAD, "application/pdf", null));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, nullName.errorCode());

        DocumentContent safe = new DocumentContent(
                SECRET_PAYLOAD, "text/plain", "report_2024-final.txt");
        assertEquals("report_2024-final.txt", safe.fileName());
        assertEquals("text/plain", safe.mimeType());
    }

    /** Verifies all seven Phase 8 error codes and their factory metadata stay stable. */
    @Test
    void exposesStableErrorCodesAndFactories() {
        assertEquals("A0415", JaErrorCode.UNSUPPORTED_MEDIA.code());
        assertEquals("A0702", JaErrorCode.ATTACHMENT_TOO_LARGE.code());
        assertEquals("A0701", JaErrorCode.INVALID_ATTACHMENT.code());
        assertEquals("C0210", JaErrorCode.OUTPUT_VALIDATION_FAILED.code());
        assertEquals("A0409", JaErrorCode.SUSPENSION_CONFLICT.code());
        assertEquals("A0410", JaErrorCode.SUSPENSION_EXPIRED.code());
        assertEquals("B0400", JaErrorCode.RUN_OUTCOME_UNKNOWN.code());
        assertEquals("A0101", JaErrorCode.DIAGNOSTIC_INVALID.code());
        assertEquals("A0403", JaErrorCode.EXECUTION_REJECTED.code());
        assertEquals("A0704", JaErrorCode.BUDGET_EXCEEDED.code());
        assertEquals("B0401", JaErrorCode.LOOP_DETECTED.code());
        assertEquals("C0101", JaErrorCode.TOOL_TIMEOUT.code());

        JaException unsupported = JaException.unsupportedMedia("modality not supported");
        assertError(unsupported, JaErrorCode.UNSUPPORTED_MEDIA, "A0415", 415, "modality not supported");
        JaException tooLarge = JaException.attachmentTooLarge("too large");
        assertError(tooLarge, JaErrorCode.ATTACHMENT_TOO_LARGE, "A0702", 413, "too large");
        JaException invalid = JaException.invalidAttachment("invalid");
        assertError(invalid, JaErrorCode.INVALID_ATTACHMENT, "A0701", 400, "invalid");

        RuntimeException invalidCause = new IllegalStateException("invalid root");
        JaException invalidWithCause = JaException.invalidAttachment("invalid with cause", invalidCause);
        assertError(invalidWithCause, JaErrorCode.INVALID_ATTACHMENT, "A0701", 400, "invalid with cause");
        assertSame(invalidCause, invalidWithCause.getCause());

        JaException validation = JaException.outputValidationFailed("validation");
        assertError(validation, JaErrorCode.OUTPUT_VALIDATION_FAILED, "C0210", 422, "validation");

        RuntimeException validationCause = new IllegalArgumentException("validation root");
        JaException validationWithCause =
                JaException.outputValidationFailed("validation with cause", validationCause);
        assertError(
                validationWithCause,
                JaErrorCode.OUTPUT_VALIDATION_FAILED,
                "C0210",
                422,
                "validation with cause");
        assertSame(validationCause, validationWithCause.getCause());

        JaException conflict = JaException.suspensionConflict("conflict");
        assertError(conflict, JaErrorCode.SUSPENSION_CONFLICT, "A0409", 409, "conflict");
        JaException expired = JaException.suspensionExpired("expired");
        assertError(expired, JaErrorCode.SUSPENSION_EXPIRED, "A0410", 410, "expired");
        JaException unknown = JaException.runOutcomeUnknown("outcome unknown");
        assertError(unknown, JaErrorCode.RUN_OUTCOME_UNKNOWN, "B0400", 409, "outcome unknown");
        JaException diagnostic = JaException.diagnosticInvalid("bad diagnostic");
        assertError(diagnostic, JaErrorCode.DIAGNOSTIC_INVALID, "A0101", 400, "bad diagnostic");
        JaException rejected = JaException.executionRejected("policy rejected");
        assertError(rejected, JaErrorCode.EXECUTION_REJECTED, "A0403", 403, "policy rejected");
        JaException budget = JaException.budgetExceeded("budget exceeded");
        assertEquals(JaErrorCode.BUDGET_EXCEEDED, budget.errorCode());
        assertEquals("A0704", budget.code());
        assertFalse(budget.retryable());
        JaException loop = JaException.loopDetected("loop detected");
        assertEquals(JaErrorCode.LOOP_DETECTED, loop.errorCode());
        assertEquals("B0401", loop.code());
        assertFalse(loop.retryable());
        JaException toolTimeout = JaException.toolTimeout("tool timed out");
        assertEquals(JaErrorCode.TOOL_TIMEOUT, toolTimeout.errorCode());
        assertEquals("C0101", toolTimeout.code());
        assertFalse(toolTimeout.retryable());
    }

    /** Asserts code, HTTP status, non-retryability, and safe message for one factory result. */
    private static void assertError(
            JaException error,
            JaErrorCode expectedCode,
            String expectedExternalCode,
            int expectedHttpStatus,
            String expectedMessage) {
        assertEquals(expectedCode, error.errorCode());
        assertEquals(expectedCode, error.getErrorCode());
        assertEquals(expectedExternalCode, error.code());
        assertEquals(expectedHttpStatus, error.httpStatus().intValue());
        assertFalse(error.retryable());
        assertFalse(error.isRetryable());
        assertEquals(expectedMessage, error.getMessage());
    }
}
