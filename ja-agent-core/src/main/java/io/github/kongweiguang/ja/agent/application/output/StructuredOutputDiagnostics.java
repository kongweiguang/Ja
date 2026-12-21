/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import java.util.ArrayList;
import java.util.List;

/**
 * Formats bounded, sanitized structured-output correction diagnostics for model feedback.
 *
 * <p>Correction prompts are part of temporary request context only. They carry at most eight
 * violations, each message is redacted and truncated, and no stack traces, raw candidate JSON, or
 * sensitive field values are ever included.
 *
 * @author kongweiguang
 */
public final class StructuredOutputDiagnostics {
    /** Stable error marker included in every correction payload. */
    public static final String OUTPUT_SCHEMA_VIOLATION = "OUTPUT_SCHEMA_VIOLATION";
    /** Maximum number of violations forwarded back to the model. */
    public static final int MAX_VIOLATIONS = 8;
    /** Maximum length of each violation message in model-facing diagnostics. */
    public static final int MAX_MESSAGE_LENGTH = 256;
    private static final int MAX_PATH_LENGTH = 256;
    private static final int MAX_CODE_LENGTH = 64;
    private static final String DEFAULT_PATH = "/";
    private static final String DEFAULT_CODE = "schema";
    private static final String DEFAULT_MESSAGE = "Value does not satisfy the output contract.";

    /** Prevents instantiation of this stateless utility. */
    private StructuredOutputDiagnostics() {
    }

    /**
     * Redacts, bounds, and caps violations before they leave the framework as model-facing diagnostics.
     *
     * @param violations candidate violations, possibly null
     * @return immutable list of at most {@value #MAX_VIOLATIONS} sanitized violations
     */
    public static List<OutputViolation> sanitizeViolations(List<OutputViolation> violations) {
        if (violations == null || violations.isEmpty()) {
            return List.of();
        }
        List<OutputViolation> bounded = new ArrayList<>(Math.min(violations.size(), MAX_VIOLATIONS));
        for (int index = 0; index < violations.size() && bounded.size() < MAX_VIOLATIONS; index++) {
            OutputViolation violation = violations.get(index);
            if (violation == null) {
                continue;
            }
            String path = sanitizePath(violation.path());
            String code = sanitizeCode(violation.code());
            String message = SensitiveDataSanitizer.sanitizeDiagnostic(
                    violation.message(), MAX_MESSAGE_LENGTH);
            if (message == null || message.isBlank()) {
                message = DEFAULT_MESSAGE;
            }
            bounded.add(new OutputViolation(path, code, message));
        }
        return List.copyOf(bounded);
    }

    /**
     * Builds the bounded JSON correction payload described by the blueprint, ordering fields as
     * {@code error}, then {@code violations} entries with {@code path}, {@code code}, and {@code message}.
     *
     * @param violations prior validation failures, possibly null
     * @return compact safe JSON correction payload
     */
    public static String formatCorrectionPrompt(List<OutputViolation> violations) {
        List<OutputViolation> bounded = sanitizeViolations(violations);
        StringBuilder payload = new StringBuilder();
        payload.append("{\"error\":\"")
                .append(OUTPUT_SCHEMA_VIOLATION)
                .append("\",\"violations\":[");
        for (int index = 0; index < bounded.size(); index++) {
            if (index > 0) {
                payload.append(',');
            }
            OutputViolation violation = bounded.get(index);
            payload.append("{\"path\":")
                    .append(StructuredOutputJson.quote(violation.path()))
                    .append(",\"code\":")
                    .append(StructuredOutputJson.quote(violation.code()))
                    .append(",\"message\":")
                    .append(StructuredOutputJson.quote(violation.message()))
                    .append('}');
        }
        payload.append("]}");
        return payload.toString();
    }

    /** Normalizes and bounds a violation path so control characters cannot break single-line logs. */
    private static String sanitizePath(String value) {
        if (value == null) {
            return DEFAULT_PATH;
        }
        String cleaned = value.replaceAll("[\\p{Cntrl}]", " ").strip();
        if (cleaned.isEmpty()) {
            return DEFAULT_PATH;
        }
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(cleaned, MAX_PATH_LENGTH);
        return sanitized == null || sanitized.isBlank() ? DEFAULT_PATH : sanitized;
    }

    /** Normalizes and bounds a violation code, keeping it a stable non-blank label. */
    private static String sanitizeCode(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_CODE;
        }
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(
                value.replaceAll("[\\p{Cntrl}]", " ").strip(), MAX_CODE_LENGTH);
        return sanitized == null || sanitized.isBlank() ? DEFAULT_CODE : sanitized;
    }
}
