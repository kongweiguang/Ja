/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies the MCP transport enforces a hard bound on response body allocation.
 *
 * @author kongweiguang
 */
class OkHttpStreamableTransportTest {
    private MockWebServer server;

    /** Starts an isolated HTTP server for each transport test. */
    @BeforeEach
    void startServer() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    /** Stops the isolated HTTP server after each transport test. */
    @AfterEach
    void stopServer() throws Exception {
        server.shutdown();
    }

    /** Rejects a response larger than eight MiB with a bounded protocol error. */
    @Test
    void rejectsResponseBodyLargerThanEightMiB() {
        String oversized = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\","
                + "\"text\":\"" + "a".repeat(8 * 1024 * 1024) + "\"}]}}";
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(oversized));
        McpServerConfig config = config(server, "test", Duration.ofSeconds(10), false);
        HttpRequestSpec request = HttpRequestSpec.post(
                URI.create(server.url("/mcp").toString()),
                Map.of(),
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");

        try (OkHttpStreamableTransport transport =
                new OkHttpStreamableTransport(config, new JacksonJsonCodec())) {
            JaException error = assertThrows(
                    JaException.class, () -> transport.execute(request, CancellationToken.none()));
            assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
            assertTrue(error.getMessage().contains("exceeds maximum allowed size"));
        }
    }
}
