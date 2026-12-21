/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.accepted;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.callResult;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.config;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.initializeResult;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.json;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.requestJson;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.sse;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.sseEvent;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.takeRequest;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.toolsPageResult;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.toolsResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpCallResult;
import io.github.kongweiguang.ja.mcp.domain.McpServerStatus;
import io.github.kongweiguang.ja.mcp.domain.McpToolDescriptor;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Wire-level tests for JSON, SSE, session, error, timeout, and cancellation behavior.
 *
 * @author kongweiguang
 */
class StreamableHttpMcpClientTest {
    private MockWebServer server;

    /** Starts an isolated HTTP server before each protocol scenario. */
    @BeforeEach
    void startServer() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    /** Releases the isolated HTTP server after each scenario. */
    @AfterEach
    void stopServer() throws Exception {
        server.shutdown();
    }

    /** Verifies JSON initialize/list/call, monotonic ids, and session/protocol headers. */
    @Test
    void jsonRoundTripCarriesSessionAndProtocolHeaders() throws Exception {
        server.enqueue(json(initializeResult(1), "session-1"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(2, "echo"), null));
        server.enqueue(json(callResult(3, "json-ok"), null));

        try (OkHttpTransport transport = new OkHttpTransport();
                StreamableHttpMcpClient client = new StreamableHttpMcpClient(
                        config(server, "test", Duration.ofSeconds(2), false),
                        transport,
                        new JacksonJsonCodec())) {
            client.initialize(CancellationToken.none());
            List<McpToolDescriptor> tools = client.listTools(CancellationToken.none());
            McpCallResult result = client.callTool(
                    "echo",
                    JsonObject.builder().put("text", "hello").build(),
                    CancellationToken.none());

            assertTrue(client.isInitialized());
            assertEquals("session-1", client.sessionId());
            assertEquals(1, tools.size());
            assertEquals("echo", tools.getFirst().name());
            assertFalse(result.isError());
            assertEquals("json-ok", ((TextContent) result.content().getFirst()).text());
            assertInstanceOf(JsonObject.class, result.rawPayload());
        }

        RecordedRequest initialize = takeRequest(server);
        JsonObject initializeBody = requestJson(initialize);
        assertEquals("initialize", initializeBody.getString("method"));
        assertEquals(1, initializeBody.getInt("id"));
        assertEquals("2025-03-26", initializeBody.getObject("params").getString("protocolVersion"));
        assertEquals("application/json, text/event-stream", initialize.getHeader("Accept"));
        assertTrue(initialize.getHeader("Content-Type").startsWith("application/json"));
        assertEquals("mcp-test", initialize.getHeader("X-Test-Tenant"));
        assertNull(initialize.getHeader("Mcp-Session-Id"));

        RecordedRequest initialized = takeRequest(server);
        JsonObject initializedBody = requestJson(initialized);
        assertEquals("notifications/initialized", initializedBody.getString("method"));
        assertFalse(initializedBody.containsKey("id"));
        assertFalse(initializedBody.containsKey("params"));
        assertEquals("session-1", initialized.getHeader("Mcp-Session-Id"));
        assertEquals("2025-03-26", initialized.getHeader("MCP-Protocol-Version"));

        RecordedRequest list = takeRequest(server);
        JsonObject listBody = requestJson(list);
        assertEquals("tools/list", listBody.getString("method"));
        assertEquals(2, listBody.getInt("id"));
        assertEquals("session-1", list.getHeader("Mcp-Session-Id"));

        RecordedRequest call = takeRequest(server);
        JsonObject callBody = requestJson(call);
        assertEquals("tools/call", callBody.getString("method"));
        assertEquals(3, callBody.getInt("id"));
        assertEquals("echo", callBody.getObject("params").getString("name"));
        assertEquals("hello", callBody.getObject("params").getObject("arguments").getString("text"));
        assertEquals("session-1", call.getHeader("Mcp-Session-Id"));
    }

