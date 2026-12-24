/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.agent.mcp.McpCallResult;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Verifies MCP results expose bounded metadata instead of raw Base64 response bodies.
 *
 * @author kongweiguang
 */
class McpResponseDecoderTest {
    private final JacksonJsonCodec codec = new JacksonJsonCodec();

    /** Projects text and image content into metadata without retaining the Base64 image body. */
    @Test
    void callResultDetailsAreBoundedMetadataWithoutBinaryContent() {
        String imageBase64 = Base64.getEncoder().encodeToString(
                "dummy-image-payload-for-metadata-projection".repeat(64).getBytes(StandardCharsets.UTF_8));
        JsonObject result = codec.parseObject(
                "{\"content\":[{\"type\":\"text\",\"text\":\"captured\"},"
                        + "{\"type\":\"image\",\"data\":\"" + imageBase64 + "\","
                        + "\"mimeType\":\"image/png\"}],\"isError\":false,"
                        + "\"structuredContent\":{\"blob\":\"raw-inline-secret\"}}");

        McpResponseDecoder decoder = new McpResponseDecoder(codec);
        McpCallResult decoded = decoder.callResult(result, "server-1", "capture");

        assertFalse(decoded.isError());
        assertEquals(2, decoded.content().size());
        JsonObject details = assertInstanceOf(JsonObject.class, decoded.rawPayload());
        assertEquals("server-1", details.getString("mcpServerId"));
        assertEquals("capture", details.getString("mcpToolName"));
        assertEquals(false, details.getBoolean("isError"));
        assertEquals(2, details.getInt("contentCount"));
        assertEquals(1, details.getInt("attachmentCount"));
        JsonArray contentTypes = details.getArray("contentTypes");
        List<String> types = contentTypes.values().stream()
                .map(value -> ((JsonString) value).value())
                .collect(Collectors.toList());
        assertTrue(types.contains("text"));
        assertTrue(types.contains("image"));
        String serialized = codec.toJson(details);
        assertFalse(serialized.contains(imageBase64));
        assertFalse(serialized.contains("raw-inline-secret"));
    }

