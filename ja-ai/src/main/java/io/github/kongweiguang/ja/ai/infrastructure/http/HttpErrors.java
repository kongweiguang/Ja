/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.http;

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

/**
 * Central HTTP status, timeout, cancellation, and Retry-After classification.
 *
 * @author kongweiguang
 */
final class HttpErrors {
    private static final int MAX_ERROR_BODY_CHARS = 256;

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
        if (status == 429) {
            return JaException.rateLimited(
                    message, status, parseRetryAfter(response.header("Retry-After"), Instant.now()));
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
