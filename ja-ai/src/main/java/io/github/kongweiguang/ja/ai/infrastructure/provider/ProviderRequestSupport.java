/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.JsonLocation;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared protocol mapping helpers with strict upstream type checks and explicit tool parse failures.
 *
 * @author kongweiguang
 */
final class ProviderRequestSupport {
    /** Prevents instantiation of this static support class. */
    private ProviderRequestSupport() {
    }

    /** Returns a nullable string field or rejects an upstream type mismatch as C0200. */
    static String string(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw wrongType(key, "string");
    }

    /** Returns a nullable object field or rejects an upstream type mismatch. */
    static JsonObject object(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonObject nested) {
            return nested;
        }
        throw wrongType(key, "object");
    }

    /** Returns a nullable array field or rejects an upstream type mismatch. */
    static JsonArray array(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonArray array) {
            return array;
        }
        throw wrongType(key, "array");
    }

    /** Returns a nullable boolean field or rejects an upstream type mismatch. */
    static Boolean bool(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonBoolean bool) {
            return bool.value();
        }
        throw wrongType(key, "boolean");
    }

    /** Returns a long field, defaulting absent and JSON null values to zero. */
    static long longValue(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return 0;
        }
        if (value instanceof JsonNumber number) {
            try {
                return number.value().longValueExact();
            } catch (ArithmeticException error) {
                throw new JaException(
                        io.github.kongweiguang.ja.ai.domain.error.JaErrorCode.PROTOCOL_ERROR,
                        false,
                        null,
                        null,
                        "Upstream field '" + key + "' is not an exact long",
                        error);
            }
        }
        throw wrongType(key, "number");
    }

    /** Returns an array element as an object with strict type checking. */
    static JsonObject objectAt(JsonArray array, int index) {
        JsonValue value = array.get(index);
        if (value instanceof JsonObject object) {
            return object;
        }
        throw wrongType("[" + index + "]", "object");
    }

    /** Concatenates visible text blocks for providers accepting plain string content. */
    static String text(List<ContentBlock> content) {
        StringBuilder text = new StringBuilder();
        content.stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }

    /** Renders base system content and non-null named sections in insertion order. */
    static String renderSystem(SystemMessage message) {
        StringBuilder rendered = new StringBuilder(message.content());
        message.sections().forEach((name, section) -> {
            if (section != null) {
                if (!rendered.isEmpty()) {
                    rendered.append("\n\n");
                }
                rendered.append(section);
            }
        });
        return rendered.toString();
    }

    /** Merges compatibility and per-request headers in ascending override order. */
    static Map<String, String> headers(
            CompletionRequest request, CompatibilityProfile compatibility) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.putAll(compatibility.extraHeaders());
        headers.putAll(request.headers());
        return headers;
    }

    /** Merges arbitrary vendor body extensions last using the codec port, not Jackson types. */
    static void applyExtraBody(
            JsonObject.Builder builder,
            CompatibilityProfile compatibility,
            JsonCodec codec) {
        compatibility.extraBodyParams().forEach((key, value) -> builder.put(key, jsonValue(value, codec)));
    }

    /** Converts an extension value through the codec SPI while preserving domain JSON values. */
    static JsonValue jsonValue(Object value, JsonCodec codec) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonValue jsonValue) {
            return jsonValue;
        }
        return codec.deserialize(codec.serialize(value), JsonValue.class);
    }

    /**
     * Parses complete tool arguments or returns a safe invalid-call diagnostic without raw JSON text.
     *
     * <p>Raw arguments may contain credentials, so failures only retain an error category, a parser
     * location when available, and the raw character length. Partial JSON is never returned as a valid
     * object, preventing accidental tool execution.
     */
    static ToolCall parseToolCall(String id, String name, String rawArguments, JsonCodec codec) {
        String raw = rawArguments == null ? "" : rawArguments;
        try {
            JsonValue parsed = codec.parse(raw);
            if (parsed instanceof JsonObject object) {
                return ToolCall.of(id, name, object);
            }
            return ToolCall.invalid(
                    id,
                    name,
                    "Invalid tool arguments: expected a JSON object (raw length=" + raw.length() + ")");
        } catch (JaException error) {
            return ToolCall.invalid(id, name, malformedArgumentsMessage(error, raw.length()));
        }
    }

    /** Builds a safe malformed-JSON summary from parser location metadata without echoing input text. */
    private static String malformedArgumentsMessage(JaException error, int rawLength) {
        JsonLocation location = jacksonLocation(error);
        if (location != null) {
            return "Malformed JSON object at line " + location.getLineNr()
                    + ", column " + location.getColumnNr()
                    + " (raw length=" + rawLength + ")";
        }
        return "Malformed JSON object (raw length=" + rawLength + ")";
    }

    /** Extracts Jackson source coordinates when the configured codec retained the original parse cause. */
    private static JsonLocation jacksonLocation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof JacksonException jackson && jackson.getLocation() != null) {
                return jackson.getLocation();
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return null;
    }

    /** Creates a consistent third-party protocol error for an upstream field type mismatch. */
    private static JaException wrongType(String key, String expected) {
        return JaException.protocolError("Upstream field '" + key + "' must be " + expected);
    }
}