    /** Verifies the same complete flow when every request response is an SSE stream. */
    @Test
    void sseRoundTripDecodesMessageEvents() throws Exception {
        server.enqueue(sse(sseEvent(initializeResult(1)), "sse-session"));
        server.enqueue(accepted());
        server.enqueue(sse(
                ": keepalive\n\n"
                        + sseEvent("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}")
                        + sseEvent(toolsResult(2, "echo")),
                null));
        server.enqueue(sse(sseEvent(callResult(3, "sse-ok")), null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            List<McpToolDescriptor> tools = client.listTools(CancellationToken.none());
            McpCallResult result = client.callTool("echo", JsonObject.empty(), CancellationToken.none());

            assertEquals("sse-session", client.sessionId());
            assertEquals(1, tools.size());
            assertEquals("sse-ok", ((TextContent) result.content().getFirst()).text());
        }

        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
        assertEquals("tools/list", requestJson(takeRequest(server)).getString("method"));
        assertEquals("tools/call", requestJson(takeRequest(server)).getString("method"));
    }

    /** Verifies JSON-RPC error codes and messages remain structured JaException diagnostics. */
    @Test
    void jsonRpcErrorIsMappedToProtocolException() {
        server.enqueue(json(initializeResult(1), null));
        server.enqueue(accepted());
        server.enqueue(json(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32601,"
                        + "\"message\":\"tools unavailable\",\"data\":{\"reason\":\"test\"}}}",
                null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            JaException error = assertThrows(
                    JaException.class, () -> client.listTools(CancellationToken.none()));
            assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
            assertEquals("C0200", error.code());
            assertTrue(error.getMessage().contains("-32601"));
            assertTrue(error.getMessage().contains("tools unavailable"));
        }
    }

    /** Verifies a JSON-RPC error delivered as an SSE message retains the same protocol mapping. */
    @Test
    void sseJsonRpcErrorIsMappedToProtocolException() {
        server.enqueue(json(initializeResult(1), null));
        server.enqueue(accepted());
        server.enqueue(sse(
                sseEvent("{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32603,"
                        + "\"message\":\"sse failure\"}}"),
                null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            JaException error = assertThrows(
                    JaException.class, () -> client.listTools(CancellationToken.none()));
            assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
            assertTrue(error.getMessage().contains("sse failure"));
        }
    }

    /** Verifies an upstream HTTP 500 retains its status and retryable provider category. */
    @Test
    void http500IsMappedWithStatus() {
        server.enqueue(new MockResponse().setResponseCode(500).setBody("boom"));
        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            JaException error = assertThrows(
                    JaException.class, () -> client.initialize(CancellationToken.none()));
            assertEquals(JaErrorCode.PROVIDER_ERROR, error.errorCode());
            assertEquals(500, error.httpStatus());
            assertTrue(error.retryable());
            assertTrue(error.getMessage().contains("500"));
        }
    }

    /** Verifies 401 and 403 auth failures never echo upstream bodies or credentials. */
    @Test
    void authenticationFailuresDiscardSensitiveResponseBodies() {
        for (int status : new int[] {401, 403}) {
            String leakedBody = "rejected Authorization: Bearer secret-xyz api_key=sk-live-secret123";
            server.enqueue(new MockResponse().setResponseCode(status).setBody(leakedBody));
            try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
                JaException error = assertThrows(
                        JaException.class, () -> client.initialize(CancellationToken.none()));
                assertEquals(JaErrorCode.UNAUTHORIZED, error.errorCode());
                assertEquals(status, error.httpStatus());
                assertEquals("MCP server HTTP " + status + " authentication failed", error.getMessage());
                assertFalse(error.getMessage().contains("secret-xyz"));
                assertFalse(error.getMessage().contains("sk-live-secret123"));
                assertFalse(error.getMessage().contains("Authorization"));
            }
        }
    }

    /** Verifies non-auth HTTP failures redact and bound sensitive tokens in the response body. */
    @Test
    void http500ResponseBodyIsRedactedAndBounded() {
        String leaked = "upstream failure Authorization: Bearer secret-xyz token=sk-live-secret123 "
                + "api_key=super-secret-value";
        server.enqueue(new MockResponse().setResponseCode(500).setBody(leaked));
        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            JaException error = assertThrows(
                    JaException.class, () -> client.initialize(CancellationToken.none()));
            assertEquals(JaErrorCode.PROVIDER_ERROR, error.errorCode());
            assertEquals(500, error.httpStatus());
            assertTrue(error.getMessage().contains("500"));
            assertTrue(error.getMessage().contains("[redacted]"));
            assertFalse(error.getMessage().contains("secret-xyz"));
            assertFalse(error.getMessage().contains("sk-live-secret123"));
            assertFalse(error.getMessage().contains("super-secret-value"));
        }
    }

