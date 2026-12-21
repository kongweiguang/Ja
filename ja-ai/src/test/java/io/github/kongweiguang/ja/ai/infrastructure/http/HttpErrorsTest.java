/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.spi.HttpResponseSpec;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Verifies explicit unsupported-response-format classification stays distinct from generic client,
 * authentication, rate-limit, and protocol failures.
 *
 * @author kongweiguang
 */
class HttpErrorsTest {
    /** Verifies affirmative response-format rejection evidence maps to C0211 on 400 and 422. */
    @Test
    void classifiesExplicitUnsupportedResponseFormats() {
        assertUnsupportedFormat(
                400,
                "{\"error\":{\"message\":\"Invalid parameter: 'response_format' of type "
                        + "'json_schema' is not supported with this model.\"}}");
        assertUnsupportedFormat(422, "output_config.format: extra inputs are not permitted");
        assertUnsupportedFormat(400, "json_schema is not supported by this route");
        assertUnsupportedFormat(400, "Unsupported parameter: text.format");
        assertUnsupportedFormat(400, "Structured outputs are not supported for this model");
        assertUnsupportedFormat(
                400, "Invalid schema for response_format 'answer': unsupported schema subset");
    }

    /** Verifies unrelated 400/402/404/413/422 and other statuses never become C0211. */
    @Test
    void keepsGenericFailuresOutOfUnsupportedResponseFormatClassification() {
        assertCode(400, "bad request", JaErrorCode.CLIENT_ERROR);
        assertCode(400, "{\"error\":\"invalid model\"}", JaErrorCode.CLIENT_ERROR);
        assertCode(400, "response_format is required", JaErrorCode.CLIENT_ERROR);
        assertCode(402, "payment required", JaErrorCode.CLIENT_ERROR);
        assertCode(404, "not found", JaErrorCode.CLIENT_ERROR);
        assertCode(413, "payload too large", JaErrorCode.CLIENT_ERROR);
        assertCode(422, "unprocessable entity", JaErrorCode.CLIENT_ERROR);
        assertCode(401, "bad credential", JaErrorCode.UNAUTHORIZED);
        assertCode(403, "forbidden", JaErrorCode.UNAUTHORIZED);
        assertCode(429, "rate limited", JaErrorCode.RATE_LIMITED);
        assertCode(
                400,
                "{\"error\":{\"param\":\"tools[0].function\","
                        + "\"message\":\"Unsupported parameter for response_format mode\"}}",
                JaErrorCode.CLIENT_ERROR);
        assertCode(
                400,
                "{\"error\":{\"param\":\"tools[0].function.parameters.properties.response_format\","
                        + "\"message\":\"Invalid schema property\"}}",
                JaErrorCode.CLIENT_ERROR);
        assertCode(
                400,
                "{\"error\":{\"param\":\"messages[0].content\","
                        + "\"message\":\"response_format is not supported here\"}}",
                JaErrorCode.CLIENT_ERROR);
        assertCode(
                400,
                "{\"error\":{\"message\":\"Unsupported tool parameter. "
                        + "response_format was provided.\"}}",
                JaErrorCode.CLIENT_ERROR);
    }

    /** Verifies exact provider parameter roots match case-insensitively after trimming. */
    @Test
    void matchesOnlyExactStructuredOutputParameterPaths() {
        assertUnsupportedFormat(
                400,
                "{\"error\":{\"param\":\"  Response_Format.JSON_Schema  \","
                        + "\"message\":\"unsupported\"}}");
        assertUnsupportedFormat(
                400,
                "{\"error\":{\"param\":\"text.format.name\","
                        + "\"message\":\"unsupported\"}}");
        assertCode(
                400,
                "{\"error\":{\"param\":\"my_response_format\","
                        + "\"message\":\"unsupported\"}}",
                JaErrorCode.CLIENT_ERROR);
        assertCode(
                400,
                "{\"error\":{\"param\":\"structured_outputs.v2\","
                        + "\"message\":\"unsupported\"}}",
                JaErrorCode.CLIENT_ERROR);
    }

    /** Verifies structured parameter paths and Anthropic output_config errors map to C0211. */
    @Test
    void classifiesStructuredProviderErrorEnvelopes() {
        assertUnsupportedFormat(
                400,
                "{\"error\":{\"param\":\"response_format\","
                        + "\"message\":\"response_format type json_schema is not supported\"}}");
        assertUnsupportedFormat(
                400,
                "{\"error\":{\"type\":\"invalid_request_error\","
                        + "\"message\":\"output_config.format is not supported by this model\"}}");
    }

    /** Verifies the public error factories preserve C0211 and their HTTP metadata. */
    @Test
    void exposesUnsupportedResponseFormatFactories() {
        JaException defaultStatus = JaException.unsupportedResponseFormat("unsupported format");
        assertEquals(JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT, defaultStatus.errorCode());
        assertEquals("C0211", defaultStatus.code());
        assertEquals(400, defaultStatus.httpStatus());
        assertFalse(defaultStatus.retryable());

        JaException preservedStatus = JaException.unsupportedResponseFormat(422, "schema rejected");
        assertEquals(JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT, preservedStatus.errorCode());
        assertEquals("C0211", preservedStatus.code());
        assertEquals(422, preservedStatus.httpStatus());
    }

    /** Asserts an explicit structured-format rejection maps to C0211 with the supplied status. */
    private static void assertUnsupportedFormat(int status, String body) {
        JaException error = HttpErrors.fromResponse(response(status, body));
        assertEquals(JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT, error.errorCode());
        assertEquals("C0211", error.code());
        assertEquals(status, error.httpStatus());
        assertFalse(error.retryable());
    }

    /** Asserts one status/body pair maps to the supplied stable error category. */
    private static void assertCode(int status, String body, JaErrorCode expected) {
        JaException error = HttpErrors.fromResponse(response(status, body));
        assertEquals(expected, error.errorCode());
        assertFalse(error.code().equals("C0211"));
    }

    /** Builds an immutable response fixture for one classification input. */
    private static HttpResponseSpec response(int status, String body) {
        return new HttpResponseSpec(status, Map.of(), body);
    }
}
