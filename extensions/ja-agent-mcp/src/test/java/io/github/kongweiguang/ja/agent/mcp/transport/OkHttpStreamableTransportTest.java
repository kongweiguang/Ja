/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.mcp.McpRequestContext;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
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

    /** Verifies redirects are disabled by default so 302 responses are never followed silently. */
    @Test
    void doesNotFollowHttpRedirects() throws Exception {
        try (MockWebServer target = new MockWebServer()) {
            target.start();
            target.enqueue(new MockResponse().setResponseCode(200).setBody("should-not-be-reached"));
            server.enqueue(new MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", target.url("/stolen").toString()));
            McpServerConfig config = config(server, "redir", Duration.ofSeconds(5), false);
            HttpRequestSpec request = HttpRequestSpec.post(
                    URI.create(server.url("/mcp").toString()),
                    Map.of(),
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");

            try (OkHttpStreamableTransport transport =
                    new OkHttpStreamableTransport(config, new JacksonJsonCodec())) {
                HttpResponseSpec response = transport.execute(request, CancellationToken.none());
                assertEquals(302, response.statusCode());
                assertEquals(0, target.getRequestCount());
            }
        }
    }

    /** Verifies endpoint policy blocks disallowed hosts before any socket connection is attempted. */
    @Test
    void rejectsDisallowedEndpointAsNotSent() {
        McpServerConfig config = config(server, "ssrf", Duration.ofSeconds(5), false);
        McpEndpointPolicy policy = McpEndpointPolicy.allowHosts(Set.of("allowed.example.com"));
        HttpRequestSpec request = HttpRequestSpec.post(
                URI.create(server.url("/mcp").toString()),
                Map.of(),
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");

        try (OkHttpStreamableTransport transport =
                new OkHttpStreamableTransport(config, new JacksonJsonCodec(), policy)) {
            McpTransportException error = assertThrows(
                    McpTransportException.class,
                    () -> transport.execute(request, CancellationToken.none()));
            assertEquals(DispatchState.NOT_SENT, error.dispatchState());
            assertTrue(error.definitiveRejection());
            assertEquals(0, server.getRequestCount());
        }
    }

    /** Verifies HTTP 502/504 map to {@link DispatchState#MAY_HAVE_BEEN_SENT} while 400 maps to received. */
    @Test
    void classifiesGatewayAndClientErrorsAccurately() {
        server.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        server.enqueue(new MockResponse().setResponseCode(504).setBody("gateway timeout"));
        server.enqueue(new MockResponse().setResponseCode(400).setBody("bad request"));
        McpServerConfig config = config(server, "status", Duration.ofSeconds(5), false);
        JsonObject payload = JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("id", 1L)
                .put("method", "tools/call")
                .put("params", JsonObject.empty())
                .build();

        try (OkHttpStreamableTransport transport =
                new OkHttpStreamableTransport(config, new JacksonJsonCodec())) {
            McpTransportException badGateway = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            payload, Map.of(), McpRequestContext.of("status"), CancellationToken.none()));
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, badGateway.dispatchState());
            assertFalse(badGateway.definitiveRejection());

            McpTransportException gatewayTimeout = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            payload, Map.of(), McpRequestContext.of("status"), CancellationToken.none()));
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, gatewayTimeout.dispatchState());
            assertFalse(gatewayTimeout.definitiveRejection());

            McpTransportException badRequest = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            payload, Map.of(), McpRequestContext.of("status"), CancellationToken.none()));
            assertEquals(DispatchState.RESPONSE_RECEIVED, badRequest.dispatchState());
            assertTrue(badRequest.definitiveRejection());
            assertInstanceOf(JaException.class, badRequest);
        }
    }
}
