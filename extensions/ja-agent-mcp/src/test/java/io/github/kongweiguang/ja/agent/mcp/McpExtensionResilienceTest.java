/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.accepted;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.config;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.initializeResult;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.json;
import static io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport.toolsResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.extension.ExtensionRegistry;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies optional MCP server failure isolation, ownership semantics, and coalesced refreshes.
 *
 * @author kongweiguang
 */
class McpExtensionResilienceTest {
    private MockWebServer healthyServer;
    private MockWebServer slowServer;

    /** Starts independent healthy and slow servers for degradation scenarios. */
    @BeforeEach
    void startServers() throws Exception {
        healthyServer = new MockWebServer();
        slowServer = new MockWebServer();
        healthyServer.start();
        slowServer.start();
    }

    /** Stops both independent servers after each scenario. */
    @AfterEach
    void stopServers() throws Exception {
        slowServer.shutdown();
        healthyServer.shutdown();
    }

    /** Verifies a timed-out server is diagnosed while the healthy server still contributes tools. */
    @Test
    void slowServerDoesNotBlockHealthyToolRegistration() {
        slowServer.enqueue(json(initializeResult(1L), "slow-session")
                .setBodyDelay(500L, TimeUnit.MILLISECONDS));
        healthyServer.enqueue(json(initializeResult(1L), "healthy-session"));
        healthyServer.enqueue(accepted());
        healthyServer.enqueue(json(toolsResult(2L, "echo"), null));
        McpServerConfig slow = config(slowServer, "slow", Duration.ofMillis(100L), false);
        McpServerConfig healthy = config(healthyServer, "healthy", Duration.ofSeconds(2L), false);

        try (McpExtension extension = new McpExtension(List.of(slow, healthy))) {
            List<McpServerStatus> refreshed = extension.refresh();
            Map<String, McpServerStatus> byId = refreshed.stream()
                    .collect(Collectors.toMap(McpServerStatus::serverId, Function.identity()));

            assertEquals(2, refreshed.size());
            assertFalse(byId.get("slow").available());
            assertTrue(byId.get("slow").errorMessage().contains("timed out"));
            assertTrue(byId.get("healthy").available());
            assertEquals(1, byId.get("healthy").toolCount());
            assertEquals(
                    List.of("mcp_healthy_echo"),
                    extension.tools().stream()
                            .map(tool -> tool.definition().name())
                            .toList());
            assertEquals(1L, extension.snapshot().version());
            assertEquals(1L, extension.catalogSnapshot("healthy").orElseThrow().version());
            assertEquals(1, extension.catalogSnapshot("healthy").orElseThrow().tools().size());
            assertEquals(refreshed, extension.statuses());
        }
    }

    /** Verifies extension statuses never echo credentials from an authentication failure body. */
    @Test
    void authenticationFailureStatusIsRedacted() {
        slowServer.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody("rejected Bearer secret-xyz sk-live-secret123"));
        McpServerConfig unauthorized =
                config(slowServer, "unauthorized", Duration.ofSeconds(2L), false);