    /** Verifies JSON-RPC error messages carrying credentials are sanitized before mapping. */
    @Test
    void jsonRpcErrorMessageIsRedacted() {
        server.enqueue(json(initializeResult(1), null));
        server.enqueue(accepted());
        server.enqueue(json(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32603,"
                        + "\"message\":\"upstream denied Bearer secret-xyz sk-live-secret123\","
                        + "\"data\":{\"authorization\":\"Bearer secret-xyz\"}}}",
                null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            JaException error = assertThrows(
                    JaException.class, () -> client.listTools(CancellationToken.none()));
            assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
            assertTrue(error.getMessage().contains("-32603"));
            assertTrue(error.getMessage().contains("[redacted]"));
            assertFalse(error.getMessage().contains("secret-xyz"));
            assertFalse(error.getMessage().contains("sk-live-secret123"));
        }
    }

    /** Verifies probe error snapshots redact credentials before exposing status diagnostics. */
    @Test
    void probeErrorStatusIsRedacted() {
        server.enqueue(new MockResponse()
                .setResponseCode(500)
                .setBody("failure Bearer secret-xyz sk-live-secret123"));
        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            McpServerStatus status = client.probe(CancellationToken.none());
            assertFalse(status.available());
            assertTrue(status.errorMessage().contains("500"));
            assertTrue(status.errorMessage().contains("[redacted]"));
            assertFalse(status.errorMessage().contains("secret-xyz"));
            assertFalse(status.errorMessage().contains("sk-live-secret123"));
        }
    }

