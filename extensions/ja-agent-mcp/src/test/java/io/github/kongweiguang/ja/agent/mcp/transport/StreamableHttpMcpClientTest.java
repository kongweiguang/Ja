/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.accepted;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.callResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.config;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.initializeResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.json;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.promptGetResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.promptsPageResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.requestJson;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.resourceReadBlobResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.resourceReadTextResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.resourcesPageResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.sse;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.sseEvent;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.takeRequest;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.toolsListChangedNotification;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.toolsPageResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.toolsResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.mcp.McpCallResult;
import io.github.kongweiguang.ja.agent.mcp.McpCredentialResolver;
import io.github.kongweiguang.ja.agent.mcp.McpPromptDescriptor;
import io.github.kongweiguang.ja.agent.mcp.McpPromptResult;
import io.github.kongweiguang.ja.agent.mcp.McpRequestContext;
import io.github.kongweiguang.ja.agent.mcp.McpResourceContent;
import io.github.kongweiguang.ja.agent.mcp.McpResourceDescriptor;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.mcp.McpServerStatus;
import io.github.kongweiguang.ja.agent.mcp.McpToolDescriptor;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

    /** Verifies the negotiated version is published before initialized and reused on later requests. */
    @Test
    void negotiatedProtocolVersionIsUsedAfterInitialize() throws Exception {
        server.enqueue(json(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\"}}",
                "negotiated-session"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(2, "echo"), null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2))) {
            client.initialize(CancellationToken.none());
            assertEquals(1, client.listTools(CancellationToken.none()).size());
        }

        RecordedRequest initialize = takeRequest(server);
        assertEquals("initialize", requestJson(initialize).getString("method"));
        assertNull(initialize.getHeader("MCP-Protocol-Version"));
        RecordedRequest initialized = takeRequest(server);
        assertEquals("notifications/initialized", requestJson(initialized).getString("method"));
        assertEquals("2025-06-18", initialized.getHeader("MCP-Protocol-Version"));
        RecordedRequest list = takeRequest(server);
        assertEquals("2025-06-18", list.getHeader("MCP-Protocol-Version"));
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

    /** Verifies remote MCP sessions isolate per tenant, optional user, and credential scope. */
    @Test
    void remoteSessionsIsolateByTenantUserAndCredentialScope() throws Exception {
        McpServerConfig cfg = new McpServerConfig(
                "multi",
                URI.create(server.url("/mcp").toString()),
                Map.of(),
                Duration.ofSeconds(2L),
                false,
                null,
                true);
        AtomicReference<String> tokenForA = new AtomicReference<>("token-a1");
        McpCredentialResolver resolver = context -> {
            if (context.sessionKey() == null) {
                return Map.of();
            }
            String tenant = context.sessionKey().tenantId();
            return "tenant-a".equals(tenant)
                    ? Map.of("Authorization", "Bearer " + tokenForA.get())
                    : Map.of("Authorization", "Bearer token-b");
        };
        McpRequestContext tenantAAlice =
                McpRequestContext.of("multi", new SessionKey("tenant-a", "alice", "s1"));
        McpRequestContext tenantABob =
                McpRequestContext.of("multi", new SessionKey("tenant-a", "bob", "s2"));
        McpRequestContext tenantBAlice =
                McpRequestContext.of("multi", new SessionKey("tenant-b", "alice", "s3"));

        // tenant-a/alice init + ack + call
        server.enqueue(json(initializeResult(1L), "sess-a-alice"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(2L, "ok-a-alice"), null));
        // tenant-b/alice init + ack + call
        server.enqueue(json(initializeResult(3L), "sess-b-alice"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(4L, "ok-b-alice"), null));
        // tenant-a/bob init + ack + call (includeUserInSessionScope = true)
        server.enqueue(json(initializeResult(5L), "sess-a-bob"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(6L, "ok-a-bob"), null));
        // tenant-a/alice rotated credential init + ack + call
        server.enqueue(json(initializeResult(7L), "sess-a-alice-v2"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(8L, "ok-a-alice-v2"), null));

        try (StreamableHttpMcpClient client =
                new StreamableHttpMcpClient(cfg, resolver, ExecutionTraceBridge.noop())) {
            assertEquals("ok-a-alice", ((TextContent) client.callTool(
                    "echo", JsonObject.empty(), tenantAAlice, CancellationToken.none())
                    .content().getFirst()).text());
            assertEquals("ok-b-alice", ((TextContent) client.callTool(
                    "echo", JsonObject.empty(), tenantBAlice, CancellationToken.none())
                    .content().getFirst()).text());
            assertEquals("ok-a-bob", ((TextContent) client.callTool(
                    "echo", JsonObject.empty(), tenantABob, CancellationToken.none())
                    .content().getFirst()).text());
            assertEquals("sess-a-alice", client.sessionId(tenantAAlice));
            assertEquals("sess-b-alice", client.sessionId(tenantBAlice));
            assertEquals("sess-a-bob", client.sessionId(tenantABob));
            assertNotEquals(client.sessionId(tenantAAlice), client.sessionId(tenantBAlice));
            assertNotEquals(client.sessionId(tenantAAlice), client.sessionId(tenantABob));

            tokenForA.set("token-a2");
            assertEquals("ok-a-alice-v2", ((TextContent) client.callTool(
                    "echo", JsonObject.empty(), tenantAAlice, CancellationToken.none())
                    .content().getFirst()).text());
            assertEquals("sess-a-alice-v2", client.sessionId(tenantAAlice));
            assertEquals("sess-b-alice", client.sessionId(tenantBAlice));
        }
    }

    /** Verifies 404 expiry invalidates only the failing tenant session, leaving others intact. */
    @Test
    void sessionExpiryIsIsolatedPerTenant() {
        McpRequestContext tenantA =
                McpRequestContext.of("test", new SessionKey("tenant-a", "u", "s1"));
        McpRequestContext tenantB =
                McpRequestContext.of("test", new SessionKey("tenant-b", "u", "s2"));
        server.enqueue(json(initializeResult(1L), "sess-a"));
        server.enqueue(accepted());
        server.enqueue(json(initializeResult(2L), "sess-b"));
        server.enqueue(accepted());
        server.enqueue(new MockResponse().setResponseCode(404).setBody("expired"));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2L))) {
            client.initialize(tenantA, CancellationToken.none());
            client.initialize(tenantB, CancellationToken.none());
            assertThrows(
                    JaException.class,
                    () -> client.callTool("echo", JsonObject.empty(), tenantA, CancellationToken.none()));
            assertFalse(client.isInitialized(tenantA));
            assertNull(client.sessionId(tenantA));
            assertTrue(client.isInitialized(tenantB));
            assertEquals("sess-b", client.sessionId(tenantB));
        }
    }

    /** Verifies dynamic auth headers and W3C trace headers propagate without fragmenting sessions. */
    @Test
    void propagatesDynamicAuthAndW3cTraceHeadersWithoutFragmentingSession() throws Exception {
        String tp1 = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String tp2 = "00-4bf92f3577b34da6a3ce929d0e0e4736-1111111111111111-01";
        ExecutionTraceBridge bridge = new ExecutionTraceBridge() {
            @Override
            public TraceContext capture() {
                return TraceContext.empty();
            }

            @Override
            public TraceScope activate(TraceContext context) {
                return TraceScope.NOOP;
            }

            @Override
            public Map<String, String> injectHeaders(TraceContext context) {
                return Map.of(
                        "traceparent", context.traceparent(),
                        "tracestate", context.tracestate());
            }

            @Override
            public TraceContext extractHeaders(Map<String, String> headers) {
                return TraceContext.empty();
            }
        };
        McpCredentialResolver resolver = context -> Map.of("Authorization", "Bearer dynamic-tok");
        McpRequestContext ctx1 = new McpRequestContext(
                "test",
                new SessionKey("tenant-1", "u", "s1"),
                new TraceContext(tp1, "vendor=one", Map.of()));
        McpRequestContext ctx2 = new McpRequestContext(
                "test",
                new SessionKey("tenant-1", "u", "s1"),
                new TraceContext(tp2, "vendor=two", Map.of()));

        server.enqueue(json(initializeResult(1L), "shared-t1"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(2L, "first"), null));
        server.enqueue(json(callResult(3L, "second"), null));

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(
                config(server, "test", Duration.ofSeconds(2L), false), resolver, bridge)) {
            client.callTool("echo", JsonObject.empty(), ctx1, CancellationToken.none());
            client.callTool("echo", JsonObject.empty(), ctx2, CancellationToken.none());
        }

        takeRequest(server); // initialize
        takeRequest(server); // initialized
        RecordedRequest call1 = takeRequest(server);
        assertEquals("Bearer dynamic-tok", call1.getHeader("Authorization"));
        assertEquals(tp1, call1.getHeader("traceparent"));
        assertEquals("vendor=one", call1.getHeader("tracestate"));
        assertEquals("shared-t1", call1.getHeader("Mcp-Session-Id"));

        RecordedRequest call2 = takeRequest(server);
        assertEquals("Bearer dynamic-tok", call2.getHeader("Authorization"));
        assertEquals(tp2, call2.getHeader("traceparent"));
        assertEquals("vendor=two", call2.getHeader("tracestate"));
        assertEquals("shared-t1", call2.getHeader("Mcp-Session-Id"));
    }

    /** Verifies {@code notifications/tools/list_changed} on an SSE stream invokes registered listeners. */
    @Test
    void sseToolsListChangedTriggersListener() throws Exception {
        server.enqueue(json(initializeResult(1L), "sse-notify"));
        server.enqueue(accepted());
        server.enqueue(sse(
                sseEvent(toolsListChangedNotification()) + sseEvent(toolsResult(2L, "echo")),
                null));

        AtomicInteger notifications = new AtomicInteger();
        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2L));
                AutoCloseable registration = client.onToolsListChanged(notifications::incrementAndGet)) {
            client.initialize(CancellationToken.none());
            List<McpToolDescriptor> tools = client.listTools(CancellationToken.none());
            assertEquals(1, tools.size());
            assertEquals(1, notifications.get());
        }
    }

    /** Verifies optional Resources and Prompts discovery and read/get round-trips. */
    @Test
    void resourcesAndPromptsRoundTripWithPagination() {
        server.enqueue(json(initializeResult(1L), "rp-session"));
        server.enqueue(accepted());
        server.enqueue(json(resourcesPageResult(2L, "doc:///a", "A", "p2"), null));
        server.enqueue(json(resourcesPageResult(3L, "doc:///b", "B", null), null));
        server.enqueue(json(resourceReadTextResult(4L, "doc:///a", "text/plain", "hello doc"), null));
        server.enqueue(json(resourceReadBlobResult(5L, "doc:///bin", "application/octet-stream", "AQID"), null));
        server.enqueue(json(promptsPageResult(6L, "summarize", "pp2"), null));
        server.enqueue(json(promptsPageResult(7L, "review", null), null));
        server.enqueue(json(promptGetResult(8L, "Summary prompt", "Summarize Java 21"), null));

        try (StreamableHttpMcpClient client = newClient(Duration.ofSeconds(2L))) {
            List<McpResourceDescriptor> resources = client.listResources(CancellationToken.none());
            assertEquals(List.of("doc:///a", "doc:///b"),
                    resources.stream().map(McpResourceDescriptor::uri).toList());
            McpResourceContent text = client.readResource("doc:///a", CancellationToken.none());
            assertTrue(text.isText());
            assertEquals("hello doc", text.text());
            McpResourceContent blob = client.readResource("doc:///bin", CancellationToken.none());
            assertTrue(blob.isBinary());
            assertEquals("AQID", blob.blobBase64());

            List<McpPromptDescriptor> prompts = client.listPrompts(CancellationToken.none());
            assertEquals(List.of("summarize", "review"),
                    prompts.stream().map(McpPromptDescriptor::name).toList());
            McpPromptResult prompt = client.getPrompt(
                    "summarize", Map.of("topic", "Java 21"), CancellationToken.none());
            assertEquals("Summary prompt", prompt.description());
            assertEquals(1, prompt.messages().size());
            assertEquals("user", prompt.messages().getFirst().role());
            assertEquals("Summarize Java 21",
                    ((TextContent) prompt.messages().getFirst().content().getFirst()).text());
        }
    }

    /**
     * Verifies bounded LRU+TTL eviction never drops actively borrowed sessions and that a stale
     * generation's 404 response cannot invalidate a newer session generation for the same key.
     */
    @Test
    void boundedSessionCacheProtectsActiveBorrowsAndIsolatesStale404() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CountDownLatch t1InFlight = new CountDownLatch(1);
        CountDownLatch releaseT1 = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger();

        HttpTransport transport = new HttpTransport() {
            @Override
            public HttpResponseSpec execute(HttpRequestSpec request, CancellationToken cancellation) {
                int seq = callCount.incrementAndGet();
                JsonObject body = new JacksonJsonCodec().parseObject(request.body());
                String method = body.getString("method");
                long id = body.containsKey("id") ? body.getInt("id") : -1L;
                if ("initialize".equals(method)) {
                    String tenant = request.headers().get("X-Scope");
                    return new HttpResponseSpec(
                            200,
                            Map.of(
                                    "Content-Type", "application/json",
                                    "Mcp-Session-Id", tenant + "-sess-" + seq),
                            initializeResult(id));
                }
                if ("notifications/initialized".equals(method)) {
                    return new HttpResponseSpec(202, Map.of(), "");
                }
                if ("tools/call".equals(method)) {
                    String sessionId = request.headers().get("Mcp-Session-Id");
                    if ("t1".equals(request.headers().get("X-Scope")) && sessionId != null
                            && sessionId.startsWith("t1-sess-")) {
                        if (t1InFlight.getCount() > 0) {
                            t1InFlight.countDown();
                            try {
                                releaseT1.await(5L, TimeUnit.SECONDS);
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                            }
                            return new HttpResponseSpec(404, Map.of(), "stale expired");
                        }
                    }
                    return new HttpResponseSpec(
                            200,
                            Map.of("Content-Type", "application/json"),
                            callResult(id, "ok-" + sessionId));
                }
                throw new AssertionError("Unexpected method: " + method);
            }

            @Override
            public void streamSse(
                    HttpRequestSpec request, SseEventListener listener, CancellationToken cancellation) {
                throw new UnsupportedOperationException();
            }
        };

        McpServerConfig cfg = new McpServerConfig(
                "lru", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(5L), false, null);
        McpCredentialResolver resolver = context -> context.sessionKey() == null
                ? Map.of()
                : Map.of("X-Scope", context.sessionKey().tenantId());
        McpRequestContext t1 = McpRequestContext.of("lru", new SessionKey("t1", "u", "s"));
        McpRequestContext t2 = McpRequestContext.of("lru", new SessionKey("t2", "u", "s"));
        McpRequestContext t3 = McpRequestContext.of("lru", new SessionKey("t3", "u", "s"));

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(
                cfg,
                transport,
                new JacksonJsonCodec(),
                false,
                resolver,
                ExecutionTraceBridge.noop(),
                McpEndpointPolicy.allowAbsoluteHttp(),
                2,
                Duration.ofMinutes(5L),
                clock)) {
            client.initialize(t1, CancellationToken.none());
            client.initialize(t2, CancellationToken.none());
            String t1FirstSession = client.sessionId(t1);
            assertEquals(2, client.cachedSessionCount());

            // Start an active call on t1 (generation 1) and hold it open.
            AtomicReference<Throwable> t1Failure = new AtomicReference<>();
            CountDownLatch t1Done = new CountDownLatch(1);
            Thread t1Worker = Thread.startVirtualThread(() -> {
                try {
                    client.callTool("echo", JsonObject.empty(), t1, CancellationToken.none());
                } catch (Throwable error) {
                    t1Failure.set(error);
                } finally {
                    t1Done.countDown();
                }
            });
            assertTrue(t1InFlight.await(3L, TimeUnit.SECONDS));

            // Advance past TTL and add t3: t2 (idle expired) is evicted, active t1 is protected!
            clock.advance(Duration.ofMinutes(6L));
            client.initialize(t3, CancellationToken.none());
            assertTrue(client.isInitialized(t1));
            assertEquals(t1FirstSession, client.sessionId(t1));
            assertFalse(client.isInitialized(t2));
            assertTrue(client.isInitialized(t3));
            assertEquals(2, client.cachedSessionCount());

            // Release stale t1 request -> 404 expires generation 1 cleanly without affecting t3.
            releaseT1.countDown();
            assertTrue(t1Done.await(3L, TimeUnit.SECONDS));
            JaException expired = assertInstanceOf(JaException.class, t1Failure.get());
            assertEquals(404, expired.httpStatus());
            assertFalse(client.isInitialized(t1));
            assertTrue(client.isInitialized(t3));

            // Re-initialize t1 under a fresh generation and verify cache stays bounded.
            client.initialize(t1, CancellationToken.none());
            assertTrue(client.isInitialized(t1));
            assertNotEquals(t1FirstSession, client.sessionId(t1));
            assertEquals(2, client.cachedSessionCount());
            t1Worker.join(1_000L);
        }
    }

    /** Verifies stdio is rejected clearly even when a custom HTTP policy is permissive. */
    @Test
    void stdioEndpointIsRejectedWithDefaultAndPermissivePolicies() {
        McpServerConfig config = McpServerConfig.stdio("local");

        JaException defaultPolicy = assertThrows(
                JaException.class, () -> new StreamableHttpMcpClient(config));
        JaException permissivePolicy = assertThrows(
                JaException.class,
                () -> new StreamableHttpMcpClient(
                        config,
                        McpCredentialResolver.empty(),
                        ExecutionTraceBridge.noop(),
                        ignored -> {
                            // Deliberately permit every URI to exercise the client's own guard.
                        },
                        1,
                        Duration.ofMinutes(1L)));

        for (JaException error : List.of(defaultPolicy, permissivePolicy)) {
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
            assertEquals(
                    "MCP stdio endpoint cannot be used with StreamableHttpMcpClient; "
                            + "use McpExtension.stdio(...) or StdioMcpClient instead",
                    error.getMessage());
        }
    }

    /** Creates a real OkHttp-backed client against the current test server. */
    private StreamableHttpMcpClient newClient(Duration timeout) {
        return new StreamableHttpMcpClient(config(server, "test", timeout, false));
    }

    /** Controllable clock for deterministic TTL expiry assertions. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        /** Initializes the clock at a fixed starting instant. */
        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        /** Moves the clock forward by {@code duration}. */
        private void advance(Duration duration) {
            current.updateAndGet(now -> now.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
