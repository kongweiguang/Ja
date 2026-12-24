/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.mcp.transport.McpEndpointPolicy;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.Set;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.TextContent;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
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

    /** Verifies 1.0 request context, credential resolver, catalog snapshot, resource, and prompt contracts. */
    @Test
    void v1DomainContractsValidateAndSnapshotDefensively() {
        McpRequestContext systemCtx = McpRequestContext.of("srv");
        assertEquals("srv", systemCtx.serverId());
        assertNull(systemCtx.sessionKey());
        assertTrue(systemCtx.effectiveTraceContext().isEmpty());
        assertThrows(JaException.class, () -> McpRequestContext.of(" "));

        SessionKey key = new SessionKey("t1", "u1", "s1");
        TraceContext trace = new TraceContext(
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", null, Map.of());
        McpRequestContext fullCtx = new McpRequestContext("srv", key, trace);
        assertEquals(key, fullCtx.sessionKey());
        assertEquals(trace, fullCtx.effectiveTraceContext());

        assertTrue(McpCredentialResolver.empty().resolveHeaders(fullCtx).isEmpty());
        Map<String, String> mutableHeaders = new LinkedHashMap<>();
        mutableHeaders.put("Authorization", "Bearer a");
        McpCredentialResolver resolver = McpCredentialResolver.staticHeaders(mutableHeaders);
        mutableHeaders.put("Authorization", "Bearer mutated");
        assertEquals("Bearer a", resolver.resolveHeaders(fullCtx).get("Authorization"));

        List<McpToolDescriptor> mutableTools = new ArrayList<>();
        mutableTools.add(new McpToolDescriptor("echo", null, JsonObject.empty()));
        McpCatalogSnapshot snapshot = new McpCatalogSnapshot("srv", 1L, mutableTools, Instant.now());
        mutableTools.clear();
        assertEquals(1, snapshot.tools().size());
        assertThrows(
                JaException.class,
                () -> new McpCatalogSnapshot("srv", -1L, List.of(), Instant.now()));

        McpResourceDescriptor resource = new McpResourceDescriptor("file:///a.txt", null, null, "text/plain");
        assertEquals("file:///a.txt", resource.name());
        assertEquals("", resource.description());
        McpResourceContent textResource = new McpResourceContent("file:///a.txt", "text/plain", "hi", null);
        assertTrue(textResource.isText());
        assertFalse(textResource.isBinary());
        assertThrows(
                JaException.class,
                () -> new McpResourceContent("file:///a.txt", "text/plain", null, null));

        McpPromptDescriptor prompt = new McpPromptDescriptor(
                "sum", null, List.of(new McpPromptDescriptor.Argument("topic", null, true)));
        assertEquals(1, prompt.arguments().size());
        McpPromptResult promptResult = new McpPromptResult(
                null, List.of(new McpPromptResult.PromptMessage("user", List.of(TextContent.of("hi")))));
        assertEquals("", promptResult.description());
        assertEquals(1, promptResult.messages().size());
    }

    /** Verifies {@code toString()} prints header names only and redacts header and URI secrets. */
    @Test
    void serverConfigToStringRedactsHeaderValues() {
        McpServerConfig config = new McpServerConfig(
                "billing",
                URI.create("https://svc-user:uri-secret-pass@mcp.example.com:8443/rpc?token=uri-secret-token&v=1"),
                Map.of("Authorization", "Bearer sk-super-secret-value", "X-Api-Key", "top-secret-key"),
                Duration.ofSeconds(15),
                true,
                "bill");

        String rendered = config.toString();
        assertTrue(rendered.contains("Authorization"));
        assertTrue(rendered.contains("X-Api-Key"));
        assertTrue(rendered.contains("https://[redacted]@mcp.example.com:8443/rpc?[redacted]"));
        assertFalse(rendered.contains("sk-super-secret-value"));
        assertFalse(rendered.contains("top-secret-key"));
        assertFalse(rendered.contains("Bearer"));
        assertFalse(rendered.contains("svc-user"));
        assertFalse(rendered.contains("uri-secret-pass"));
        assertFalse(rendered.contains("uri-secret-token"));
        assertFalse(rendered.contains("token="));

        McpServerConfig withFragment = new McpServerConfig(
                "billing",
                URI.create("https://user:pass@host/path?token=abc#secret-frag"),
                Map.of(),
                Duration.ofSeconds(15),
                true,
                "bill");
        String fragmentRendered = withFragment.toString();
        assertTrue(fragmentRendered.contains("https://[redacted]@host/path?[redacted]#[redacted]"));
        assertFalse(fragmentRendered.contains("user"));
        assertFalse(fragmentRendered.contains("pass"));
        assertFalse(fragmentRendered.contains("abc"));
        assertFalse(fragmentRendered.contains("secret-frag"));

        McpServerConfig fragmentOnly = new McpServerConfig(
                "billing",
                URI.create("https://host/path#only-frag"),
                Map.of(),
                Duration.ofSeconds(15),
                true,
                "bill");
        String fragmentOnlyRendered = fragmentOnly.toString();
        assertTrue(fragmentOnlyRendered.contains("https://host/path#[redacted]"));
        assertFalse(fragmentOnlyRendered.contains("only-frag"));
    }

    /** Verifies stdio ids stay opaque, UTF-8 encoded, and clearly rejected by HTTP policy. */
    @Test
    void stdioConfigurationEncodesOpaqueIdentityAndValidatesIds() {
        McpServerConfig config = McpServerConfig.stdio(
                "a b/中文?#!@%:~", Duration.ofSeconds(7L), false, "local");

        assertEquals("stdio", config.endpoint().getScheme());
        assertTrue(config.endpoint().isOpaque());
        assertEquals(
                "stdio:a%20b%2F%E4%B8%AD%E6%96%87%3F%23%21%40%25%3A~",
                config.endpoint().toString());
        assertEquals(Duration.ofSeconds(7L), config.timeout());
        assertFalse(config.requiresApproval());
        assertEquals("local", config.toolPrefix());
        assertTrue(config.headers().isEmpty());

        McpServerConfig defaults = McpServerConfig.stdio("AZaz09-._~");
        assertEquals("stdio:AZaz09-._~", defaults.endpoint().toString());
        assertEquals(McpServerConfig.DEFAULT_TIMEOUT, defaults.timeout());
        assertTrue(defaults.requiresApproval());
        assertNull(defaults.toolPrefix());

        JaException nullId = assertThrows(JaException.class, () -> McpServerConfig.stdio(null));
        JaException blankId = assertThrows(JaException.class, () -> McpServerConfig.stdio(" "));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, nullId.errorCode());
        assertEquals(JaErrorCode.INVALID_ARGUMENT, blankId.errorCode());

        JaException rejected = assertThrows(
                JaException.class,
                () -> McpEndpointPolicy.allowAbsoluteHttp().validate(config.endpoint()));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, rejected.errorCode());
        assertEquals(
                "MCP stdio endpoint cannot be used with StreamableHttpMcpClient; "
                        + "use McpExtension.stdio(...) or StdioMcpClient instead",
                rejected.getMessage());
    }

    /** Verifies host allowlist and private-address SSRF guards reject disallowed endpoints. */
    @Test
    void endpointPolicyEnforcesAllowlistAndPrivateAddressRejection() {
        McpEndpointPolicy allowlist = McpEndpointPolicy.allowHosts(Set.of("mcp.example.com"));
        allowlist.validate(URI.create("https://MCP.EXAMPLE.COM/api"));
        assertThrows(JaException.class, () -> allowlist.validate(URI.create("https://evil.example.org/api")));
        assertThrows(JaException.class, () -> allowlist.validate(URI.create("file:///etc/passwd")));

        McpEndpointPolicy publicOnly = McpEndpointPolicy.rejectPrivateAddresses();
        assertThrows(JaException.class, () -> publicOnly.validate(URI.create("http://localhost:8080/mcp")));
        assertThrows(JaException.class, () -> publicOnly.validate(URI.create("http://127.0.0.1:8080/mcp")));
        assertThrows(JaException.class, () -> publicOnly.validate(URI.create("http://169.254.169.254/latest")));
        assertThrows(JaException.class, () -> publicOnly.validate(URI.create("http://10.0.0.5/mcp")));
        assertThrows(JaException.class, () -> publicOnly.validate(URI.create("http://192.168.1.10/mcp")));
        assertThrows(JaException.class, () -> publicOnly.validate(URI.create("http://100.64.0.1/mcp")));
    }
}
