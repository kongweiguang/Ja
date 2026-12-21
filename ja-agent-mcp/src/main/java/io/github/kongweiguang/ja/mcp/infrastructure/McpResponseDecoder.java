/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.mcp.domain.McpCallResult;
import io.github.kongweiguang.ja.mcp.domain.McpToolDescriptor;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Decodes MCP JSON-RPC envelopes and content without exposing Jackson or OkHttp types.
 *
 * @author kongweiguang
 */
final class McpResponseDecoder {
    private static final int MAX_ERROR_DIAGNOSTIC_CHARS = 256;

    private final JsonCodec codec;

    /** Creates a decoder using the same codec as the request writer. */
    McpResponseDecoder(JsonCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Decodes one buffered JSON or SSE response and selects the response matching the request id. */
    JsonObject decode(HttpResponseSpec response, long requestId) {
        Objects.requireNonNull(response, "response");
        String contentType = response.header("Content-Type");
        String mimeType = mimeType(contentType);
        if ("text/event-stream".equals(mimeType)
                || contentType == null && looksLikeSse(response.body())) {
            return decodeSse(response.body(), requestId);
        }
        if (contentType == null
                || "application/json".equals(mimeType)
                || mimeType != null && mimeType.endsWith("+json")) {
            return decodeJson(response.body(), requestId);
        }
        throw JaException.protocolError("Unsupported MCP response Content-Type: " + contentType);
    }

    /** Extracts an object result or rejects a malformed successful JSON-RPC response. */
    JsonObject resultObject(JsonObject response, String method) {
        JsonValue result = response.get("result");
        if (!(result instanceof JsonObject object)) {
            throw JaException.protocolError("MCP " + method + " response is missing an object result");
        }
        return object;
    }

    /** Reads an optional string while distinguishing an absent value from a wrong JSON type. */
    String optionalString(JsonObject object, String field) {
        JsonValue value = object.get(field);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw JaException.protocolError("MCP field '" + field + "' must be a string");
    }

    /** Converts one advertised tool into the domain descriptor. */
    McpToolDescriptor toolDescriptor(JsonValue value) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("MCP tools/list contains a non-object tool");
        }
        String name = requiredString(object, "name");
        if (name.isBlank()) {
            throw JaException.protocolError("MCP tools/list contains a blank tool name");
        }
        String description = optionalString(object, "description");
        JsonValue schema = object.get("inputSchema");
        if (!(schema instanceof JsonObject inputSchema)) {
            throw JaException.protocolError("MCP tool '" + name + "' is missing an object inputSchema");
        }
        return new McpToolDescriptor(name, description, inputSchema);
    }

    /**
     * Converts a tools/call result into model content and bounded metadata without retaining raw payloads.
     *
     * <p>The original MCP result object may contain Base64 image or embedded resource bodies; projecting
     * it immediately prevents those bodies from flowing into ToolResult details, SSE frames, or logs.
     */
    McpCallResult callResult(JsonObject result, String serverId, String toolName) {
        List<ContentBlock> content = new ArrayList<>();
        JsonValue contentValue = result.get("content");
        if (contentValue != null && !(contentValue instanceof JsonNull)) {
            if (!(contentValue instanceof JsonArray array)) {
                throw JaException.protocolError("MCP tools/call content must be an array");
            }
            for (JsonValue block : array.values()) {
                content.add(contentBlock(block));
            }
        }
        if (content.isEmpty() && result.containsKey("structuredContent")) {
            JsonValue structured = result.get("structuredContent");
            if (structured != null) {
                content.add(TextContent.of(codec.toJson(structured)));
            }
        }
        boolean isError = optionalBoolean(result, "isError");
        JsonObject metadata = McpCallResult.safeDetails(serverId, toolName, isError, content);
        return new McpCallResult(content, isError, metadata);
    }

    /** Compatibility helper that projects metadata with empty server and tool identity. */
    McpCallResult callResult(JsonObject result) {
        return callResult(result, "", "");
    }

    /** Returns a MIME type without parameters, normalized for case-insensitive comparison. */
    private static String mimeType(String contentType) {
        if (contentType == null) {
            return null;
        }
        int separator = contentType.indexOf(';');
        return (separator < 0 ? contentType : contentType.substring(0, separator))
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    /** Recognizes an SSE body when a permissive server omits its Content-Type header. */
    private static boolean looksLikeSse(String body) {
        String trimmed = body == null ? "" : body.stripLeading();
        return trimmed.startsWith("data:") || trimmed.startsWith("event:") || trimmed.startsWith(":");
    }

    /** Parses a JSON response or a top-level JSON-RPC batch response. */
    private JsonObject decodeJson(String body, long requestId) {
        if (body == null || body.isBlank()) {
            throw JaException.protocolError("MCP server returned an empty response for request " + requestId);
        }
        JsonValue payload = codec.parse(body);
        JsonObject response = matchingResponse(payload, requestId);
        if (response == null) {
            throw JaException.protocolError("MCP response did not contain request id " + requestId);
        }
        return response;
    }

    /** Parses SSE data lines according to the event-stream line and multiline-data rules. */
    private JsonObject decodeSse(String body, long requestId) {
        McpSseParser parser = new McpSseParser();
        List<McpSseParser.Event> events = new ArrayList<>();
        String[] lines = (body == null ? "" : body).split("\\r\\n|\\r|\\n", -1);
        for (String line : lines) {
            McpSseParser.Event event = parser.accept(line);
            if (event != null) {
                events.add(event);
            }
        }
        McpSseParser.Event tail = parser.finish();
        if (tail != null) {
            events.add(tail);
        }
        for (McpSseParser.Event event : events) {
            if (!event.eventType().isEmpty() && !"message".equals(event.eventType())) {
                continue;
            }
            if (event.data().isBlank()) {
                continue;
            }
            JsonObject response = matchingResponse(codec.parse(event.data()), requestId);
            if (response != null) {
                return response;
            }
        }
        throw JaException.protocolError("MCP SSE stream ended without a response for request " + requestId);
    }

    /** Finds a correlated response in a single object or batch, ignoring unrelated stream messages. */
    private JsonObject matchingResponse(JsonValue payload, long requestId) {
        if (payload instanceof JsonArray array) {
            for (JsonValue item : array.values()) {
                JsonObject matched = matchingResponseOrNull(item, requestId);
                if (matched != null) {
                    return matched;
                }
            }
            return null;
        }
        return matchingResponseOrNull(payload, requestId);
    }

    /** Returns a matching response, maps its JSON-RPC error, or returns null for unrelated messages. */
    private JsonObject matchingResponseOrNull(JsonValue payload, long requestId) {
        if (!(payload instanceof JsonObject object)) {
            return null;
        }
        boolean hasResult = object.containsKey("result");
        boolean hasError = object.containsKey("error");
        if (!hasResult && !hasError) {
            return null;
        }
        if (!(object.get("jsonrpc") instanceof JsonString version) || !"2.0".equals(version.value())) {
            throw JaException.protocolError("MCP response is not a JSON-RPC 2.0 message");
        }
        if (hasResult && hasError) {
            throw JaException.protocolError("MCP JSON-RPC response contains both result and error");
        }
        JsonValue id = object.get("id");
        boolean correlated = idMatches(id, requestId);
        if (!correlated && !(hasError && id == null)) {
            return null;
        }
        if (hasError) {
            throw jsonRpcError(object.get("error"));
        }
        if (!hasResult) {
            throw JaException.protocolError("MCP JSON-RPC response contains neither result nor error");
        }
        return object;
    }

    /** Compares numeric ids and their string representation without losing integer precision. */
    static boolean idMatches(JsonValue id, long requestId) {
        if (id instanceof JsonNumber number) {
            return number.value().compareTo(BigDecimal.valueOf(requestId)) == 0;
        }
        return id instanceof JsonString string && string.value().equals(Long.toString(requestId));
    }

    /** Maps a JSON-RPC error object to the shared five-character protocol failure model. */
    private JaException jsonRpcError(JsonValue value) {
        if (!(value instanceof JsonObject error)) {
            throw JaException.protocolError("MCP JSON-RPC error is not an object");
        }
        JsonValue codeValue = error.get("code");
        if (!(codeValue instanceof JsonNumber number)) {
            throw JaException.protocolError("MCP JSON-RPC error is missing a numeric code");
        }
        final int code;
        try {
            code = number.value().intValueExact();
        } catch (ArithmeticException exception) {
            throw JaException.protocolError("MCP JSON-RPC error code is not an exact integer", exception);
        }
        String rawMessage = requiredString(error, "message");
        String message = SensitiveDataSanitizer.sanitizeDiagnostic(
                rawMessage, MAX_ERROR_DIAGNOSTIC_CHARS);
        StringBuilder diagnostic = new StringBuilder("MCP JSON-RPC error ")
                .append(code)
                .append(": ")
                .append(message);
        JsonValue data = error.get("data");
        if (data != null) {
            String rendered = SensitiveDataSanitizer.sanitizeDiagnostic(
                    codec.toJson(data), MAX_ERROR_DIAGNOSTIC_CHARS);
            diagnostic.append("; data=").append(rendered);
        }
        return JaException.of(
                JaErrorCode.PROTOCOL_ERROR, false, null, null, diagnostic.toString(), null);
    }

    /** Converts one MCP content block, using text placeholders for types the shared AI union cannot represent. */
    private ContentBlock contentBlock(JsonValue value) {
        if (!(value instanceof JsonObject block)) {
            throw JaException.protocolError("MCP content block must be an object");
        }
        String type = requiredString(block, "type");
        return switch (type) {
            case "text" -> TextContent.of(requiredString(block, "text"));
            case "image" -> new ImageContent(
                    requiredString(block, "data"), requiredString(block, "mimeType"));
            case "audio" -> TextContent.of("[audio " + optionalString(block, "mimeType") + " omitted]");
            case "resource_link" -> resourceLink(block);
            case "resource" -> embeddedResource(block);
            default -> TextContent.of("[unsupported MCP content " + type + "]");
        };
    }

    /** Renders a resource link as model-readable text because the shared content union has no link variant. */
    private ContentBlock resourceLink(JsonObject block) {
        String uri = requiredString(block, "uri");
        String name = optionalString(block, "name");
        return TextContent.of((name == null || name.isBlank() ? uri : name) + ": " + uri);
    }

    /** Converts embedded text and image resources and safely describes unsupported binary resources. */
    private ContentBlock embeddedResource(JsonObject block) {
        JsonValue value = block.get("resource");
        if (!(value instanceof JsonObject resource)) {
            throw JaException.protocolError("MCP embedded resource is missing its resource object");
        }
        String uri = optionalString(resource, "uri");
        String mimeType = optionalString(resource, "mimeType");
        JsonValue text = resource.get("text");
        if (text instanceof JsonString string) {
            return TextContent.of(string.value());
        }
        JsonValue blob = resource.get("blob");
        if (blob instanceof JsonString string) {
            if (mimeType != null && mimeType.toLowerCase(Locale.ROOT).startsWith("image/")) {
                return new ImageContent(string.value(), mimeType);
            }
            return TextContent.of("[binary resource " + uri + " (" + mimeType + ") omitted]");
        }
        throw JaException.protocolError("MCP embedded resource contains neither text nor blob");
    }

    /** Reads a required string and reports malformed upstream data as a protocol failure. */
    private static String requiredString(JsonObject object, String field) {
        JsonValue value = object.get(field);
        if (!(value instanceof JsonString string)) {
            throw JaException.protocolError("MCP field '" + field + "' must be a string");
        }
        return string.value();
    }

    /** Reads an optional boolean with a false default as required by MCP CallToolResult. */
    private static boolean optionalBoolean(JsonObject object, String field) {
        JsonValue value = object.get(field);
        if (value == null || value instanceof JsonNull) {
            return false;
        }
        if (value instanceof JsonBoolean bool) {
            return bool.value();
        }
        throw JaException.protocolError("MCP field '" + field + "' must be a boolean");
    }
}
