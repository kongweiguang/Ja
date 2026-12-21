/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;

/**
 * Safe structured-output parse or decode failure carrying only a bounded diagnostic and stable code.
 *
 * <p>Jackson parser and mapping exceptions can include raw model output or field values in their
 * messages. This exception intentionally never exposes the original upstream message so strategies
 * can convert failures into bounded {@code OutputViolation} records without leaking candidate JSON.
 *
 * @author kongweiguang
 */
public final class StructuredOutputParseException extends JaException {
    private static final long serialVersionUID = 1L;
    private static final int MAX_CODE_LENGTH = 64;
    private static final int MAX_PATH_LENGTH = 256;
    private static final int MAX_MESSAGE_LENGTH = 256;
    private static final String DEFAULT_CODE = "invalid_json";
    private static final String DEFAULT_MESSAGE = "Structured output JSON is invalid.";

    private final String violationCode;
    private final String path;

    /** Creates a sanitized failure with an explicit violation code and JSON path. */
    private StructuredOutputParseException(String violationCode, String path, String message) {
        super(
                JaErrorCode.OUTPUT_VALIDATION_FAILED,
                false,
                422,
                null,
                sanitizeMessage(message),
                null);
        this.violationCode = sanitizeCode(violationCode);
        this.path = sanitizePath(path);
    }

    /**
     * Creates a safe parse failure without retaining any raw JSON text or parser exception cause.
     *
     * @param violationCode stable diagnostic code
     * @param path JSON path of the offending value
     * @param message bounded safe message
     * @return structured parse failure
     */
    public static StructuredOutputParseException of(String violationCode, String path, String message) {
        return new StructuredOutputParseException(violationCode, path, message);
    }

    /** Returns the stable violation code suitable for correction diagnostics. */
    public String violationCode() {
        return violationCode;
    }

    /** Returns the sanitized JSON path of the offending value. */
    public String path() {
        return path;
    }

    /** Bounds the violation code so diagnostics never reflect unbounded upstream text. */
    private static String sanitizeCode(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_CODE;
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(value.strip(), MAX_CODE_LENGTH);
    }

    /** Removes control characters and bounds the path while preserving the root marker. */
    private static String sanitizePath(String value) {
        if (value == null) {
            return "/";
        }
        String cleaned = value.replaceAll("[\\p{Cntrl}]", " ").strip();
        if (cleaned.isEmpty()) {
            return "/";
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(cleaned, MAX_PATH_LENGTH);
    }

    /** Sanitizes and bounds the message, guaranteeing a non-blank safe fallback. */
    private static String sanitizeMessage(String message) {
        if (message == null || message.isBlank()) {
            return DEFAULT_MESSAGE;
        }
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(message.strip(), MAX_MESSAGE_LENGTH);
        return sanitized == null || sanitized.isBlank() ? DEFAULT_MESSAGE : sanitized;
    }
}
