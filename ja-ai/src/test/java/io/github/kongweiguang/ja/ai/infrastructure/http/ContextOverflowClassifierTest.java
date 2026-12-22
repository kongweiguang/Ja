/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Verifies conservative context-overflow and request-too-large classification across provider
 * error envelopes while excluding throttling, rate-limit, quota, and ordinary client rejections.
 *
 * @author kongweiguang
 */
class ContextOverflowClassifierTest {
    /** Verifies structured overflow codes and types map to C0212 or A0413 as appropriate. */
    @Test
    void classifiesStructuredOverflowCodesAndTypes() {
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "context_length_exceeded",
                "invalid_request_error", "Please reduce the length of the messages.");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "CONTEXT_WINDOW_EXCEEDED",
                null, "Too big");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "max_tokens_exceeded",
                null, "Prompt exceeds maximum tokens allowed");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "max_tokens_exceeded",
                null, "Input length exceeds limit");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "max_tokens_exceeded",
                null, "Context window limit reached");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "string_above_max_length",
                "invalid_request_error", "Invalid 'messages': string too long");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, "string_above_max_length",
                "invalid_request_error", "Invalid 'prompt': exceeds max length");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 413, null,
                "request_too_large", "Prompt exceeds maximum token limit");
        assertCode(JaErrorCode.REQUEST_TOO_LARGE, 413, null,
                "request_too_large", "Request exceeds the maximum size");
    }

    /** Verifies conservative provider messages map to C0212 across OpenAI, Anthropic, vLLM, and Gemini. */
    @Test
    void classifiesProviderOverflowMessages() {
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, "invalid_request_error",
                "prompt is too long: 210000 tokens > 200000 maximum");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, "invalid_request_error",
                "This model's maximum context length is 128000 tokens. However, you requested 135000 tokens.");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "Your input exceeds the context window of this model.");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "The input token count exceeds the maximum number of tokens allowed 1048576.");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "ValidationException: Input is too long for requested model.");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "context window exceeded");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "token limit exceeded");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "Too many tokens in prompt");
    }

    /** Verifies HTTP 413 distinguishes token/context/prompt overflow from generic body-size rejections. */
    @Test
    void classifiesHttp413ByOverflowEvidence() {
        assertCode(JaErrorCode.REQUEST_TOO_LARGE, 413, null, null, "Payload too large");
        assertCode(JaErrorCode.REQUEST_TOO_LARGE, 413, null, null, "Input file exceeds 5MB limit");
        assertCode(JaErrorCode.REQUEST_TOO_LARGE, 413, null, null, "");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 413, null, null, "Prompt exceeds maximum size");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 413, null, null, "Context size limit reached");
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 413, null, null, "Too many tokens in request");
    }

    /** Verifies throttling, quota, completion-limit, and unrelated errors are never classified as overflow. */
    @Test
    void excludesThrottlingQuotaAndUnrelatedErrors() {
        assertEmpty(400, null, "ThrottlingException",
                "ThrottlingException: Too many tokens, please wait before trying again.");
        assertEmpty(429, "context_length_exceeded", null, "prompt is too long");
        assertEmpty(401, null, null, "prompt is too long");
        assertEmpty(403, null, null, "maximum context length exceeded");
        assertEmpty(400, "rate_limit_exceeded", null, "Too many tokens per minute");
        assertEmpty(400, null, "rate_limit_error", "Rate limit reached for model");
        assertEmpty(400, null, null, "Too many requests; please retry");
        assertEmpty(400, null, null, "You exceeded your current quota");
        assertEmpty(400, null, null, "TPM limit exceeded for organization");
        assertEmpty(400, "max_tokens_exceeded", null, "Completion exceeded max output tokens");
        assertEmpty(400, "string_above_max_length", null, "Invalid 'metadata.tag': string too long");
        assertEmpty(400, null, "invalid_request_error", "response_format json_schema is not supported");
        assertEmpty(400, null, "invalid_request_error", "invalid argument: temperature");
        assertEmpty(500, null, "server_error", "internal server error");
    }

    /** Verifies the TPM exclusion matches whole words so substrings like httpmsg do not hide real overflow. */
    @Test
    void matchesTpmAsWholeWordOnly() {
        assertCode(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, 400, null, null,
                "httpmsg error: prompt is too long");
    }

    /** Asserts the classifier emits the expected non-retryable code and HTTP status. */
    private static void assertCode(
            JaErrorCode expected,
            Integer status,
            String code,
            String type,
            String message) {
        Optional<JaException> result = ContextOverflowClassifier.classify(
                status, code, type, message, null);
        assertTrue(result.isPresent(), "Expected classification for: " + message);
        JaException error = result.get();
        assertEquals(expected, error.errorCode());
        assertEquals(status, error.httpStatus());
        assertFalse(error.retryable());
    }

    /** Asserts the classifier declines to classify the supplied error metadata. */
    private static void assertEmpty(Integer status, String code, String type, String message) {
        Optional<JaException> result = ContextOverflowClassifier.classify(
                status, code, type, message, null);
        assertTrue(result.isEmpty(), "Expected no classification for: " + message);
    }
}
