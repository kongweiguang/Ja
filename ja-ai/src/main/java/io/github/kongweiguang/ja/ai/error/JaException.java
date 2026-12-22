/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.error;

import java.time.Duration;
import java.util.Objects;

/**
 * Provider-neutral failure carrying retry and HTTP metadata without leaking transport types.
 *
 * @author kongweiguang
 */
public class JaException extends RuntimeException {
    private final JaErrorCode errorCode;
    private final boolean retryable;
    private final Integer httpStatus;
    private final Duration retryAfter;

    /**
     * Creates a fully described failure; nullable HTTP metadata represents an unavailable response.
     *
     * @param errorCode stable error category
     * @param retryable whether an attempt without visible output may be repeated
     * @param httpStatus upstream HTTP status, if any
     * @param retryAfter server-requested delay, if any
     * @param message safe diagnostic message
     * @param cause original failure, if any
     */
    public JaException(
            JaErrorCode errorCode,
            boolean retryable,
            Integer httpStatus,
            Duration retryAfter,
            String message,
            Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        this.retryable = retryable;
        this.httpStatus = httpStatus;
        this.retryAfter = retryAfter;
    }

    /**
     * Creates a failure with all metadata explicit.
     *
     * @return new immutable exception
     */
    public static JaException of(
            JaErrorCode code,
            boolean retryable,
            Integer httpStatus,
            Duration retryAfter,
            String message,
            Throwable cause) {
        return new JaException(code, retryable, httpStatus, retryAfter, message, cause);
    }

    /** Creates an invalid client input failure. */
    public static JaException invalidArgument(String message) {
        return new JaException(JaErrorCode.INVALID_ARGUMENT, false, null, null, message, null);
    }

    /** Creates an authentication failure which must not be retried automatically. */
    public static JaException unauthorized(String message) {
        return new JaException(JaErrorCode.UNAUTHORIZED, false, 401, null, message, null);
    }

    /** Creates an authentication failure with an upstream status and cause. */
    public static JaException unauthorized(String message, Integer status, Throwable cause) {
        return new JaException(JaErrorCode.UNAUTHORIZED, false, status, null, message, cause);
    }

    /** Creates a rate-limit failure and preserves the server's retry hint. */
    public static JaException rateLimited(String message, Integer status, Duration retryAfter) {
        return new JaException(JaErrorCode.RATE_LIMITED, true, status, retryAfter, message, null);
    }

    /** Creates a non-retryable client response failure. */
    public static JaException clientError(String message, Integer status) {
        return new JaException(JaErrorCode.CLIENT_ERROR, false, status, null, message, null);
    }

    /** Creates an internal implementation failure. */
    public static JaException internalError(String message, Throwable cause) {
        return new JaException(JaErrorCode.INTERNAL_ERROR, false, null, null, message, cause);
    }

    /** Creates a cancellation failure using the supplied reason as its safe message. */
    public static JaException cancelled(String reason) {
        return new JaException(JaErrorCode.CANCELLED, false, null, null, reason, null);
    }

    /** Creates a cancellation failure while retaining the transport cause. */
    public static JaException cancelled(String reason, Throwable cause) {
        return new JaException(JaErrorCode.CANCELLED, false, null, null, reason, cause);
    }

    /** Creates a slow-consumer failure. */
    public static JaException slowSubscriber(String message) {
        return new JaException(JaErrorCode.SLOW_SUBSCRIBER, false, null, null, message, null);
    }

    /** Creates a missing provider route failure. */
    public static JaException providerNotFound(String api) {
        return new JaException(
                JaErrorCode.PROVIDER_NOT_FOUND,
                false,
                null,
                null,
                "No model provider registered for api: " + api,
                null);
    }

    /** Creates an upstream failure with an explicit retry decision. */
    public static JaException providerError(
            String message, boolean retryable, Integer status, Throwable cause) {
        return new JaException(JaErrorCode.PROVIDER_ERROR, retryable, status, null, message, cause);
    }

