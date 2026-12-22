/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.http;

import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Central HTTP status, timeout, cancellation, and Retry-After classification.
 *
 * @author kongweiguang
 */
final class HttpErrors {
    private static final int MAX_ERROR_BODY_CHARS = 256;
    private static final int MAX_FORMAT_ERROR_SCAN_CHARS = 4_096;
    private static final int MAX_STRUCTURED_ERROR_BODY_CHARS = 65_536;
    private static final List<String> RESPONSE_FORMAT_FEATURES = List.of(
            "response_format",
            "response format",
            "json_schema",
            "json schema",
            "output_config",
            "text.format",
            "text format",
            "structured output",
            "structured_output");
    /**
     * Top-level provider parameter roots for native structured output. Only exact paths below
     * these roots qualify; arbitrary nested schema property names must never be treated as the
     * provider's structured-output parameter.
     */
    private static final List<String> RESPONSE_FORMAT_PARAMETER_ROOTS = List.of(
            "response_format",
            "json_schema",
            "output_config",
            "text.format");
    private static final List<String> RESPONSE_FORMAT_PARAMETER_EXACT = List.of(
            "structured_output",
            "structured_outputs");
    private static final ObjectMapper ERROR_BODY_MAPPER = createErrorBodyMapper();
    private static final List<String> RESPONSE_FORMAT_REJECTIONS = List.of(
            "not supported",
            "unsupported",
            "does not support",
            "doesn't support",
            "not available",
            "not permitted",
            "not allowed",
            "does not allow",
            "unknown parameter",
            "unknown field",
            "unrecognized",
            "not implemented",
            "invalid schema",
            "schema is invalid",
            "schema is not valid",
            "cannot be used",
            "cannot be set",
            "not accepted",
            "extra_forbidden");

    /** Prevents instantiation of this static mapper. */
    private HttpErrors() {
    }