    /** Verifies caller cancellation cancels the blocked HTTP exchange and reaches the caller promptly. */
    @Test
    void cancellationPropagatesToBlockedRequest() throws Exception {
        server.enqueue(json(initializeResult(1), null).setBodyDelay(1, TimeUnit.SECONDS));
        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(10));
                CancellationTokenSource cancellation = new CancellationTokenSource()) {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = Thread.startVirtualThread(() -> {
                try {
                    client.initialize(cancellation);
                } catch (Throwable error) {
                    failure.set(error);
                } finally {
                    done.countDown();
                }
            });
            try {
                takeRequest(server);
                cancellation.cancel("test cancellation");
                assertTrue(done.await(3, TimeUnit.SECONDS));
                JaException error = assertInstanceOf(JaException.class, failure.get());
                assertEquals(JaErrorCode.CANCELLED, error.errorCode());
            } finally {
                cancellation.cancel("test cleanup");
                worker.join(1_000);
            }
        }
    }

    /** Verifies close cancels an in-flight exchange instead of leaving a virtual thread behind. */
    @Test
    void closeCancelsInflightRequest() throws Exception {
        server.enqueue(json(initializeResult(1), null).setBodyDelay(1, TimeUnit.SECONDS));
        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(10))) {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = Thread.startVirtualThread(() -> {
                try {
                    client.initialize(CancellationToken.none());
                } catch (Throwable error) {
                    failure.set(error);
                } finally {
                    done.countDown();
                }
            });
            takeRequest(server);
            client.close();
            assertTrue(done.await(3, TimeUnit.SECONDS));
            JaException error = assertInstanceOf(JaException.class, failure.get());
            assertEquals(JaErrorCode.CANCELLED, error.errorCode());
            worker.join(1_000);
        }
    }

    /** Verifies the configured deadline wins even when the shared OkHttp read timeout is longer. */
    @Test
    void configuredTimeoutIsMappedToNetworkTimeout() {
        server.enqueue(json(initializeResult(1), null).setBodyDelay(2, TimeUnit.SECONDS));
        try (StreamableHttpMcpClient client = newClient(Duration.ofMillis(100))) {
            JaException error = assertThrows(
                    JaException.class, () -> client.initialize(CancellationToken.none()));
            assertEquals(JaErrorCode.NETWORK_TIMEOUT, error.errorCode());
            assertTrue(error.retryable());
        }
    }

    /** Verifies a 404 invalidates the old session and the next operation performs a fresh handshake. */
    @Test
    void sessionExpiryIsExplicitAndNextOperationRehandshakes() throws Exception {
        server.enqueue(json(initializeResult(1), "old-session"));
        server.enqueue(accepted());
        server.enqueue(new MockResponse().setResponseCode(404).setBody("gone"));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            JaException expired = assertThrows(
                    JaException.class, () -> client.listTools(CancellationToken.none()));
            assertEquals(404, expired.httpStatus());
            assertFalse(client.isInitialized());
            assertNull(client.sessionId());

            server.enqueue(json(initializeResult(3), "new-session"));
            server.enqueue(accepted());
            server.enqueue(json(toolsResult(4, "echo"), null));
            assertEquals(1, client.listTools(CancellationToken.none()).size());
            assertEquals("new-session", client.sessionId());
        }

        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
        assertEquals("tools/list", requestJson(takeRequest(server)).getString("method"));
        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
        RecordedRequest refreshedList = takeRequest(server);
        assertEquals("tools/list", requestJson(refreshedList).getString("method"));
        assertEquals("new-session", refreshedList.getHeader("Mcp-Session-Id"));
    }

    /** Verifies a correlated SSE event completes initialize even while its chunked stream stays open. */
    @Test
    void persistentSseReturnsWhenMatchingEventArrives() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setHeader("Mcp-Session-Id", "live-session")
                .setBody(sseEvent(initializeResult(1)))
                .removeHeader("Content-Length")
                .setSocketPolicy(SocketPolicy.KEEP_OPEN));
        server.enqueue(accepted());

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            assertTrue(client.isInitialized());
            assertEquals("live-session", client.sessionId());
        }

        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
    }

    /** Verifies probe converts failure to a status and can report a later healthy recovery. */
    @Test
    void probeReportsFailureAndRecovery() {
        server.enqueue(new MockResponse().setResponseCode(500).setBody("down"));
        server.enqueue(json(initializeResult(2), "probe-session"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(3, "echo"), null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            McpServerStatus down = client.probe(CancellationToken.none());
            assertFalse(down.available());
            assertEquals(0, down.toolCount());
            assertTrue(down.errorMessage().contains("500"));
            assertTrue(down.checkedAt() != null);

            McpServerStatus healthy = client.probe(CancellationToken.none());
            assertTrue(healthy.available());
            assertEquals(1, healthy.toolCount());
            assertTrue(healthy.errorMessage() == null);
        }
    }

    /** Verifies tools/list follows a continuation cursor and preserves discovery order. */
    @Test
    void listToolsFollowsPagination() throws Exception {
        server.enqueue(json(initializeResult(1), null));
        server.enqueue(accepted());
        server.enqueue(json(toolsPageResult(2, "first", "next"), null));
        server.enqueue(json(toolsPageResult(3, "second", null), null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            List<McpToolDescriptor> tools = client.listTools(CancellationToken.none());
            assertEquals(List.of("first", "second"), tools.stream().map(McpToolDescriptor::name).toList());
        }

        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
        assertEquals("tools/list", requestJson(takeRequest(server)).getString("method"));
        JsonObject secondPage = requestJson(takeRequest(server));
        assertEquals("tools/list", secondPage.getString("method"));
        assertEquals("next", secondPage.getObject("params").getString("cursor"));
    }

    /** Creates a real OkHttp-backed client against the current test server. */
    private StreamableHttpMcpClient newClient(Duration timeout) {
        return new StreamableHttpMcpClient(config(server, "test", timeout, false));
    }
}
