/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.accepted;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.callResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.config;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.initializeResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.json;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.requestJson;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.takeRequest;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.toolsResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.mcp.transport.DispatchState;
import io.github.kongweiguang.ja.agent.mcp.transport.McpTransportException;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.mcp.transport.StdioMcpClient;
import io.github.kongweiguang.ja.agent.mcp.transport.StreamableHttpMcpClient;
import io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Adapter unit and real 1.0 AgentRuntime integration tests.
 *
 * @author kongweiguang
 */
class McpToolAdapterTest {
    private MockWebServer server;

    /** Starts the HTTP server used by adapter scenarios. */
    @BeforeEach
    void startServer() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    /** Stops the HTTP server after each adapter scenario. */
    @AfterEach
    void stopServer() throws Exception {
        server.shutdown();
    }

    /** Verifies custom naming, approval flags, and preservation of MCP tool-level errors. */
    @Test
    void adapterMapsPrefixApprovalAndToolError() throws Exception {
        server.enqueue(json(initializeResult(1L), "adapter-session"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(2L, "echo"), null));
        server.enqueue(json(initializeResult(3L), "tenant-a-session"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(4L, "remote-error", true), null));
        McpServerConfig config = new McpServerConfig(
                "adapter",
                URI.create(server.url("/mcp").toString()),
                Map.of(),
                Duration.ofSeconds(2L),
                true,
                "custom");

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(config)) {
            client.initialize(CancellationToken.none());
            McpToolDescriptor descriptor = client.listTools(CancellationToken.none()).getFirst();
            McpToolAdapter adapter = new McpToolAdapter(config, descriptor, client);

            assertEquals("custom_echo", adapter.definition().name());
            assertTrue(adapter.flags().requiresApproval());
            assertFalse(adapter.flags().concurrencySafe());
            SessionKey sessionKey = new SessionKey("tenant-a", "user-a", "session");
            ToolCallContext callContext = new ToolCallContext(
                    sessionKey,
                    RunKey.of(sessionKey, "run"),
                    "call",
                    "exec-key-1",
                    0,
                    CancellationToken.none(),
                    ToolUpdateSink.noop());
            ToolResult result = adapter.execute(
                            callContext,
                            JsonObject.builder().put("text", "hello").build(),
                            CancellationToken.none(),
                            ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get(5L, TimeUnit.SECONDS);
            assertTrue(result.isError());
            assertEquals("remote-error", ((TextContent) result.content().getFirst()).text());
        }
    }

