/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.application;

import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.accepted;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.config;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.initializeResult;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.json;
import static io.github.kongweiguang.ja.mcp.support.McpTestSupport.toolsResult;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpServerStatus;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies that optional MCP server failures remain isolated and observable.
 *
 * @author kongweiguang
 */
class McpExtensionResilienceTest {
    private MockWebServer healthyServer;
    private MockWebServer slowServer;

    /** Starts independent healthy and slow servers for the degradation scenario. */
    @BeforeEach
    void startServers() throws Exception {
        healthyServer = new MockWebServer();
        slowServer = new MockWebServer();
        healthyServer.start();
        slowServer.start();
    }

    /** Stops both independent servers after the degradation scenario. */
    @AfterEach
    void stopServers() throws Exception {
        slowServer.shutdown();
        healthyServer.shutdown();
    }

    /** Verifies a timed-out server is diagnosed while the healthy server still contributes tools. */
    @Test
    void slowServerDoesNotBlockHealthyToolRegistration() {
        slowServer.enqueue(json(initializeResult(1), "slow-session")
                .setBodyDelay(500, TimeUnit.MILLISECONDS));
        healthyServer.enqueue(json(initializeResult(1), "healthy-session"));
        healthyServer.enqueue(accepted());
        healthyServer.enqueue(json(toolsResult(2, "echo"), null));
        McpServerConfig slow = config(slowServer, "slow", Duration.ofMillis(100), false);
        McpServerConfig healthy = config(healthyServer, "healthy", Duration.ofSeconds(2), false);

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
                config(slowServer, "unauthorized", Duration.ofSeconds(2), false);

        try (McpExtension extension = new McpExtension(List.of(unauthorized))) {
            McpServerStatus status = extension.refresh().getFirst();

            assertFalse(status.available());
            assertEquals("MCP server HTTP 401 authentication failed", status.errorMessage());
            assertFalse(status.errorMessage().contains("secret-xyz"));
            assertFalse(status.errorMessage().contains("sk-live-secret123"));
        }
    }
}
