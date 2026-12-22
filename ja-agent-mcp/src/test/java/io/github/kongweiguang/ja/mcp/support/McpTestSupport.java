/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.support;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

/**
 * Shared deterministic MockWebServer fixtures for the MCP module tests.
 *
 * @author kongweiguang
 */
public final class McpTestSupport {
    /** Codec shared by fixtures and assertions. */
    public static final JsonCodec CODEC = new JacksonJsonCodec();

    /** Prevents instantiation of this fixture holder. */
    private McpTestSupport() {
    }

    /** Creates a configuration targeting the server's /mcp endpoint. */
    public static McpServerConfig config(
            MockWebServer server, String id, Duration timeout, boolean requiresApproval) {
        return new McpServerConfig(
                id,
                URI.create(server.url("/mcp").toString()),
                Map.of("X-Test-Tenant", "mcp-test"),
                timeout,
                requiresApproval,
                null);
    }

    /** Creates a JSON response with an optional MCP session header. */
    public static MockResponse json(String body, String sessionId) {
        MockResponse response = new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(body);
        if (sessionId != null) {
            response.setHeader("Mcp-Session-Id", sessionId);
        }
        return response;
    }

    /** Creates a finite SSE response with an optional MCP session header. */
    public static MockResponse sse(String body, String sessionId) {
        MockResponse response = new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream; charset=utf-8")
                .setBody(body);
        if (sessionId != null) {
            response.setHeader("Mcp-Session-Id", sessionId);
        }
        return response;
    }

    /** Creates the empty acknowledgement required for an initialized notification. */
    public static MockResponse accepted() {
        return new MockResponse().setResponseCode(202);
    }

    /** Builds a valid initialize result with the requested JSON-RPC id. */
    public static String initializeResult(long id) {
        return envelope(id, JsonObject.builder()
                .put("protocolVersion", "2025-03-26")
                .put("capabilities", JsonObject.empty())
                .put("serverInfo", JsonObject.builder()
                        .put("name", "mock-server")
                        .put("version", "1.0.0")
                        .build())
                .build());
    }

    /** Builds a one-tool tools/list result with a string text argument. */
    public static String toolsResult(long id, String toolName) {
        return toolsPageResult(id, toolName, null);
    }

    /** Builds a one-tool tools/list page with an optional continuation cursor. */
    public static String toolsPageResult(long id, String toolName, String nextCursor) {
        JsonObject tool = JsonObject.builder()
                .put("name", toolName)
                .put("description", "Echo text through MCP")
                .put("inputSchema", schema())
                .build();
        JsonObject.Builder result = JsonObject.builder().put("tools", JsonArray.of(tool));
        if (nextCursor != null) {
            result.put("nextCursor", nextCursor);
        }
        return envelope(id, result.build());
    }

    /** Builds a successful tools/call result containing text and structured content. */
    public static String callResult(long id, String text) {
        return callResult(id, text, false);
    }

    /** Builds a tools/call result with an explicit tool-level error flag. */
    public static String callResult(long id, String text, boolean isError) {
        JsonObject content = JsonObject.builder()
                .put("type", "text")
                .put("text", text)
                .build();
        return envelope(id, JsonObject.builder()
                .put("content", JsonArray.of(content))
                .put("structuredContent", JsonObject.builder().put("value", text).build())
                .put("isError", isError)
                .build());
    }

    /** Wraps one JSON-RPC payload in a specification-shaped SSE message event. */
    public static String sseEvent(String payload) {
        return "event: message\ndata: " + payload + "\n\n";
    }

    /** Takes one request with a bounded test wait and preserves interruption. */
    public static RecordedRequest takeRequest(MockWebServer server) {
        try {
            RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
            if (request == null) {
                throw new AssertionError("Timed out waiting for MockWebServer request");
            }
            return request;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for MockWebServer request", error);
        }
    }

    /** Parses a recorded request body as a domain JSON object. */
    public static JsonObject requestJson(RecordedRequest request) {
        return CODEC.parseObject(request.getBody().readUtf8());
    }

    /** Returns the permissive object schema used by the echo tool. */
    public static JsonObject schema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("text", JsonObject.builder().put("type", "string").build())
                        .build())
                .put("required", JsonArray.of(JsonString.of("text")))
                .put("additionalProperties", false)
                .build();
    }

    /** Concatenates visible text from a persisted core tool result. */
    public static String text(ToolResultMessage message) {
        StringBuilder text = new StringBuilder();
        message.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }

    /** Builds a JSON-RPC success envelope around a result object. */
    public static String envelope(long id, JsonObject result) {
        return CODEC.toJson(JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", result)
                .build());
    }

    /** Builds a resources/list page with an optional continuation cursor. */
    public static String resourcesPageResult(long id, String uri, String name, String nextCursor) {
        JsonObject resource = JsonObject.builder()
                .put("uri", uri)
                .put("name", name)
                .put("description", "Sample resource")
                .put("mimeType", "text/plain")
                .build();
        JsonObject.Builder result = JsonObject.builder().put("resources", JsonArray.of(resource));
        if (nextCursor != null) {
            result.put("nextCursor", nextCursor);
        }
        return envelope(id, result.build());
    }

    /** Builds a textual resources/read result. */
    public static String resourceReadTextResult(long id, String uri, String mimeType, String text) {
        JsonObject content = JsonObject.builder()
                .put("uri", uri)
                .put("mimeType", mimeType)
                .put("text", text)
                .build();
        return envelope(id, JsonObject.builder().put("contents", JsonArray.of(content)).build());
    }

    /** Builds a binary resources/read result. */
    public static String resourceReadBlobResult(long id, String uri, String mimeType, String blobBase64) {
        JsonObject content = JsonObject.builder()
                .put("uri", uri)
                .put("mimeType", mimeType)
                .put("blob", blobBase64)
                .build();
        return envelope(id, JsonObject.builder().put("contents", JsonArray.of(content)).build());
    }

    /** Builds a prompts/list page with an optional continuation cursor. */
    public static String promptsPageResult(long id, String name, String nextCursor) {
        JsonObject argument = JsonObject.builder()
                .put("name", "topic")
                .put("description", "Topic to summarize")
                .put("required", true)
                .build();
        JsonObject prompt = JsonObject.builder()
                .put("name", name)
                .put("description", "Summarize a topic")
                .put("arguments", JsonArray.of(argument))
                .build();
        JsonObject.Builder result = JsonObject.builder().put("prompts", JsonArray.of(prompt));
        if (nextCursor != null) {
            result.put("nextCursor", nextCursor);
        }
        return envelope(id, result.build());
    }

    /** Builds a prompts/get result containing one user text message. */
    public static String promptGetResult(long id, String description, String text) {
        JsonObject message = JsonObject.builder()
                .put("role", "user")
                .put("content", JsonObject.builder()
                        .put("type", "text")
                        .put("text", text)
                        .build())
                .build();
        return envelope(id, JsonObject.builder()
                .put("description", description)
                .put("messages", JsonArray.of(message))
                .build());
    }

    /** Builds a JSON-RPC {@code notifications/tools/list_changed} notification payload. */
    public static String toolsListChangedNotification() {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}";
    }
}