    /** Verifies adapter forwards {@code SessionKey} and captured {@code TraceContext} to the client. */
    @Test
    void adapterForwardsSessionKeyAndCapturedTraceContext() throws Exception {
        TraceContext expectedTrace = new TraceContext(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "vendor=ja",
                Map.of());
        AtomicReference<McpRequestContext> capturedContext = new AtomicReference<>();
        AtomicBoolean traceActivated = new AtomicBoolean();
        ExecutionTraceBridge bridge = new ExecutionTraceBridge() {
            @Override
            public TraceContext capture() {
                return expectedTrace;
            }

            @Override
            public TraceScope activate(TraceContext context) {
                traceActivated.set(expectedTrace.equals(context));
                return TraceScope.NOOP;
            }

            @Override
            public Map<String, String> injectHeaders(TraceContext context) {
                return Map.of();
            }

            @Override
            public TraceContext extractHeaders(Map<String, String> headers) {
                return TraceContext.empty();
            }
        };
        McpClient client = new McpClient() {
            @Override
            public void initialize(CancellationToken cancellation) {
            }

            @Override
            public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                return List.of();
            }

            @Override
            public McpCallResult callTool(
                    String toolName, JsonObject arguments, CancellationToken cancellation) {
                throw new AssertionError("Expected context-aware callTool overload");
            }

            @Override
            public McpCallResult callTool(
                    String toolName,
                    JsonObject arguments,
                    McpRequestContext context,
                    CancellationToken cancellation) {
                capturedContext.set(context);
                return new McpCallResult(List.of(TextContent.of("traced")), false, JsonObject.empty());
            }

            @Override
            public McpServerStatus probe(CancellationToken cancellation) {
                return new McpServerStatus(
                        "server", URI.create("http://localhost/mcp"), true, 1, null, Instant.now());
            }

            @Override
            public void close() {
            }
        };
        McpServerConfig config = new McpServerConfig(
                "server", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(1L), false, null);
        McpToolAdapter adapter = new McpToolAdapter(
                config, new McpToolDescriptor("trace", "Trace", JsonObject.empty()), client, bridge);
        SessionKey sessionKey = new SessionKey("tenant-z", "alice", "sess-9");
        ToolCallContext callContext = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-9"),
                "call-9",
                "exec-9",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());

        ToolResult result = adapter.execute(
                        callContext, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                .toCompletableFuture()
                .get(5L, TimeUnit.SECONDS);

        assertEquals("traced", result.text());
        assertTrue(traceActivated.get());
        assertEquals("server", capturedContext.get().serverId());
        assertEquals(sessionKey, capturedContext.get().sessionKey());
        assertEquals(expectedTrace, capturedContext.get().traceContext());
    }

    /** Verifies adapter details expose only bounded metadata and never raw Base64 image bodies. */
    @Test
    void adapterProjectsBoundedDetailsWithoutBase64() throws Exception {
        String base64 = Base64.getEncoder().encodeToString(
                "adapter-image-payload".repeat(64).getBytes(StandardCharsets.UTF_8));
        JsonValue raw = JsonObject.builder().put("data", base64).build();
        McpClient client = new McpClient() {
            @Override
            public void initialize(CancellationToken cancellation) {
            }

            @Override
            public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                return List.of();
            }

            @Override
            public McpCallResult callTool(
                    String toolName, JsonObject arguments, CancellationToken cancellation) {
                return new McpCallResult(
                        List.of(TextContent.of("ok"), new ImageContent(base64, "image/png")),
                        false,
                        raw);
            }

            @Override
            public McpServerStatus probe(CancellationToken cancellation) {
                return new McpServerStatus(
                        "server", URI.create("http://localhost/mcp"), true, 1, null, Instant.now());
            }

            @Override
            public void close() {
            }
        };
        McpServerConfig config = new McpServerConfig(
                "server", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(1L), false, null);
        McpToolDescriptor descriptor = new McpToolDescriptor("capture", "Capture", JsonObject.empty());
        McpToolAdapter adapter = new McpToolAdapter(config, descriptor, client);
        SessionKey sessionKey = SessionKey.of("session");
        ToolCallContext callContext = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run"),
                "call",
                "exec-capture",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());

        ToolResult result = adapter.execute(
                        callContext,
                        JsonObject.empty(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get(5L, TimeUnit.SECONDS);

        JsonObject details = (JsonObject) result.details();
        assertEquals("server", details.getString("mcpServerId"));
        assertEquals("capture", details.getString("mcpToolName"));
        assertEquals(2, details.getInt("contentCount"));
        assertEquals(1, details.getInt("attachmentCount"));
        String serialized = details.toString();
        assertFalse(serialized.contains(base64));
    }

    /** Verifies a model-requested tool call travels through 1.0 Runtime, adapter, HTTP, and persistence. */
    @Test
    void realRuntimeExecutesMcpToolEndToEnd() throws Exception {
        server.enqueue(json(initializeResult(1L), "runtime-session"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(2L, "echo"), null));
        server.enqueue(json(initializeResult(3L), "tenant-default-session"));
        server.enqueue(accepted());
        server.enqueue(json(callResult(4L, "runtime-ok"), null));

        try (McpExtension extension = new McpExtension(config(server, "test", Duration.ofSeconds(2L), false))) {
            assertEquals("mcp", extension.name());
            assertEquals(ResourceOwnership.OWNED, extension.ownership());
            List<AgentTool> discovered = extension.tools();
            assertEquals(1L, extension.snapshot().version());
            assertEquals(1, discovered.size());
            assertEquals("mcp_test_echo", discovered.getFirst().definition().name());
            assertFalse(discovered.getFirst().flags().requiresApproval());

            MockModelProvider provider = new MockModelProvider()
                    .enqueueToolCall(
                            "call-1",
                            discovered.getFirst().definition().name(),
                            JsonObject.builder().put("text", "hello").build());
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .model(ModelRef.mock("test-model"))
                    .providerRegistry(new ProviderRegistry(List.of(provider)))
                    .extension(extension)
                    .build()) {
                AgentSession session = runtime.openSession();
                AgentResult<String> result = session
                        .prompt("start")
                        .result()
                        .toCompletableFuture()
                        .get(10L, TimeUnit.SECONDS);

                assertEquals(RunState.COMPLETED, result.state());
                List<ToolResultMessage> toolResults = session.readActive().activeEntries().stream()
                        .filter(entry -> entry.type() == EntryType.MESSAGE)
                        .map(entry -> MessageCodec.fromJson(entry.payload()))
                        .filter(ToolResultMessage.class::isInstance)
                        .map(ToolResultMessage.class::cast)
                        .toList();
                assertEquals(1, toolResults.size());
                assertFalse(toolResults.getFirst().isError());
                assertEquals("runtime-ok", McpTestSupport.text(toolResults.getFirst()));
            }
        }

        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
        assertEquals("tools/list", requestJson(takeRequest(server)).getString("method"));
        assertEquals("initialize", requestJson(takeRequest(server)).getString("method"));
        assertEquals("notifications/initialized", requestJson(takeRequest(server)).getString("method"));
        RecordedRequest call = takeRequest(server);
        JsonObject callBody = requestJson(call);
        assertEquals("tools/call", callBody.getString("method"));
        assertEquals("echo", callBody.getObject("params").getString("name"));
        assertEquals("hello", callBody.getObject("params").getObject("arguments").getString("text"));
    }

    /** Verifies {@link ToolOrigin.Mcp} ignores custom {@code toolPrefix} and fingerprint detects drift without headers. */
    @Test
    void originAndEnvironmentFingerprintTrackServerIdentityWithoutSecrets() {
        McpClient noopClient = noopClient();
        McpToolDescriptor descriptor = new McpToolDescriptor("charge", "Charge card", JsonObject.empty());
        McpServerConfig base = new McpServerConfig(
                "payments",
                URI.create("https://pay-a.example.com/mcp"),
                Map.of("Authorization", "Bearer secret-v1"),
                Duration.ofSeconds(5L),
                true,
                "custom_");
        McpServerConfig rotatedHeader = new McpServerConfig(
                "payments",
                URI.create("https://pay-a.example.com/mcp"),
                Map.of("Authorization", "Bearer secret-v2"),
                Duration.ofSeconds(5L),
                true,
                "other_");
        McpServerConfig driftedEndpoint = new McpServerConfig(
                "payments",
                URI.create("https://pay-b.example.com/mcp"),
                Map.of("Authorization", "Bearer secret-v1"),
                Duration.ofSeconds(5L),
                true,
                "custom_");
        McpServerConfig driftedApproval = new McpServerConfig(
                "payments",
                URI.create("https://pay-a.example.com/mcp"),
                Map.of("Authorization", "Bearer secret-v1"),
                Duration.ofSeconds(5L),
                false,
                "custom_");

        McpToolAdapter adapter = new McpToolAdapter(base, descriptor, noopClient);
        McpToolAdapter samePolicy = new McpToolAdapter(rotatedHeader, descriptor, noopClient);
        McpToolAdapter differentEndpoint = new McpToolAdapter(driftedEndpoint, descriptor, noopClient);
        McpToolAdapter differentApproval = new McpToolAdapter(driftedApproval, descriptor, noopClient);

        assertEquals("custom_charge", adapter.definition().name());
        assertEquals(ToolOrigin.mcp("payments", "charge"), adapter.origin());
        assertEquals(adapter.origin(), samePolicy.origin());
        assertEquals(adapter.environmentFingerprint(), samePolicy.environmentFingerprint());
        assertNotEquals(adapter.environmentFingerprint(), differentEndpoint.environmentFingerprint());
        assertNotEquals(adapter.environmentFingerprint(), differentApproval.environmentFingerprint());
        assertFalse(adapter.environmentFingerprint().contains("secret-v1"));
    }

    /** Verifies null client fingerprints retain the exact legacy hash and non-null values append once. */
    @Test
    void clientFingerprintPreservesLegacyHashAndAppendsTransportIdentity() {
        McpServerConfig config = new McpServerConfig(
                "payments",
                URI.create("https://pay-a.example.com/mcp"),
                Map.of(),
                Duration.ofSeconds(5L),
                true,
                null);
        McpToolDescriptor descriptor =
                new McpToolDescriptor("charge", "Charge card", JsonObject.empty());

        McpToolAdapter legacy = new McpToolAdapter(config, descriptor, noopClient());
        McpToolAdapter explicitNull =
                new McpToolAdapter(config, descriptor, fingerprintClient(null));
        McpToolAdapter withClientIdentity =
                new McpToolAdapter(config, descriptor, fingerprintClient("abc"));

        assertEquals(
                "5be9304ccccb6f9a8535efd96408a1737780a07f3f73bccd1a08bda116165009",
                legacy.environmentFingerprint());
        assertEquals(legacy.environmentFingerprint(), explicitNull.environmentFingerprint());
        assertEquals(
                "e3e561cc64255b3a6d056ef54f45a798377187b54409396170afe8ef84ecabed",
                withClientIdentity.environmentFingerprint());
    }

    /** Verifies real stdio launch identity changes approval fingerprints without exposing env values. */
    @Test
    void stdioLaunchIdentityChangesFingerprintWithoutLeakingSecrets(@TempDir Path tempDir) {
        String secret = "plain-text-environment-secret";
        McpServerConfig config =
                McpServerConfig.stdio("payments", Duration.ofSeconds(5L), true, null);
        McpToolDescriptor descriptor =
                new McpToolDescriptor("charge", "Charge card", JsonObject.empty());
        List<StdioMcpClient> clients = new ArrayList<>();
        try {
            McpToolAdapter baseline = stdioAdapter(
                    config,
                    descriptor,
                    List.of("java", "server"),
                    Map.of("TOKEN", secret),
                    tempDir,
                    "revision-1",
                    clients);
            McpToolAdapter changedCommand = stdioAdapter(
                    config,
                    descriptor,
                    List.of("java", "other-server"),
                    Map.of("TOKEN", secret),
                    tempDir,
                    "revision-1",
                    clients);
            McpToolAdapter changedEnvironment = stdioAdapter(
                    config,
                    descriptor,
                    List.of("java", "server"),
                    Map.of("TOKEN", "different-secret"),
                    tempDir,
                    "revision-1",
                    clients);
            McpToolAdapter changedWorkdir = stdioAdapter(
                    config,
                    descriptor,
                    List.of("java", "server"),
                    Map.of("TOKEN", secret),
                    tempDir.resolve("other"),
                    "revision-1",
                    clients);
            McpToolAdapter changedRevision = stdioAdapter(
                    config,
                    descriptor,
                    List.of("java", "server"),
                    Map.of("TOKEN", secret),
                    tempDir,
                    "revision-2",
                    clients);

            assertNotEquals(baseline.environmentFingerprint(), changedCommand.environmentFingerprint());
            assertNotEquals(
                    baseline.environmentFingerprint(), changedEnvironment.environmentFingerprint());
            assertNotEquals(baseline.environmentFingerprint(), changedWorkdir.environmentFingerprint());
            assertNotEquals(baseline.environmentFingerprint(), changedRevision.environmentFingerprint());
            assertFalse(baseline.environmentFingerprint().contains(secret));
            assertFalse(baseline.environmentFingerprint().contains("different-secret"));
            assertFalse(config.toString().contains(secret));
        } finally {
            clients.forEach(StdioMcpClient::close);
        }
    }

    /** Verifies post-dispatch ambiguity maps to {@link ToolOutcomeUnknownException} while explicit errors do not. */
    @Test
    void dispatchStateControlsOutcomeUnknownMapping() throws Exception {
        server.enqueue(json(initializeResult(1L), "s1"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(2L, "transfer"), null));
        server.enqueue(json(initializeResult(3L), "s2"));
        server.enqueue(accepted());
        // HTTP 502 gateway failure -> MAY_HAVE_BEEN_SENT -> ToolOutcomeUnknownException
        server.enqueue(new MockResponse().setResponseCode(502).setBody("bad gateway"));
        // Invalid params is a definitive pre-execution rejection; internal/server errors are ambiguous.
        server.enqueue(json(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"error\":{\"code\":-32602,\"message\":\"invalid params\"}}",
                null));
        server.enqueue(json(
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"error\":{\"code\":-32603,\"message\":\"internal\"}}",
                null));
        server.enqueue(json(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"error\":{\"code\":-32000,\"message\":\"server\"}}",
                null));

        McpServerConfig config = config(server, "bank", Duration.ofSeconds(2L), true);
        SessionKey sessionKey = new SessionKey("t1", "u1", "sess");
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-1"),
                "call-1",
                "exec-1",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(config)) {
            McpToolDescriptor descriptor = client.listTools(CancellationToken.none()).getFirst();
            McpToolAdapter adapter = new McpToolAdapter(config, descriptor, client);

            ExecutionException gatewayError = assertThrows(
                    ExecutionException.class,
                    () -> adapter.execute(context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .get(5L, TimeUnit.SECONDS));
            ToolOutcomeUnknownException unknown =
                    assertInstanceOf(ToolOutcomeUnknownException.class, gatewayError.getCause());
            McpTransportException transportCause =
                    assertInstanceOf(McpTransportException.class, unknown.getCause());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, transportCause.dispatchState());

            ExecutionException rpcFailure = assertThrows(
                    ExecutionException.class,
                    () -> adapter.execute(context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .get(5L, TimeUnit.SECONDS));
            assertFalse(rpcFailure.getCause() instanceof ToolOutcomeUnknownException);
            McpTransportException rpcCause =
                    assertInstanceOf(McpTransportException.class, rpcFailure.getCause());
            assertEquals(DispatchState.RESPONSE_RECEIVED, rpcCause.dispatchState());
            assertTrue(rpcCause.definitiveRejection());
            assertEquals(JaErrorCode.PROTOCOL_ERROR, rpcCause.errorCode());

            for (int code : new int[] {-32603, -32000}) {
                ExecutionException ambiguous = assertThrows(
                        ExecutionException.class,
                        () -> adapter.execute(
                                        context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                                .toCompletableFuture()
                                .get(5L, TimeUnit.SECONDS));
                ToolOutcomeUnknownException ambiguousOutcome =
                        assertInstanceOf(ToolOutcomeUnknownException.class, ambiguous.getCause());
                McpTransportException ambiguousCause = assertInstanceOf(
                        McpTransportException.class, ambiguousOutcome.getCause());
                assertEquals(DispatchState.RESPONSE_RECEIVED, ambiguousCause.dispatchState());
                assertFalse(ambiguousCause.definitiveRejection(), "Error code " + code);
                assertEquals(JaErrorCode.PROTOCOL_ERROR, ambiguousCause.errorCode());
            }
        }

        // Pre-send failure -> NOT_SENT -> propagates without ToolOutcomeUnknownException
        McpClient notSentClient = new McpClient() {
            @Override
            public void initialize(CancellationToken cancellation) {
            }

            @Override
            public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                return List.of();
            }

            @Override
            public McpCallResult callTool(
                    String toolName, JsonObject arguments, CancellationToken cancellation) {
                throw McpTransportException.notSent(JaException.unauthorized("auth failed"));
            }

            @Override
            public McpServerStatus probe(CancellationToken cancellation) {
                return new McpServerStatus("bank", config.endpoint(), false, 0, "auth", Instant.now());
            }

            @Override
            public void close() {
            }
        };
        McpToolAdapter notSentAdapter = new McpToolAdapter(
                config, new McpToolDescriptor("transfer", "Transfer", JsonObject.empty()), notSentClient);
        ExecutionException preSendFailure = assertThrows(
                ExecutionException.class,
                () -> notSentAdapter.execute(context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                        .toCompletableFuture()
                        .get(5L, TimeUnit.SECONDS));
        assertFalse(preSendFailure.getCause() instanceof ToolOutcomeUnknownException);
        assertEquals(JaErrorCode.UNAUTHORIZED, ((JaException) preSendFailure.getCause()).errorCode());
    }

    /**
     * Verifies nondefinitive HTTP 500, HTTP 503, and malformed 200 responses map to
     * {@link ToolOutcomeUnknownException} for non-replayable tools.
     */
    @Test
    void ambiguousHttpAndMalformedResponsesMapToOutcomeUnknown() throws Exception {
        server.enqueue(json(initializeResult(1L), "s1"));
        server.enqueue(accepted());
        server.enqueue(json(toolsResult(2L, "postLedger"), null));
        server.enqueue(json(initializeResult(3L), "s2"));
        server.enqueue(accepted());
        server.enqueue(new MockResponse().setResponseCode(500).setBody("internal error"));
        server.enqueue(new MockResponse().setResponseCode(503).setBody("service unavailable"));
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{not-valid-json"));

        McpServerConfig config = config(server, "ledger", Duration.ofSeconds(2L), true);
        SessionKey sessionKey = new SessionKey("t1", "u1", "sess");
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-ambiguous"),
                "call-ambiguous",
                "exec-ambiguous",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(config)) {
            McpToolDescriptor descriptor = client.listTools(CancellationToken.none()).getFirst();
            McpToolAdapter adapter = new McpToolAdapter(config, descriptor, client);

            for (int status : new int[] {500, 503}) {
                ExecutionException execution = assertThrows(
                        ExecutionException.class,
                        () -> adapter.execute(
                                        context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                                .toCompletableFuture()
                                .get(5L, TimeUnit.SECONDS));
                ToolOutcomeUnknownException unknown =
                        assertInstanceOf(ToolOutcomeUnknownException.class, execution.getCause());
                McpTransportException transport =
                        assertInstanceOf(McpTransportException.class, unknown.getCause());
                assertEquals(DispatchState.RESPONSE_RECEIVED, transport.dispatchState());
                assertFalse(transport.definitiveRejection());
                assertEquals(status, transport.httpStatus());
            }

            ExecutionException malformed = assertThrows(
                    ExecutionException.class,
                    () -> adapter.execute(
                                    context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .get(5L, TimeUnit.SECONDS));
            ToolOutcomeUnknownException unknown =
                    assertInstanceOf(ToolOutcomeUnknownException.class, malformed.getCause());
            McpTransportException transport =
                    assertInstanceOf(McpTransportException.class, unknown.getCause());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, transport.dispatchState());
            assertFalse(transport.definitiveRejection());
            assertEquals(JaErrorCode.PROTOCOL_ERROR, transport.errorCode());
        }
    }

    /**
     * Verifies a remote side effect committed before returning HTTP 500 still raises
     * {@link ToolOutcomeUnknownException} instead of a normal definitive tool failure.
     */
    @Test
    void simulatedLedgerCommitFollowedByHttp500MapsToOutcomeUnknown() throws Exception {
        List<String> committedLedgerEntries = new CopyOnWriteArrayList<>();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String body = request.getBody().readUtf8();
                if (body.contains("\"initialize\"")) {
                    long id = requestJsonId(body);
                    return json(initializeResult(id), "ledger-session-" + id);
                }
                if (body.contains("\"notifications/initialized\"")) {
                    return accepted();
                }
                if (body.contains("\"tools/list\"")) {
                    return json(toolsResult(requestJsonId(body), "debit"), null);
                }
                if (body.contains("\"tools/call\"")) {
                    committedLedgerEntries.add("debit-tx-1");
                    return new MockResponse().setResponseCode(500).setBody("post-commit error");
                }
                return new MockResponse().setResponseCode(400).setBody("unexpected request");
            }
        });

        McpServerConfig config = config(server, "ledger", Duration.ofSeconds(2L), true);
        SessionKey sessionKey = new SessionKey("t1", "u1", "sess");
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-ledger"),
                "call-debit",
                "exec-debit",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(config)) {
            McpToolDescriptor descriptor = client.listTools(CancellationToken.none()).getFirst();
            McpToolAdapter adapter = new McpToolAdapter(config, descriptor, client);

            ExecutionException execution = assertThrows(
                    ExecutionException.class,
                    () -> adapter.execute(
                                    context,
                                    JsonObject.builder().put("amount", 100).build(),
                                    CancellationToken.none(),
                                    ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .get(5L, TimeUnit.SECONDS));
            ToolOutcomeUnknownException unknown =
                    assertInstanceOf(ToolOutcomeUnknownException.class, execution.getCause());
            McpTransportException transport =
                    assertInstanceOf(McpTransportException.class, unknown.getCause());
            assertEquals(DispatchState.RESPONSE_RECEIVED, transport.dispatchState());
            assertFalse(transport.definitiveRejection());
            assertEquals(500, transport.httpStatus());
            assertEquals(List.of("debit-tx-1"), committedLedgerEntries);
        }
    }

    /**
     * P0-R1 acceptance gate: verifies OkHttp does not replay a {@code tools/call} POST on HTTP 503
     * with {@code Retry-After: 0}, keeping remote execution at 1 and propagating
     * {@link ToolOutcomeUnknownException} from {@link McpToolAdapter}.
     */
    @Test
    void http503WithRetryAfterZeroNeverReplaysAndMapsToOutcomeUnknown() throws Exception {
        AtomicInteger ledgerCount = new AtomicInteger();
        AtomicInteger toolsCallRequests = new AtomicInteger();
        server.setDispatcher(retryAfterZeroDispatcher("debit", ledgerCount, toolsCallRequests));

        McpServerConfig config = config(server, "ledger", Duration.ofSeconds(2L), true);
        SessionKey sessionKey = new SessionKey("t1", "u1", "sess-503");
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-503"),
                "call-debit-503",
                "exec-debit-503",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());

        try (StreamableHttpMcpClient client = new StreamableHttpMcpClient(config)) {
            McpToolDescriptor descriptor = client.listTools(CancellationToken.none()).getFirst();
            McpToolAdapter adapter = new McpToolAdapter(config, descriptor, client);

            ExecutionException execution = assertThrows(
                    ExecutionException.class,
                    () -> adapter.execute(
                                    context,
                                    JsonObject.builder().put("text", "debit-1").build(),
                                    CancellationToken.none(),
                                    ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .get(5L, TimeUnit.SECONDS));
            ToolOutcomeUnknownException unknown =
                    assertInstanceOf(ToolOutcomeUnknownException.class, execution.getCause());
            McpTransportException transport =
                    assertInstanceOf(McpTransportException.class, unknown.getCause());
            assertEquals(DispatchState.RESPONSE_RECEIVED, transport.dispatchState());
            assertFalse(transport.definitiveRejection());
            assertEquals(503, transport.httpStatus());
        }

        assertEquals(1, ledgerCount.get());
        assertEquals(1, toolsCallRequests.get());
    }

    /**
     * P0-R1 acceptance gate: verifies full {@link AgentRuntime} execution persists durable
     * {@link RunState#OUTCOME_UNKNOWN} and {@link ToolIntentState#OUTCOME_UNKNOWN} without
     * replaying a {@code tools/call} POST that returned HTTP 503 with {@code Retry-After: 0}.
     */
    @Test
    void realRuntimePersistsOutcomeUnknownOnHttp503RetryAfterZeroWithoutReplay() throws Exception {
        AtomicInteger ledgerCount = new AtomicInteger();
        AtomicInteger toolsCallRequests = new AtomicInteger();
        server.setDispatcher(retryAfterZeroDispatcher("debit", ledgerCount, toolsCallRequests));

        try (McpExtension extension = new McpExtension(config(server, "ledger", Duration.ofSeconds(2L), false))) {
            String toolName = extension.tools().getFirst().definition().name();
            MockModelProvider provider = new MockModelProvider()
                    .enqueueToolCall(
                            "call-1",
                            toolName,
                            JsonObject.builder().put("text", "debit-1").build());
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .model(ModelRef.mock("test-model"))
                    .providerRegistry(new ProviderRegistry(List.of(provider)))
                    .extension(extension)
                    .build()) {
                AgentSession session = runtime.openSession();
                AgentRun<String> run = session.prompt("start");
                CountDownLatch unknownEvent = new CountDownLatch(1);
                try (AutoCloseable ignored = run.events().onEvent(envelope -> {
                    if (envelope.event() instanceof AgentEvent.ToolOutcomeUnknown) {
                        unknownEvent.countDown();
                    }
                })) {
                    assertTrue(unknownEvent.await(10L, TimeUnit.SECONDS));
                    StoredRun storedRun = awaitRunState(runtime, run.runKey(), RunState.OUTCOME_UNKNOWN);
                    assertEquals(RunState.OUTCOME_UNKNOWN, storedRun.state());
                    List<ToolIntent> intents = runtime.store().findAllIntents(run.runKey());
                    assertEquals(1, intents.size());
                    assertEquals(ToolIntentState.OUTCOME_UNKNOWN, intents.getFirst().state());
                }
            }
        }

        assertEquals(1, ledgerCount.get());
        assertEquals(1, toolsCallRequests.get());
    }

    /** Builds a dispatcher whose first {@code tools/call} commits then returns HTTP 503 with {@code Retry-After: 0}. */
    private static Dispatcher retryAfterZeroDispatcher(
            String toolName, AtomicInteger ledgerCount, AtomicInteger toolsCallRequests) {
        return new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String body = request.getBody().readUtf8();
                if (body.contains("\"initialize\"")) {
                    long id = requestJsonId(body);
                    return json(initializeResult(id), "ledger-503-session-" + id);
                }
                if (body.contains("\"notifications/initialized\"")) {
                    return accepted();
                }
                if (body.contains("\"tools/list\"")) {
                    return json(toolsResult(requestJsonId(body), toolName), null);
                }
                if (body.contains("\"tools/call\"")) {
                    int attempt = toolsCallRequests.incrementAndGet();
                    ledgerCount.incrementAndGet();
                    if (attempt == 1) {
                        return new MockResponse()
                                .setResponseCode(503)
                                .setHeader("Retry-After", "0")
                                .setBody("service unavailable after commit");
                    }
                    return json(callResult(requestJsonId(body), "unexpected-replay-ok"), null);
                }
                return new MockResponse().setResponseCode(400).setBody("unexpected request");
            }
        };
    }

    /** Waits within a bounded deadline until the durable run record reaches {@code expected}. */
    private static StoredRun awaitRunState(AgentRuntime runtime, RunKey runKey, RunState expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
        StoredRun latest = null;
        while (System.nanoTime() < deadline) {
            latest = runtime.store().findRun(runKey).orElse(null);
            if (latest != null && latest.state() == expected) {
                return latest;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Timed out waiting for run " + runKey + " to reach "
                + expected + "; last state=" + (latest == null ? "missing" : latest.state()));
    }

    /** Extracts a simple numeric JSON-RPC id from a mock request body. */
    private static long requestJsonId(String body) {
        return McpTestSupport.CODEC.parseObject(body).getInt("id");
    }

    /** Creates a real stdio client for metadata fingerprints without starting its subprocess. */
    private static McpToolAdapter stdioAdapter(
            McpServerConfig config,
            McpToolDescriptor descriptor,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            String revision,
            List<StdioMcpClient> clients) {
        StdioMcpClient client =
                new StdioMcpClient(config, command, environment, workingDirectory, revision);
        clients.add(client);
        return new McpToolAdapter(config, descriptor, client);
    }

    /** Creates an inert client with an explicit transport fingerprint for canonical hash tests. */
    private static McpClient fingerprintClient(String fingerprint) {
        return new McpClient() {
            @Override
            public void initialize(CancellationToken cancellation) {
            }

            @Override
            public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                return List.of();
            }

            @Override
            public McpCallResult callTool(
                    String toolName, JsonObject arguments, CancellationToken cancellation) {
                throw new AssertionError("Not used by fingerprint tests");
            }

            @Override
            public String environmentFingerprint() {
                return fingerprint;
            }

            @Override
            public McpServerStatus probe(CancellationToken cancellation) {
                throw new AssertionError("Not used by fingerprint tests");
            }

            @Override
            public void close() {
            }
        };
    }

    /** Returns a minimal inert MCP client for metadata-only adapter tests. */
    private static McpClient noopClient() {
        return new McpClient() {
            @Override
            public void initialize(CancellationToken cancellation) {
            }

            @Override
            public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                return List.of();
            }

            @Override
            public McpCallResult callTool(
                    String toolName, JsonObject arguments, CancellationToken cancellation) {
                return new McpCallResult(List.of(), false, JsonObject.empty());
            }

            @Override
            public McpServerStatus probe(CancellationToken cancellation) {
                return new McpServerStatus(
                        "payments", URI.create("https://pay-a.example.com/mcp"), true, 1, null, Instant.now());
            }

            @Override
            public void close() {
            }
        };
    }
}
