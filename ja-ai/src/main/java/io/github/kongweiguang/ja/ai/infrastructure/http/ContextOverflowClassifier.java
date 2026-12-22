/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.http;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Classifies upstream context-window overflow and request-too-large failures across HTTP and SSE
 * error paths without duplicating provider heuristics.
 *
 * <p>Throttling, rate-limit, and quota signals are excluded first so messages such as Bedrock's
 * {@code "ThrottlingException: Too many tokens"} are never misrouted as non-retryable overflows.
 *
 * @author kongweiguang
 */
public final class ContextOverflowClassifier {
    private static final List<String> THROTTLING_MARKERS = List.of(
            "rate limit",
            "rate_limit",
            "too many requests",
            "throttling",
            "quota",
            "tokens per min",
            "tokens_per_min");
    private static final Pattern TPM_WORD = Pattern.compile("\\btpm\\b");

    private static final List<String> OVERFLOW_MESSAGES = List.of(
            "prompt is too long",
            "maximum context length",
            "context_length_exceeded",
            "exceeds the context window",
            "exceeds the maximum number of tokens",
            "input is too long",
            "context window exceeded",
            "token limit exceeded",
            "input token count exceeds",
            "too many tokens");

    /** Prevents instantiation of this stateless classifier. */
    private ContextOverflowClassifier() {
    }

    /**
     * Classifies an upstream error into {@code CONTEXT_LENGTH_EXCEEDED} or
     * {@code REQUEST_TOO_LARGE} when conservative evidence is present.
     *
     * @param httpStatus upstream HTTP status, or {@code null} for in-band SSE error events
     * @param errorCode structured provider error code, if any
     * @param errorType structured provider error type, if any
     * @param message upstream error message, if any
     * @param cause original failure to retain, if any
     * @return non-retryable classified exception, or empty for unrelated/throttling failures
     */
    public static Optional<JaException> classify(
            Integer httpStatus,
            String errorCode,
            String errorType,
            String message,
            Throwable cause) {
        if (httpStatus != null && (httpStatus == 401 || httpStatus == 403 || httpStatus == 429)) {
            return Optional.empty();
        }
        String normalizedCode = normalize(errorCode);
        String normalizedType = normalize(errorType);
        String normalizedMessage = normalize(message);

        if (isThrottlingOrQuota(normalizedCode)
                || isThrottlingOrQuota(normalizedType)
                || isThrottlingOrQuota(normalizedMessage)) {
            return Optional.empty();
        }

        String safeMessage = message == null || message.isBlank() ? null : message;
        if (matchesCodeOrType(normalizedCode, normalizedType, "context_length_exceeded")
                || matchesCodeOrType(normalizedCode, normalizedType, "context_window_exceeded")) {
            return Optional.of(contextLengthExceeded(safeMessage, httpStatus, cause));
        }
        if (matchesCodeOrType(normalizedCode, normalizedType, "max_tokens_exceeded")
                && containsAny(normalizedMessage, "prompt", "input", "context")) {
            return Optional.of(contextLengthExceeded(safeMessage, httpStatus, cause));
        }
        if (matchesCodeOrType(normalizedCode, normalizedType, "string_above_max_length")
                && containsAny(normalizedMessage, "messages", "prompt", "input")) {
            return Optional.of(contextLengthExceeded(safeMessage, httpStatus, cause));
        }
        if (matchesCodeOrType(normalizedCode, normalizedType, "request_too_large")) {
            if (containsAny(normalizedMessage, "prompt", "input", "context", "token")) {
                return Optional.of(contextLengthExceeded(safeMessage, httpStatus, cause));
            }
            return Optional.of(requestTooLarge(safeMessage, httpStatus, cause));
        }
        if (containsAny(normalizedMessage, OVERFLOW_MESSAGES)) {
            return Optional.of(contextLengthExceeded(safeMessage, httpStatus, cause));
        }
        if (Integer.valueOf(413).equals(httpStatus)) {
            if (containsAny(normalizedMessage, "prompt", "context", "token")) {
                return Optional.of(contextLengthExceeded(safeMessage, httpStatus, cause));
            }
            return Optional.of(requestTooLarge(safeMessage, httpStatus, cause));
        }
        return Optional.empty();
    }

    /** Creates a context-length failure with a default message when upstream omitted one. */
    private static JaException contextLengthExceeded(
            String message, Integer httpStatus, Throwable cause) {
        return JaException.contextLengthExceeded(
                message != null ? message : "Context length exceeded", httpStatus, cause);
    }

    /** Creates a request-too-large failure with a default message when upstream omitted one. */
    private static JaException requestTooLarge(
            String message, Integer httpStatus, Throwable cause) {
        return JaException.requestTooLarge(
                message != null ? message : "Request too large", httpStatus, cause);
    }

    /** Returns whether a normalized field carries throttling, rate-limit, or quota evidence. */
    private static boolean isThrottlingOrQuota(String value) {
        if (value.isEmpty()) {
            return false;
        }
        return containsAny(value, THROTTLING_MARKERS) || TPM_WORD.matcher(value).find();
    }

    /** Matches an exact structured code or type after normalization. */
    private static boolean matchesCodeOrType(String code, String type, String expected) {
        return expected.equals(code) || expected.equals(type);
    }

    /** Normalizes nullable metadata for case-insensitive matching. */
    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    /** Returns whether the sample contains any marker in the supplied list. */
    private static boolean containsAny(String sample, List<String> markers) {
        if (sample.isEmpty()) {
            return false;
        }
        for (String marker : markers) {
            if (sample.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** Returns whether the sample contains any of the supplied literal markers. */
    private static boolean containsAny(String sample, String... markers) {
        if (sample.isEmpty()) {
            return false;
        }
        for (String marker : markers) {
            if (sample.contains(marker)) {
                return true;
            }
        }
        return false;
    }
}
