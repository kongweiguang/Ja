/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.application;

import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.accepted;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.callResult;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.config;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.initializeResult;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.json;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.requestJson;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.takeRequest;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.toolsResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.domain.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.domain.trace.TraceContext;
import io.github.kongweiguang.ja.agent.domain.trace.TraceScope;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.mcp.domain.McpCallResult;
import io.github.kongweiguang.ja.mcp.domain.McpClient;
import io.github.kongweiguang.ja.mcp.domain.McpRequestContext;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpServerStatus;
import io.github.kongweiguang.ja.mcp.domain.McpToolDescriptor;
import io.github.kongweiguang.ja.mcp.infrastructure.StreamableHttpMcpClient;
import io.github.kongweiguang.ja.mcp.support.McpTestSupport;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
}