    /** Maps a non-successful response to the module's stable error model. */
    static JaException fromResponse(HttpResponseSpec response) {
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            // Authentication failures never echo the upstream body because gateways may reflect
            // rejected credentials or internal policy details in the response payload.
            return JaException.unauthorized(
                    "HTTP " + status + " authentication failed", status, null);
        }
        String message = describe(response);
        StructuredError structured = parseStructuredError(response.body());
        if (indicatesUnsupportedResponseFormat(status, structured)) {
            return JaException.unsupportedResponseFormat(status, message);
        }
        if (status == 429) {
            return JaException.rateLimited(
                    message, status, parseRetryAfter(response.header("Retry-After"), Instant.now()));
        }
        Optional<JaException> overflow = ContextOverflowClassifier.classify(
                status,
                structured == null ? null : structured.code(),
                structured == null ? null : structured.type(),
                structured == null ? null : structured.message(),
                null);
        if (overflow.isPresent()) {
            JaException classified = overflow.get();
            String diagnostic = formatDiagnostic(status, structured, message);
            return JaException.of(classified.errorCode(), false, status, null, diagnostic, null);
        }
        if (status == 408 || status >= 500 && status <= 599) {
            return JaException.providerError(message, true, status, null);
        }
        if (status >= 400 && status <= 499) {
            return JaException.clientError(message, status);
        }
        return JaException.providerError(message, false, status, null);
    }

    /** Maps I/O failures while giving explicit caller cancellation highest priority. */
    static JaException fromIo(Throwable error, CancellationToken cancellation) {
        if (cancellation.isCancelled()) {
            String reason = cancellation.reason();
            return JaException.cancelled(
                    reason == null || reason.isBlank() ? "Cancelled" : reason, error);
        }
        if (error instanceof SocketTimeoutException) {
            return JaException.networkTimeout(
                    "HTTP request timed out: " + describeIo(error), error);
        }
        if (error instanceof InterruptedIOException) {
            return JaException.networkTimeout(
                    "HTTP stream was interrupted: " + describeIo(error), error);
        }
        if (error instanceof IOException) {
            return JaException.providerError(
                    "HTTP transport failed: " + describeIo(error), true, null, error);
        }
        return JaException.internalError("Unexpected HTTP transport failure", error);
    }

    /** Redacts and bounds external I/O exception text before it enters a safe diagnostic message. */
    private static String describeIo(Throwable error) {
        String detail = SensitiveDataSanitizer.sanitizeDiagnostic(error.getMessage(), MAX_ERROR_BODY_CHARS);
        return detail == null || detail.isBlank() ? error.getClass().getSimpleName() : detail;
    }

    /**
     * Parses delta seconds or an RFC-1123 HTTP date; invalid and negative values are ignored.
     *
     * @return non-negative delay, or null when the header is absent or invalid
     */
    static Duration parseRetryAfter(String value, Instant now) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        try {
            long seconds = Long.parseLong(trimmed);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException ignored) {
            // HTTP-date is the other standard Retry-After representation.
        }
        try {
            Instant retryAt = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant();
            Duration delay = Duration.between(now, retryAt);
            return delay.isNegative() ? Duration.ZERO : delay;
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /**
     * Detects affirmative structured evidence that an HTTP 400/422 rejected the response format.
     *
     * <p>Provider error payloads are parsed with bounded Jackson constraints instead of two
     * independent substring searches. When {@code error.param} (or a top-level {@code param}) is
     * present it must name one of the structured-format fields; a rejection of another parameter
     * such as {@code tools[0].function} returns {@code false} even if the message mentions
     * {@code response_format}. Without a parameter path, the rejection must share a sentence or
     * clause with the structured-format feature so unrelated errors cannot be classified as C0211.
     */
    private static boolean indicatesUnsupportedResponseFormat(int status, StructuredError error) {
        if (status != 400 && status != 422 || error == null) {
            return false;
        }
        String param = error.param();
        if (param != null && !param.isBlank()) {
            return referencesStructuredFormatParameter(param);
        }
        String message = error.message();
        if (message == null || message.isBlank()) {
            return false;
        }
        return hasStructuredFormatRejectionClause(message);
    }

    /** Parses a bounded JSON error body, falling back to plain text only for non-JSON payloads. */
    private static StructuredError parseStructuredError(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String trimmed = body.strip();
        if (trimmed.length() > MAX_STRUCTURED_ERROR_BODY_CHARS) {
            return null;
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                JsonNode root = ERROR_BODY_MAPPER.readTree(trimmed);
                if (root == null || !root.isObject()) {
                    return null;
                }
                String errorCode = null;
                String errorType = null;
                String errorMessage = null;
                String errorParam = null;
                JsonNode errorNode = root.get("error");
                if (errorNode != null && errorNode.isObject()) {
                    errorCode = textField(errorNode, "code");
                    errorType = textField(errorNode, "type");
                    errorMessage = textField(errorNode, "message");
                    errorParam = textField(errorNode, "param");
                } else if (errorNode != null && errorNode.isTextual()) {
                    errorMessage = errorNode.textValue();
                }
                String code = nonBlankOrNull(errorCode);
                if (code == null) {
                    code = nonBlankOrNull(textField(root, "code"));
                }
                String type = nonBlankOrNull(errorType);
                if (type == null) {
                    type = nonBlankOrNull(textField(root, "type"));
                }
                String param = nonBlankOrNull(errorParam);
                if (param == null) {
                    param = nonBlankOrNull(textField(root, "param"));
                }
                String message = nonBlankOrNull(errorMessage);
                if (message == null) {
                    message = nonBlankOrNull(textField(root, "message"));
                }
                if (message == null) {
                    message = nonBlankOrNull(textField(root, "detail"));
                }
                return new StructuredError(code, type, param, message);
            } catch (JacksonException | RuntimeException ignored) {
                return null;
            }
        }
        String bounded = body.length() > MAX_FORMAT_ERROR_SCAN_CHARS
                ? body.substring(0, MAX_FORMAT_ERROR_SCAN_CHARS)
                : body;
        return new StructuredError(null, null, null, bounded);
    }

    /**
     * Returns whether a rejected parameter path names a recognized structured-output field.
     *
     * <p>Matching is anchored to trimmed, case-insensitive provider field paths. Substring
     * containment would misclassify user schema properties such as
     * {@code tools[0].function.parameters.properties.response_format} as the provider request
     * parameter and turn an ordinary schema validation error into the C0211 fallback signal.
     */
    private static boolean referencesStructuredFormatParameter(String param) {
        String path = param.trim().toLowerCase(Locale.ROOT);
        for (String root : RESPONSE_FORMAT_PARAMETER_ROOTS) {
            if (path.equals(root) || path.startsWith(root + ".")) {
                return true;
            }
        }
        return RESPONSE_FORMAT_PARAMETER_EXACT.contains(path);
    }

    /** Requires structured-format and rejection markers within the same sentence or clause. */
    private static boolean hasStructuredFormatRejectionClause(String message) {
        String normalized = message.toLowerCase(Locale.ROOT);
        for (String clause : splitClauses(normalized)) {
            if (containsAny(clause, RESPONSE_FORMAT_FEATURES)
                    && containsAny(clause, RESPONSE_FORMAT_REJECTIONS)) {
                return true;
            }
        }
        return false;
    }

    /** Splits provider messages on sentence boundaries without splitting dotted field names. */
    private static List<String> splitClauses(String message) {
        List<String> clauses = new ArrayList<>();
        int start = 0;
        for (int index = 0; index < message.length(); index++) {
            char current = message.charAt(index);
            boolean boundary = current == '\n'
                    || current == '\r'
                    || current == ';'
                    || current == '!'
                    || current == '?';
            if (current == '.'
                    && (index + 1 >= message.length()
                            || Character.isWhitespace(message.charAt(index + 1)))) {
                boundary = true;
            }
            if (boundary) {
                if (index > start) {
                    clauses.add(message.substring(start, index));
                }
                start = index + 1;
            }
        }
        if (start < message.length()) {
            clauses.add(message.substring(start));
        }
        return clauses;
    }

    /** Reads a textual JSON field without coercing non-string values. */
    private static String textField(JsonNode object, String field) {
        JsonNode value = object.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    /** Returns the value unless it is null or blank. */
    private static String nonBlankOrNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** Returns whether any normalized marker is present in the bounded error sample. */
    private static boolean containsAny(String sample, List<String> markers) {
        for (String marker : markers) {
            if (sample.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** Builds the bounded mapper used only for small provider error envelopes. */
    private static ObjectMapper createErrorBodyMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(32)
                .maxNumberLength(128)
                .maxStringLength(16_384)
                .build());
        return mapper;
    }

    /** Structured provider error fields relevant to format and context-overflow classification. */
    private record StructuredError(String code, String type, String param, String message) {
    }

    /**
     * Prefers the extracted structured message for classified errors so large JSON envelopes with
     * leading metadata do not truncate the actionable reason before {@link #MAX_ERROR_BODY_CHARS}.
     */
    private static String formatDiagnostic(int status, StructuredError structured, String fallback) {
        if (structured != null && structured.message() != null && !structured.message().isBlank()) {
            String bounded = SensitiveDataSanitizer.sanitizeDiagnostic(
                    structured.message(), MAX_ERROR_BODY_CHARS);
            return "HTTP " + status + ": " + bounded;
        }
        return fallback;
    }

    /** Builds a bounded, redacted diagnostic without dumping an unbounded upstream body. */
    private static String describe(HttpResponseSpec response) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            return "HTTP " + response.statusCode();
        }
        String bounded = SensitiveDataSanitizer.sanitizeDiagnostic(body, MAX_ERROR_BODY_CHARS);
        return "HTTP " + response.statusCode() + ": " + bounded;
    }
}