    /** Creates a network timeout failure which is retryable only before visible output. */
    public static JaException networkTimeout(String message, Throwable cause) {
        return new JaException(JaErrorCode.NETWORK_TIMEOUT, true, null, null, message, cause);
    }

    /** Creates a malformed upstream payload failure. */
    public static JaException protocolError(String message) {
        return new JaException(JaErrorCode.PROTOCOL_ERROR, false, null, null, message, null);
    }

    /** Creates a malformed upstream payload failure and retains its parser cause. */
    public static JaException protocolError(String message, Throwable cause) {
        return new JaException(JaErrorCode.PROTOCOL_ERROR, false, null, null, message, cause);
    }

    /**
     * Creates an unsupported-media failure; callers must keep the message free of attachment data
     * while still describing the safe modality, MIME type, and model capability boundary.
     */
    public static JaException unsupportedMedia(String message) {
        return new JaException(JaErrorCode.UNSUPPORTED_MEDIA, false, 415, null, message, null);
    }

    /** Creates an attachment size-budget failure mapped to HTTP 413. */
    public static JaException attachmentTooLarge(String message) {
        return new JaException(JaErrorCode.ATTACHMENT_TOO_LARGE, false, 413, null, message, null);
    }

    /** Creates a malformed or unsupported attachment failure mapped to HTTP 400. */
    public static JaException invalidAttachment(String message) {
        return new JaException(JaErrorCode.INVALID_ATTACHMENT, false, 400, null, message, null);
    }

    /** Creates a malformed attachment failure while retaining the parser or reader cause. */
    public static JaException invalidAttachment(String message, Throwable cause) {
        return new JaException(JaErrorCode.INVALID_ATTACHMENT, false, 400, null, message, cause);
    }

    /** Creates a structured-output contract failure mapped to HTTP 422. */
    public static JaException outputValidationFailed(String message) {
        return new JaException(JaErrorCode.OUTPUT_VALIDATION_FAILED, false, 422, null, message, null);
    }

    /** Creates a structured-output validation failure while retaining the validator cause. */
    public static JaException outputValidationFailed(String message, Throwable cause) {
        return new JaException(JaErrorCode.OUTPUT_VALIDATION_FAILED, false, 422, null, message, cause);
    }

    /**
     * Creates an explicit unsupported structured-response-format failure for an upstream rejection.
     *
     * <p>The default 400 status reflects a provider refusing the requested response format before
     * accepting the request; callers preserving an upstream status use the overload below.
     */
    public static JaException unsupportedResponseFormat(String message) {
        return unsupportedResponseFormat(400, message);
    }

    /** Creates an unsupported response-format failure while retaining the upstream HTTP status. */
    public static JaException unsupportedResponseFormat(int status, String message) {
        return new JaException(
                JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT, false, status, null, message, null);
    }

    /**
     * Creates a non-retryable upstream context-window overflow failure.
     *
     * <p>Resending an identical prompt cannot recover from an overflow, so callers must compact or
     * truncate history rather than handing this failure to generic retry backoff.
     */
    public static JaException contextLengthExceeded(
            String message, Integer httpStatus, Throwable cause) {
        return new JaException(
                JaErrorCode.CONTEXT_LENGTH_EXCEEDED, false, httpStatus, null, message, cause);
    }

    /**
     * Creates a non-retryable upstream request-size failure, typically mapped from HTTP 413.
     *
     * <p>Kept distinct from {@link #contextLengthExceeded(String, Integer, Throwable)} because a
     * transport or gateway body-size rejection may stem from attachments rather than token count.
     */
    public static JaException requestTooLarge(
            String message, Integer httpStatus, Throwable cause) {
        return new JaException(
                JaErrorCode.REQUEST_TOO_LARGE, false, httpStatus, null, message, cause);
    }

