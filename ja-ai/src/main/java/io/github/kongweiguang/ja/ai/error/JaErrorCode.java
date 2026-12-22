/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.error;

/**
 * Stable five-character error codes grouped by client, system, and third-party failure origin.
 *
 * @author kongweiguang
 */
public enum JaErrorCode {
    INVALID_ARGUMENT("A0100"),
    DIAGNOSTIC_INVALID("A0101"),
    UNAUTHORIZED("A0401"),
    EXECUTION_REJECTED("A0403"),
    RATE_LIMITED("A0429"),
    CLIENT_ERROR("A0400"),
    INTERNAL_ERROR("B0001"),
    CANCELLED("B0100"),
    SLOW_SUBSCRIBER("B0200"),
    PROVIDER_NOT_FOUND("B0300"),
    PROVIDER_ERROR("C0001"),
    NETWORK_TIMEOUT("C0100"),
    TOOL_TIMEOUT("C0101"),
    PROTOCOL_ERROR("C0200"),
    UNSUPPORTED_MEDIA("A0415"),
    ATTACHMENT_TOO_LARGE("A0702"),
    INVALID_ATTACHMENT("A0701"),
    CONTEXT_BUDGET_EXCEEDED("A0703"),
    BUDGET_EXCEEDED("A0704"),
    OUTPUT_VALIDATION_FAILED("C0210"),
    UNSUPPORTED_RESPONSE_FORMAT("C0211"),
    CONTEXT_LENGTH_EXCEEDED("C0212"),
    REQUEST_TOO_LARGE("A0413"),
    SUSPENSION_CONFLICT("A0409"),
    SUSPENSION_EXPIRED("A0410"),
    RUN_OUTCOME_UNKNOWN("B0400"),
    LOOP_DETECTED("B0401"),
    RUN_ADMISSION_OUTCOME_UNKNOWN("C0409");

    private final String code;

    /** Keeps the wire value independent from the Java enum name. */
    JaErrorCode(String code) {
        this.code = code;
    }

    /**
     * Returns the stable external code rather than the mutable implementation name.
     *
     * @return five-character error code
     */
    public String code() {
        return code;
    }

    /**
     * Returns the stable external code using JavaBean style for framework interoperation.
     *
     * @return five-character error code
     */
    public String getCode() {
        return code;
    }
}
