/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.mcp.application.McpToolAdapter;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Boundary tests for immutable domain values and deterministic adapter naming.
 *
 * @author kongweiguang
 */
class McpDomainModelTest {
    /** Verifies secure defaults, header snapshots, and timeout validation. */
    @Test
    void configurationIsSecureAndImmutable() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer test");
        McpServerConfig config = new McpServerConfig(
                "server",
                URI.create("http://localhost/mcp"),
                headers,
                Duration.ofSeconds(30),
                true,
                " ");
        headers.put("Authorization", "changed");

        McpServerConfig defaults = new McpServerConfig("defaults", URI.create("http://localhost/mcp"));
        assertTrue(defaults.requiresApproval());
        assertEquals(McpServerConfig.DEFAULT_TIMEOUT, defaults.timeout());
        assertTrue(config.requiresApproval());
        assertEquals(Duration.ofSeconds(30), config.timeout());
        assertEquals("Bearer test", config.headers().get("Authorization"));
        assertNull(config.toolPrefix());
        assertThrows(
                JaException.class,
                () -> new McpServerConfig(
                        "server",
                        URI.create("http://localhost/mcp"),
                        Map.of(),
                        Duration.ZERO,
                        true,
                        null));
    }

    /** Verifies default/custom prefixes and bounded deterministic names for long remote names. */
    @Test
    void toolNamesAreNamespacedAndBounded() {
        McpServerConfig defaultConfig = new McpServerConfig(
                "my-server", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(1), false, null);
        McpServerConfig customConfig = new McpServerConfig(
                "my-server", URI.create("http://localhost/mcp"), Map.of(), Duration.ofSeconds(1), false, "custom_");

        assertEquals("mcp_my_server_echo", McpToolAdapter.adaptedToolName(defaultConfig, "echo"));
        assertEquals("custom_echo", McpToolAdapter.adaptedToolName(customConfig, "echo"));
        String longName = McpToolAdapter.adaptedToolName(defaultConfig, "x".repeat(100));
        assertEquals(64, longName.length());
        assertEquals(longName, McpToolAdapter.adaptedToolName(defaultConfig, "x".repeat(100)));
    }

    /** Verifies call results cannot be changed through a caller-owned content list. */
    @Test
    void callResultTakesDefensiveContentSnapshot() {
        List<ContentBlock> content = new ArrayList<>();
        content.add(TextContent.of("before"));
        McpCallResult result = new McpCallResult(content, false, JsonObject.empty());
        content.clear();

        assertEquals(1, result.content().size());
        assertEquals("before", ((TextContent) result.content().getFirst()).text());
        assertThrows(UnsupportedOperationException.class, () -> result.content().add(TextContent.of("after")));
    }
}