    /**
     * Creates a non-retryable local context-budget failure before an upstream request is sent.
     */
    public static JaException contextBudgetExceeded(String message) {
        return new JaException(
                JaErrorCode.CONTEXT_BUDGET_EXCEEDED, false, null, null, message, null);
    }

    /** Creates an invalid diagnostic input failure mapped to HTTP 400. */
    public static JaException diagnosticInvalid(String message) {
        return new JaException(JaErrorCode.DIAGNOSTIC_INVALID, false, 400, null, message, null);
    }

    /** Creates an execution-policy rejection failure mapped to HTTP 403. */
    public static JaException executionRejected(String message) {
        return new JaException(JaErrorCode.EXECUTION_REJECTED, false, 403, null, message, null);
    }

    /** Creates a non-retryable local budget failure covering run token, cost, or step limits. */
    public static JaException budgetExceeded(String message) {
        return new JaException(JaErrorCode.BUDGET_EXCEEDED, false, null, null, message, null);
    }

    /** Creates a non-retryable loop-detection failure when repeated calls stop making progress. */
    public static JaException loopDetected(String message) {
        return new JaException(JaErrorCode.LOOP_DETECTED, false, null, null, message, null);
    }

    /** Creates a non-retryable tool execution timeout failure. */
    public static JaException toolTimeout(String message) {
        return toolTimeout(message, null);
    }

    /** Creates a non-retryable tool execution timeout failure while retaining its cause. */
    public static JaException toolTimeout(String message, Throwable cause) {
        return new JaException(JaErrorCode.TOOL_TIMEOUT, false, null, null, message, cause);
    }

    /** Creates a suspension state conflict failure mapped to HTTP 409. */
    public static JaException suspensionConflict(String message) {
        return new JaException(JaErrorCode.SUSPENSION_CONFLICT, false, 409, null, message, null);
    }

    /** Creates an expired suspension failure mapped to HTTP 410. */
    public static JaException suspensionExpired(String message) {
        return new JaException(JaErrorCode.SUSPENSION_EXPIRED, false, 410, null, message, null);
    }

    /** Creates an ambiguous run-outcome failure mapped to HTTP 409 and never retried automatically. */
    public static JaException runOutcomeUnknown(String message) {
        return new JaException(JaErrorCode.RUN_OUTCOME_UNKNOWN, false, 409, null, message, null);
    }

    /**
     * Creates an ambiguous run-admission failure mapped to HTTP 409 and never retried automatically.
     *
     * <p>Indicates that the startup transaction outcome is unknown; callers must reconcile by
     * {@code operationKey} instead of retrying with a new key.
     */
    public static JaException runAdmissionOutcomeUnknown(String message) {
        return runAdmissionOutcomeUnknown(message, null);
    }

    /** Creates an ambiguous run-admission failure while retaining the underlying cause. */
    public static JaException runAdmissionOutcomeUnknown(String message, Throwable cause) {
        return new JaException(
                JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN, false, 409, null, message, cause);
    }

    /** Returns the structured error category. */
    public JaErrorCode errorCode() {
        return errorCode;
    }

    /** Returns the structured error category using JavaBean style. */
    public JaErrorCode getErrorCode() {
        return errorCode;
    }

    /** Returns the five-character external code. */
    public String code() {
        return errorCode.code();
    }

    /** Returns whether retry policy may consider another attempt. */
    public boolean retryable() {
        return retryable;
    }

    /** Returns whether retry policy may consider another attempt using JavaBean style. */
    public boolean isRetryable() {
        return retryable;
    }

    /** Returns the upstream HTTP status, or {@code null} when no response was received. */
    public Integer httpStatus() {
        return httpStatus;
    }

    /** Returns the upstream HTTP status using JavaBean style. */
    public Integer getHttpStatus() {
        return httpStatus;
    }

    /** Returns the server-requested retry delay, or {@code null} when absent. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** Returns the server-requested retry delay using JavaBean style. */
    public Duration getRetryAfter() {
        return retryAfter;
    }
}
