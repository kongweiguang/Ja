/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpCallResult;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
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
}