        try (McpExtension extension = new McpExtension(List.of(unauthorized))) {
            McpServerStatus status = extension.refresh().getFirst();

            assertFalse(status.available());
            assertEquals("MCP server HTTP 401 authentication failed", status.errorMessage());
            assertFalse(status.errorMessage().contains("secret-xyz"));
            assertFalse(status.errorMessage().contains("sk-live-secret123"));
        }
    }

    /** Verifies {@code BORROWED} leaves injected clients open while {@code OWNED} closes them. */
    @Test
    void ownershipControlsClientCloseLifecycle() {
        AtomicBoolean borrowedClosed = new AtomicBoolean();
        AtomicBoolean ownedClosed = new AtomicBoolean();
        McpServerConfig serverConfig = new McpServerConfig(
                "srv", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(1L), false, null);

        McpClient borrowedClient = stubClient(borrowedClosed, new AtomicReference<>(), new AtomicInteger(), "t1");
        McpExtension borrowed = new McpExtension(serverConfig, borrowedClient);
        assertEquals(ResourceOwnership.BORROWED, borrowed.ownership());
        borrowed.close();
        assertFalse(borrowedClosed.get());

        McpClient ownedClient = stubClient(ownedClosed, new AtomicReference<>(), new AtomicInteger(), "t1");
        McpExtension owned = new McpExtension(List.of(serverConfig), ignored -> ownedClient);
        assertEquals(ResourceOwnership.OWNED, owned.ownership());
        owned.close();
        assertTrue(ownedClosed.get());
    }

    /** Verifies bursts of {@code tools/list_changed} coalesce into a single version-bumping refresh. */
    @Test
    void toolsListChangedCoalescesBurstAndBumpsSnapshotVersion() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicReference<Runnable> listener = new AtomicReference<>();
        AtomicInteger listCalls = new AtomicInteger();
        AtomicReference<String> toolName = new AtomicReference<>("v1_tool");
        McpServerConfig serverConfig = new McpServerConfig(
                "dyn", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(2L), false, null);

        try (McpExtension extension = new McpExtension(
                List.of(serverConfig),
                ignored -> new McpClient() {
                    @Override
                    public void initialize(CancellationToken cancellation) {
                    }

                    @Override
                    public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                        listCalls.incrementAndGet();
                        return List.of(new McpToolDescriptor(
                                toolName.get(), "Dynamic tool", JsonObject.empty()));
                    }

                    @Override
                    public McpCallResult callTool(
                            String name, JsonObject arguments, CancellationToken cancellation) {
                        return new McpCallResult(List.of(), false, JsonObject.empty());
                    }

                    @Override
                    public AutoCloseable onToolsListChanged(Runnable callback) {
                        listener.set(callback);
                        return () -> listener.compareAndSet(callback, null);
                    }

                    @Override
                    public McpServerStatus probe(CancellationToken cancellation) {
                        return new McpServerStatus(
                                "dyn", serverConfig.endpoint(), true, 1, null, Instant.now());
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                },
                ResourceOwnership.OWNED,
                null,
                Duration.ofMillis(60L))) {
            ExtensionSnapshot initial = extension.snapshot();
            assertEquals(1L, initial.version());
            assertEquals("mcp_dyn_v1_tool", initial.tools().getFirst().definition().name());
            assertEquals(1, listCalls.get());

            toolName.set("v2_tool");
            Runnable callback = listener.get();
            for (int index = 0; index < 5; index++) {
                callback.run();
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
            while (extension.version() < 2L && System.nanoTime() < deadline) {
                Thread.sleep(15L);
            }
            ExtensionSnapshot updated = extension.snapshot();
            assertEquals(2L, updated.version());
            assertEquals("mcp_dyn_v2_tool", updated.tools().getFirst().definition().name());
            assertEquals(2, listCalls.get());
            assertEquals(2L, extension.catalogSnapshot("dyn").orElseThrow().version());
        }
        assertTrue(closed.get());
    }

    /**
     * Verifies {@code tools/list_changed} propagates through {@code onSnapshotChanged} so
     * {@link ExtensionRegistry} publishes refreshed catalogs for new turns while keeping frozen
     * snapshots captured earlier intact.
     */
    @Test
    void snapshotChangedPropagatesToExtensionRegistryWithoutMutatingFrozenCatalogs()
            throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicReference<Runnable> listChanged = new AtomicReference<>();
        AtomicReference<String> toolName = new AtomicReference<>("v1");
        McpServerConfig serverConfig = new McpServerConfig(
                "reg", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(2L), false, null);

        McpExtension extension = new McpExtension(
                List.of(serverConfig),
                ignored -> new McpClient() {
                    @Override
                    public void initialize(CancellationToken cancellation) {
                    }

                    @Override
                    public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                        return List.of(new McpToolDescriptor(
                                toolName.get(), "Dynamic tool", JsonObject.empty()));
                    }

                    @Override
                    public McpCallResult callTool(
                            String name, JsonObject arguments, CancellationToken cancellation) {
                        return new McpCallResult(List.of(), false, JsonObject.empty());
                    }

                    @Override
                    public AutoCloseable onToolsListChanged(Runnable callback) {
                        listChanged.set(callback);
                        return () -> listChanged.compareAndSet(callback, null);
                    }

                    @Override
                    public McpServerStatus probe(CancellationToken cancellation) {
                        return new McpServerStatus(
                                "reg", serverConfig.endpoint(), true, 1, null, Instant.now());
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                },
                ResourceOwnership.OWNED,
                null,
                Duration.ofMillis(30L));

        ExtensionRegistry registry = new ExtensionRegistry();
        registry.register(extension);
        ExtensionRegistry.CatalogView frozenTurnView = registry.currentView();
        ToolCatalog frozenCatalog = registry.mergeToolCatalog(new ToolCatalog().freeze(), frozenTurnView);
        assertEquals("mcp_reg_v1", frozenCatalog.tools().getFirst().definition().name());

        toolName.set("v2");
        listChanged.get().run();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L);
        while (registry.findSnapshot("mcp").orElseThrow().version() < 2L
                && System.nanoTime() < deadline) {
            Thread.sleep(15L);
        }
        assertEquals(2L, registry.findSnapshot("mcp").orElseThrow().version());
        ToolCatalog refreshedCatalog = registry.currentToolCatalog(new ToolCatalog().freeze());
        assertEquals("mcp_reg_v2", refreshedCatalog.tools().getFirst().definition().name());
        assertEquals("mcp_reg_v1", frozenCatalog.tools().getFirst().definition().name());

        registry.closeOwned();
        assertTrue(closed.get());
    }

    /** Verifies HTTP-default constructors reject stdio before per-server factory isolation. */
    @Test
    void httpDefaultConstructorsRejectStdioUpFront() {
        McpServerConfig config = McpServerConfig.stdio("local");

        JaException varargs = assertThrows(
                JaException.class, () -> new McpExtension(config));
        JaException list = assertThrows(
                JaException.class, () -> new McpExtension(List.of(config)));
        JaException threeArg = assertThrows(
                JaException.class,
                () -> new McpExtension(
                        List.of(config),
                        McpCredentialResolver.empty(),
                        ExecutionTraceBridge.noop()));

        for (JaException error : List.of(varargs, list, threeArg)) {
            assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
            assertEquals(
                    "MCP stdio endpoint cannot be used with new McpExtension(McpServerConfig...); "
                            + "use McpExtension.stdio(...) or StdioMcpClient instead",
                    error.getMessage());
        }
    }

    /** Creates a minimal stub MCP client for ownership and snapshot tests. */
    private static McpClient stubClient(
            AtomicBoolean closed,
            AtomicReference<Runnable> listener,
            AtomicInteger listCalls,
            String toolName) {
        return new McpClient() {
            @Override
            public void initialize(CancellationToken cancellation) {
            }

            @Override
            public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
                listCalls.incrementAndGet();
                return List.of(new McpToolDescriptor(toolName, "Stub", JsonObject.empty()));
            }

            @Override
            public McpCallResult callTool(
                    String name, JsonObject arguments, CancellationToken cancellation) {
                return new McpCallResult(List.of(), false, JsonObject.empty());
            }

            @Override
            public AutoCloseable onToolsListChanged(Runnable callback) {
                listener.set(callback);
                return () -> listener.compareAndSet(callback, null);
            }

            @Override
            public McpServerStatus probe(CancellationToken cancellation) {
                return new McpServerStatus(
                        "srv", URI.create("http://localhost/mcp"), true, 1, null, Instant.now());
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
    }
}