    /** Verifies strict envelope validation and exact correlation at the shared stdio boundary. */
    @Test
    void decodeEnvelopeValidatesVersionIdsAndResultErrorExclusion() {
        McpResponseDecoder decoder = new McpResponseDecoder(codec);
        JsonObject valid = codec.parseObject(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}");
        assertSame(valid, decoder.decodeEnvelope(valid, 1L));
        assertEquals(
                valid,
                decoder.decodeEnvelope(
                        codec.parseObject("{\"jsonrpc\":\"2.0\",\"id\":1.0,\"result\":{\"ok\":true}}"),
                        1L));

        assertThrows(McpTransportException.class, () -> decoder.decodeEnvelope(null, 1L));
        assertThrows(McpTransportException.class,
                () -> decoder.decodeEnvelope(codec.parseObject(
                        "{\"jsonrpc\":\"1.0\",\"id\":1,\"result\":{}}"), 1L));
        assertThrows(McpTransportException.class,
                () -> decoder.decodeEnvelope(codec.parseObject(
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{}}"), 1L));
        assertThrows(McpTransportException.class,
                () -> decoder.decodeEnvelope(codec.parseObject(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{},\"error\":{\"code\":-32600,\"message\":\"bad\"}}"),
                        1L));
        assertThrows(McpTransportException.class,
                () -> decoder.decodeEnvelope(codec.parseObject(
                        "{\"jsonrpc\":\"2.0\",\"id\":1}"), 1L));

        for (String id : List.of("01", "+1", " 1 ")) {
            JsonObject padded = codec.parseObject(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"result\":{}}");
            assertThrows(McpTransportException.class, () -> decoder.decodeEnvelope(padded, 1L));
        }
        JsonObject negativeZero = codec.parseObject(
                "{\"jsonrpc\":\"2.0\",\"id\":\"-0\",\"result\":{}}");
        assertThrows(McpTransportException.class, () -> decoder.decodeEnvelope(negativeZero, 0L));
    }

    /** Verifies malformed error objects stay ambiguous post-send decode failures. */
    @Test
    void decodeEnvelopeRejectsMalformedErrorObjects() {
        McpResponseDecoder decoder = new McpResponseDecoder(codec);
        for (String error : List.of(
                "null",
                "{}",
                "{\"code\":1.5,\"message\":\"bad\"}",
                "{\"code\":-32600}",
                "{\"code\":\"-32600\",\"message\":\"bad\"}")) {
            JsonObject envelope = codec.parseObject(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":" + error + "}");
            McpTransportException failure = assertThrows(
                    McpTransportException.class, () -> decoder.decodeEnvelope(envelope, 1L));
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, failure.dispatchState());
            assertFalse(failure.definitiveRejection());
            assertEquals(JaErrorCode.PROTOCOL_ERROR, failure.errorCode());
        }
    }

    /** Verifies protocol rejections are definitive while internal/server/unknown codes are ambiguous. */
    @Test
    void jsonRpcErrorClassificationDistinguishesRejectionFromUnknownOutcome() {
        McpResponseDecoder decoder = new McpResponseDecoder(codec);
        for (int code : new int[] {-32700, -32600, -32601, -32602}) {
            McpTransportException failure = decodeError(decoder, code);
            assertEquals(DispatchState.RESPONSE_RECEIVED, failure.dispatchState());
            assertTrue(failure.definitiveRejection(), "Error code " + code);
            assertEquals(JaErrorCode.PROTOCOL_ERROR, failure.errorCode());
        }
        for (int code : new int[] {-32603, -32000, -32099, -12345}) {
            McpTransportException failure = decodeError(decoder, code);
            assertEquals(DispatchState.RESPONSE_RECEIVED, failure.dispatchState());
            assertFalse(failure.definitiveRejection(), "Error code " + code);
            assertEquals(JaErrorCode.PROTOCOL_ERROR, failure.errorCode());
        }
    }

    /** Verifies HTTP retains its null-id parse-error exception without weakening strict stdio decoding. */
    @Test
    void httpNullIdParseErrorIsAcceptedOnlyByStreamSelection() {
        McpResponseDecoder decoder = new McpResponseDecoder(codec);
        String body = "{\"jsonrpc\":\"2.0\",\"id\":null,"
                + "\"error\":{\"code\":-32700,\"message\":\"parse failure\"}}";
        HttpResponseSpec response = new HttpResponseSpec(
                200, Map.of("Content-Type", "application/json"), body);
        McpTransportException httpFailure = assertThrows(
                McpTransportException.class, () -> decoder.decode(response, 99L));
        assertEquals(DispatchState.RESPONSE_RECEIVED, httpFailure.dispatchState());
        assertTrue(httpFailure.definitiveRejection());

        McpTransportException stdioFailure = assertThrows(
                McpTransportException.class,
                () -> decoder.decodeEnvelope(codec.parseObject(body), 99L));
        assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, stdioFailure.dispatchState());
    }

    /** Verifies error messages and data are sanitized before becoming diagnostics. */
    @Test
    void jsonRpcErrorDiagnosticsAreSanitized() {
        McpResponseDecoder decoder = new McpResponseDecoder(codec);
        JsonObject envelope = codec.parseObject(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32603,"
                        + "\"message\":\"upstream denied Bearer secret-xyz sk-live-secret123\","
                        + "\"data\":{\"authorization\":\"Bearer secret-xyz\"}}}");
        McpTransportException failure = assertThrows(
                McpTransportException.class, () -> decoder.decodeEnvelope(envelope, 1L));
        assertTrue(failure.getMessage().contains("[redacted]"));
        assertFalse(failure.getMessage().contains("sk-live-secret123"));
        assertFalse(failure.getMessage().contains("Bearer secret-xyz"));
    }

    /** Decodes one numbered error envelope for classification assertions. */
    private McpTransportException decodeError(McpResponseDecoder decoder, int code) {
        JsonObject envelope = codec.parseObject(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":"
                        + code + ",\"message\":\"failure\"}}");
        return assertThrows(McpTransportException.class, () -> decoder.decodeEnvelope(envelope, 1L));
    }
}
