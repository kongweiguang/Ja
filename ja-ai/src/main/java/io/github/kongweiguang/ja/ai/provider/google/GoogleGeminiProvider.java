/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider.google;

import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.SystemMessage;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolChoice;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.spi.SseEvent;
import io.github.kongweiguang.ja.ai.http.ContextOverflowClassifier;
import io.github.kongweiguang.ja.ai.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.provider.AbstractStreamingProvider;
import io.github.kongweiguang.ja.ai.provider.AssistantMessageAccumulator;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import okhttp3.OkHttpClient;

/**
 * Native Google Gemini streaming SSE adapter using header-based authentication and pure domain JSON.
 *
 * <p>Credentials are always sent via {@code x-goog-api-key} and never placed in URL query strings,
 * ensuring access logs and exception diagnostics cannot leak API keys. Local request and JSON
 * helpers mirror the package-private support utilities in {@code infrastructure.provider} without
 * widening their visibility or exposing Jackson types outside {@link JsonCodec}.
 *
 * @author kongweiguang
 */
public final class GoogleGeminiProvider extends AbstractStreamingProvider {
    private static final String API_KEY_HEADER = "x-goog-api-key";
    private static final String PDF_MIME_TYPE = "application/pdf";
    private static final String SSE_DONE_MARKER = "[DONE]";

    private static final ModelCapabilities PROTOCOL_CEILING = new ModelCapabilities(
            true,
            true,
            true,
            true,
            Set.of(
                    MediaModality.TEXT,
                    MediaModality.IMAGE,
                    MediaModality.PDF,
                    MediaModality.TEXT_DOCUMENT),
            AttachmentLimits.defaults().allowedMimeTypes(),
            AttachmentLimits.defaults());

    private static final Set<String> PROTECTED_PROTOCOL_FIELDS = Set.of(
            "contents",
            "systemInstruction",
            "tools",
            "toolConfig",
            "generationConfig",
            "model",
            "messages",
            "input",
            "tool_choice",
            "response_format",
            "stream");

    private static final Set<String> UNSUPPORTED_SCHEMA_KEYS = Set.of(
            "$schema",
            "$id",
            "additionalProperties");

    /** Creates a Gemini provider with the default Jackson codec. */
    public GoogleGeminiProvider(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        super(transport, credentials, retryPolicy);
    }

    /** Creates a Gemini provider with explicit codec and strategy ports. */
    public GoogleGeminiProvider(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        super(transport, codec, credentials, retryPolicy);
    }

    /** Creates a Gemini provider around a caller-owned OkHttp client. */
    public GoogleGeminiProvider(
            OkHttpClient client, CredentialResolver credentials, RetryPolicy retryPolicy) {
        this(new OkHttpTransport(client), credentials, retryPolicy);
    }

    /** Returns the Google Gemini native protocol route identifier. */
    @Override
    public String api() {
        return ModelApi.GOOGLE_GEMINI;
    }

    /** Supports only routes targeting the native Google Gemini protocol. */
    @Override
    public boolean supports(ModelRef model) {
        return model != null && ModelApi.GOOGLE_GEMINI.equals(model.api());
    }

    /** Returns the Gemini protocol ceiling intersected with the route's declared model capabilities. */
    @Override
    public ModelCapabilities capabilities(ModelRef model) {
        if (model == null) {
            return ModelCapabilities.textOnly();
        }
        return PROTOCOL_CEILING.intersect(model.capabilities());
    }

    /** Rejects unsupported structured-output and attachment requests before credentials or HTTP traffic. */
    @Override
    protected void validateRequest(CompletionRequest request) {
        ModelCapabilities effective = capabilities(request.model());
        if (request.responseFormat() != null && !effective.nativeJsonSchema()) {
            throw JaException.invalidArgument(
                    "Model " + request.model().model()
                            + " does not support native JSON Schema response format");
        }
        for (Message message : request.messages()) {
            if (message instanceof UserMessage user) {
                validateAttachments(user.content(), effective, request);
            } else if (message instanceof ToolResultMessage result) {
                validateAttachments(result.content(), effective, request);
                rejectToolResultAttachments(result.content());
            }
        }
        new AttachmentPolicy(effective.attachmentLimits())
                .validate(request.messages(), effective);
    }

    /** Builds a Gemini streamGenerateContent request with header auth and sanitized schemas. */
    @Override
    protected HttpRequestSpec buildRequest(CompletionRequest request, String credential) {
        CompatibilityProfile compatibility = request.model().compatibility();
        List<JsonValue> systemParts = new ArrayList<>();
        addSystemPart(systemParts, request.systemPrompt());
        addSystemPart(systemParts, request.dynamicContextPrompt());

        List<JsonValue> contents = new ArrayList<>();
        for (Message message : request.messages()) {
            if (message instanceof SystemMessage system) {
                addSystemPart(systemParts, renderSystem(system));
            } else {
                contents.add(toContent(message));
            }
        }
        if (contents.isEmpty()) {
            throw JaException.invalidArgument("Gemini requires at least one non-system message");
        }

        JsonObject.Builder body = JsonObject.builder()
                .put("contents", new JsonArray(contents));
        if (!systemParts.isEmpty()) {
            body.put("systemInstruction", JsonObject.builder()
                    .put("parts", new JsonArray(systemParts))
                    .build());
        }
        if (!request.tools().isEmpty()) {
            body.put("tools", encodeTools(request.tools()));
        }
        JsonObject toolConfig = encodeToolConfig(request.toolChoice(), !request.tools().isEmpty());
        if (toolConfig != null) {
            body.put("toolConfig", toolConfig);
        }
        JsonObject generationConfig = encodeGenerationConfig(request);
        if (generationConfig != null) {
            body.put("generationConfig", generationConfig);
        }
        applyExtraBody(body, compatibility);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(API_KEY_HEADER, credential);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "text/event-stream");
        headers.putAll(compatibility.extraHeaders());
        headers.putAll(request.headers());

        URI endpoint = resolveEndpoint(request.model().endpoint());
        return HttpRequestSpec.post(endpoint, headers, codec().toJson(body.build()));
    }

    /** Creates fresh SSE parser state for one attempt sharing the logical message accumulator. */
    @Override
    protected StreamParser createParser(
            CompletionRequest request, AssistantMessageAccumulator accumulator) {
        return new GeminiParser(accumulator);
    }

    /**
     * Ensures {@code :streamGenerateContent} endpoints carry {@code alt=sse} exactly once without
     * appending any API key parameter to the URI.
     */
    private static URI resolveEndpoint(URI endpoint) {
        String raw = endpoint.toString();
        if (!raw.contains(":streamGenerateContent")) {
            return endpoint;
        }
        String query = endpoint.getRawQuery();
        if (hasAltSseParam(query)) {
            return endpoint;
        }
        String separator = (query == null || query.isBlank()) ? "?" : "&";
        return URI.create(raw + separator + "alt=sse");
    }

    /** Detects whether the query string already requests {@code alt=sse}. */
    private static boolean hasAltSseParam(String query) {
        if (query == null || query.isBlank()) {
            return false;
        }
        for (String param : query.split("&")) {
            if ("alt=sse".equalsIgnoreCase(param)) {
                return true;
            }
        }
        return false;
    }

    /** Appends a non-blank text part to {@code systemInstruction.parts}. */
    private static void addSystemPart(List<JsonValue> parts, String text) {
        if (text != null && !text.isBlank()) {
            parts.add(JsonObject.builder().put("text", text).build());
        }
    }

    /** Converts one non-system domain message to a Gemini {@code Content} object. */
    private JsonObject toContent(Message message) {
        if (message instanceof UserMessage user) {
            return JsonObject.builder()
                    .put("role", "user")
                    .put("parts", encodeUserParts(user.content()))
                    .build();
        }
        if (message instanceof AssistantMessage assistant) {
            return JsonObject.builder()
                    .put("role", "model")
                    .put("parts", encodeAssistantParts(assistant.content()))
                    .build();
        }
        if (message instanceof ToolResultMessage result) {
            rejectToolResultAttachments(result.content());
            String text = extractPlainText(result.content());
            String payloadKey = result.isError() ? "error" : "result";
            JsonObject.Builder responseBuilder = JsonObject.builder()
                    .put("name", result.toolName())
                    .put("response", JsonObject.builder()
                            .put(payloadKey, text)
                            .build());
            if (!result.toolCallId().isBlank()) {
                responseBuilder.put("id", result.toolCallId());
            }
            return JsonObject.builder()
                    .put("role", "user")
                    .put("parts", new JsonArray(List.of(JsonObject.builder()
                            .put("functionResponse", responseBuilder.build())
                            .build())))
                    .build();
        }
        throw JaException.internalError("Unsupported Gemini message type", null);
    }

    /** Maps user text, images, PDFs, and text documents to Gemini content parts. */
    private static JsonArray encodeUserParts(List<ContentBlock> content) {
        List<JsonValue> parts = new ArrayList<>();
        for (ContentBlock block : content) {
            if (block instanceof TextContent text) {
                parts.add(JsonObject.builder().put("text", text.text()).build());
            } else if (block instanceof ImageContent image) {
                parts.add(inlineDataPart(image.mimeType(), image.base64Data()));
            } else if (block instanceof DocumentContent document) {
                if (PDF_MIME_TYPE.equals(document.mimeType())) {
                    parts.add(inlineDataPart(PDF_MIME_TYPE, document.base64Data()));
                } else {
                    parts.add(JsonObject.builder()
                            .put("text", delimitedDocument(document))
                            .build());
                }
            } else {
                throw JaException.invalidArgument("Unsupported Gemini user content block");
            }
        }
        return new JsonArray(parts);
    }

    /** Maps assistant thinking, text, and functionCall blocks to Gemini model parts. */
    private static JsonArray encodeAssistantParts(List<ContentBlock> content) {
        List<JsonValue> parts = new ArrayList<>();
        for (ContentBlock block : content) {
            if (block instanceof ThinkingContent thinking) {
                JsonObject.Builder part = JsonObject.builder()
                        .put("thought", true)
                        .put("text", thinking.thinking());
                if (thinking.thinkingSignature() != null && !thinking.thinkingSignature().isBlank()) {
                    part.put("thoughtSignature", thinking.thinkingSignature());
                }
                parts.add(part.build());
            } else if (block instanceof TextContent text) {
                parts.add(JsonObject.builder().put("text", text.text()).build());
            } else if (block instanceof ToolCall call) {
                if (call.hasArgumentsError()) {
                    throw JaException.invalidArgument(
                            "Cannot replay invalid tool call arguments: " + call.id());
                }
                JsonObject.Builder functionCall = JsonObject.builder()
                        .put("name", call.name())
                        .put("args", call.arguments());
                if (!call.id().isBlank()) {
                    functionCall.put("id", call.id());
                }
                JsonObject.Builder part = JsonObject.builder()
                        .put("functionCall", functionCall.build());
                if (call.thoughtSignature() != null && !call.thoughtSignature().isBlank()) {
                    part.put("thoughtSignature", call.thoughtSignature());
                }
                parts.add(part.build());
            } else {
                throw JaException.invalidArgument("Unsupported Gemini assistant content block");
            }
        }
        return new JsonArray(parts);
    }

    /** Encodes base64 media as a Gemini {@code inlineData} part. */
    private static JsonObject inlineDataPart(String mimeType, String base64Data) {
        return JsonObject.builder()
                .put("inlineData", JsonObject.builder()
                        .put("mimeType", mimeType)
                        .put("data", base64Data)
                        .build())
                .build();
    }

    /** Encodes tool definitions into a single Gemini {@code functionDeclarations} wrapper. */
    private static JsonArray encodeTools(List<ToolDefinition> tools) {
        List<JsonValue> declarations = new ArrayList<>(tools.size());
        for (ToolDefinition tool : tools) {
            JsonObject.Builder declaration = JsonObject.builder()
                    .put("name", tool.name())
                    .put("description", tool.description());
            if (tool.parameters() != null) {
                declaration.put("parameters", sanitizeSchema(tool.parameters()));
            }
            declarations.add(declaration.build());
        }
        return new JsonArray(List.of(JsonObject.builder()
                .put("functionDeclarations", new JsonArray(declarations))
                .build()));
    }

    /** Maps neutral tool selection modes to Gemini {@code functionCallingConfig}. */
    private static JsonObject encodeToolConfig(ToolChoice toolChoice, boolean hasTools) {
        if (toolChoice instanceof ToolChoice.Auto) {
            if (!hasTools) {
                return null;
            }
            return functionCallingConfig("AUTO", null);
        }
        if (toolChoice instanceof ToolChoice.None) {
            return functionCallingConfig("NONE", null);
        }
        if (toolChoice instanceof ToolChoice.Required) {
            return functionCallingConfig("ANY", null);
        }
        if (toolChoice instanceof ToolChoice.Named named) {
            return functionCallingConfig("ANY", named.name());
        }
        throw JaException.invalidArgument("Unsupported tool choice: " + toolChoice);
    }

    /** Builds a {@code toolConfig.functionCallingConfig} payload. */
    private static JsonObject functionCallingConfig(String mode, String allowedName) {
        JsonObject.Builder config = JsonObject.builder().put("mode", mode);
        if (allowedName != null) {
            config.put("allowedFunctionNames", new JsonArray(List.of(new JsonString(allowedName))));
        }
        return JsonObject.builder()
                .put("functionCallingConfig", config.build())
                .build();
    }

    /** Builds {@code generationConfig} only when at least one generation knob is requested. */
    private static JsonObject encodeGenerationConfig(CompletionRequest request) {
        JsonObject.Builder config = JsonObject.builder();
        boolean populated = false;
        if (request.temperature() != null) {
            config.put("temperature", request.temperature());
            populated = true;
        }
        if (request.maxTokens() != null) {
            config.put("maxOutputTokens", request.maxTokens());
            populated = true;
        }
        if (request.responseFormat() != null) {
            config.put("responseMimeType", "application/json");
            config.put("responseSchema", sanitizeSchema(request.responseFormat().schema()));
            populated = true;
        }
        if (request.thinkingLevel() != ThinkingLevel.OFF) {
            config.put("thinkingConfig", JsonObject.builder()
                    .put("thinkingBudget", thinkingBudget(request.thinkingLevel()))
                    .build());
            populated = true;
        }
        return populated ? config.build() : null;
    }

    /**
     * Removes JSON Schema meta-keywords rejected by Gemini's OpenAPI-subset schema validator while
     * preserving all structural constraints, descriptions, enums, and nested definitions.
     */
    private static JsonValue sanitizeSchema(JsonValue value) {
        if (value instanceof JsonObject object) {
            JsonObject.Builder sanitized = JsonObject.builder();
            object.fields().forEach((key, fieldValue) -> {
                if (!UNSUPPORTED_SCHEMA_KEYS.contains(key)) {
                    sanitized.put(key, sanitizeSchema(fieldValue));
                }
            });
            return sanitized.build();
        }
        if (value instanceof JsonArray array) {
            List<JsonValue> items = new ArrayList<>(array.size());
            for (int index = 0; index < array.size(); index++) {
                items.add(sanitizeSchema(array.get(index)));
            }
            return new JsonArray(items);
        }
        return value;
    }

    /** Maps normalized reasoning effort to Gemini thinking budget tokens. */
    private static int thinkingBudget(ThinkingLevel level) {
        return switch (level) {
            case OFF -> 0;
            case MINIMAL -> 1_024;
            case LOW -> 2_048;
            case MEDIUM -> 4_096;
            case HIGH -> 8_192;
            default -> throw JaException.invalidArgument("Unsupported thinking level: " + level);
        };
    }

    /** Merges non-protected vendor extensions while guarding framework-owned Gemini fields. */
    private void applyExtraBody(JsonObject.Builder builder, CompatibilityProfile compatibility) {
        if (compatibility.extraBodyParams().isEmpty()) {
            return;
        }
        compatibility.extraBodyParams().forEach((key, value) -> {
            if (PROTECTED_PROTOCOL_FIELDS.contains(key)) {
                throw JaException.invalidArgument(
                        "Compatibility extraBody conflicts with protected protocol field: " + key);
            }
            builder.put(key, toJsonValue(value));
        });
    }

    /** Converts an arbitrary extension value through the codec SPI without leaking Jackson. */
    private JsonValue toJsonValue(Object value) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonValue jsonValue) {
            return jsonValue;
        }
        return codec().deserialize(codec().serialize(value), JsonValue.class);
    }

    /** Rejects attachments whose modality or MIME type falls outside effective model capabilities. */
    private static void validateAttachments(
            List<ContentBlock> blocks, ModelCapabilities capabilities, CompletionRequest request) {
        for (ContentBlock block : blocks) {
            if (block instanceof AttachmentContent attachment
                    && (!capabilities.supportsModality(attachment.modality())
                            || !capabilities.supportsMimeType(attachment.mimeType()))) {
                throw JaException.unsupportedMedia(
                        "Model " + request.model().model()
                                + " does not support attachment modality " + attachment.modality()
                                + " with MIME type " + attachment.mimeType()
                                + " (supported modalities=" + capabilities.inputModalities()
                                + ", allowed MIME types=" + capabilities.allowedMimeTypes() + ")");
            }
        }
    }

    /** Rejects tool-result attachments because Gemini function responses carry structured text only. */
    private static void rejectToolResultAttachments(List<ContentBlock> content) {
        for (ContentBlock block : content) {
            if (block instanceof AttachmentContent attachment) {
                throw JaException.unsupportedMedia(
                        "Gemini tool results support text content only; unsupported attachment modality "
                                + attachment.modality() + " with MIME type " + attachment.mimeType());
            }
        }
    }

    /** Concatenates visible text blocks while refusing to silently drop attachments. */
    private static String extractPlainText(List<ContentBlock> content) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : content) {
            if (block instanceof TextContent textContent) {
                text.append(textContent.text());
            } else if (block instanceof AttachmentContent attachment) {
                throw JaException.unsupportedMedia(
                        "Attachment content cannot be projected to plain text: modality="
                                + attachment.modality() + ", mimeType=" + attachment.mimeType());
            }
        }
        return text.toString();
    }

    /** Renders base system content and non-null named sections in insertion order. */
    private static String renderSystem(SystemMessage message) {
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

    /** Decodes a text document payload strictly as UTF-8 without exposing raw payload bytes. */
    private static String decodeTextDocument(DocumentContent document) {
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(document.base64Data());
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment(
                    "Text document payload is not valid base64: " + document.fileName(), error);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(decoded))
                    .toString();
        } catch (CharacterCodingException error) {
            throw JaException.invalidAttachment(
                    "Text document is not valid UTF-8: " + document.fileName(), error);
        }
    }

    /** Wraps decoded text with explicit filename and MIME boundaries. */
    private static String delimitedDocument(DocumentContent document) {
        return "<document filename=\"" + escapeXmlAttribute(document.fileName())
                + "\" mime=\"" + escapeXmlAttribute(document.mimeType()) + "\">\n"
                + decodeTextDocument(document) + "\n</document>";
    }

    /** Escapes XML attribute delimiters while keeping ordinary names intact. */
    private static String escapeXmlAttribute(String value) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '&' -> escaped.append("&amp;");
                case '"' -> escaped.append("&quot;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                default -> escaped.append(character);
            }
        }
        return escaped.toString();
    }

    /** Returns a nullable string field with strict type validation. */
    private static String string(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonString jsonString) {
            return jsonString.value();
        }
        throw wrongType(key, "string");
    }

    /** Returns a string field when present as text, ignoring non-string gateway metadata. */
    private static String optionalString(JsonObject object, String key) {
        JsonValue value = object.get(key);
        return value instanceof JsonString jsonString ? jsonString.value() : null;
    }

    /** Returns a boolean field with strict type validation, defaulting to {@code false} when absent. */
    private static boolean booleanValue(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return false;
        }
        if (value instanceof JsonBoolean jsonBoolean) {
            return jsonBoolean.value();
        }
        throw wrongType(key, "boolean");
    }

    /** Returns a nullable object field with strict type validation. */
    private static JsonObject object(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonObject nested) {
            return nested;
        }
        throw wrongType(key, "object");
    }

    /** Returns a nullable array field with strict type validation. */
    private static JsonArray array(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonArray nested) {
            return nested;
        }
        throw wrongType(key, "array");
    }

    /** Returns a long field, defaulting absent and JSON null values to zero. */
    private static long longValue(JsonObject object, String key) {
        JsonValue value = object.get(key);
        if (value == null || value instanceof JsonNull) {
            return 0L;
        }
        if (value instanceof JsonNumber number) {
            try {
                return number.value().longValueExact();
            } catch (ArithmeticException error) {
                throw new JaException(
                        JaErrorCode.PROTOCOL_ERROR,
                        false,
                        null,
                        null,
                        "Upstream field '" + key + "' is not an exact long",
                        error);
            }
        }
        throw wrongType(key, "number");
    }

    /** Creates a consistent protocol error for unexpected upstream JSON types. */
    private static JaException wrongType(String key, String expected) {
        return JaException.protocolError("Upstream field '" + key + "' must be " + expected);
    }

    /** Active block state used to emit strictly paired start/delta/end stream events. */
    private enum OpenBlockKind {
        NONE,
        TEXT,
        THINKING
    }

    /** Per-attempt SSE parser for Gemini streaming GenerateContent responses. */
    private final class GeminiParser implements StreamParser {
        private final AssistantMessageAccumulator accumulator;
        private OpenBlockKind openKind = OpenBlockKind.NONE;
        private final List<Integer> toolCallIndices = new ArrayList<>();
        private int openIndex = -1;
        private int callIndex;
        private boolean hasToolCalls;
        private boolean terminalReasonReceived;
        private StopReason stopReason = StopReason.STOP;
        private String responseId;
        private long inputTokens;
        private long outputTokens;
        private long cacheReadTokens;
        private long reasoningTokens;
        private long totalTokens;

        /** Creates parser state bound to the request accumulator. */
        private GeminiParser(AssistantMessageAccumulator accumulator) {
            this.accumulator = accumulator;
        }

        /** Parses one Gemini SSE data chunk containing candidate deltas, usage, or errors. */
        @Override
        public void onEvent(SseEvent event) {
            String data = event.data();
            if (data == null || data.isBlank() || SSE_DONE_MARKER.equals(data.trim())) {
                return;
            }
            JsonObject root = codec().parseObject(data);
            if (root.containsKey("error") && !(root.get("error") instanceof JsonNull)) {
                throw streamError(root);
            }
            String chunkResponseId = string(root, "responseId");
            if (chunkResponseId != null && !chunkResponseId.isBlank()) {
                responseId = chunkResponseId;
                accumulator.updateResponseId(responseId);
            }
            JsonObject usageMetadata = object(root, "usageMetadata");
            if (usageMetadata != null) {
                readUsage(usageMetadata);
            }
            JsonArray candidates = array(root, "candidates");
            if (candidates == null || candidates.size() == 0) {
                checkPromptFeedback(root);
                return;
            }
            JsonValue firstValue = candidates.get(0);
            if (!(firstValue instanceof JsonObject candidate)) {
                throw wrongType("candidates[0]", "object");
            }
            JsonObject content = object(candidate, "content");
            if (content != null) {
                JsonArray parts = array(content, "parts");
                if (parts != null) {
                    processParts(parts);
                }
            }
            String finishReason = string(candidate, "finishReason");
            if (finishReason != null && !finishReason.isBlank()) {
                StopReason mapped = mapFinishReason(finishReason);
                if (mapped != null) {
                    stopReason = mapped;
                    terminalReasonReceived = true;
                }
            }
        }

        /**
         * Closes any open block, requires an explicit terminal finishReason, and finalizes
         * accumulated Gemini usage and stop reason.
         *
         * <p>Treating premature EOF without a finishReason as {@code C0200} prevents truncated
         * responses or tool calls from being committed and executed as complete turns.
         */
        @Override
        public AssistantMessage complete() {
            closeOpenBlock();
            if (!terminalReasonReceived) {
                throw JaException.protocolError("Gemini SSE stream ended without a finishReason");
            }
            long total = totalTokens != 0L ? totalTokens : Math.addExact(inputTokens, outputTokens);
            Usage usage = new Usage(
                    inputTokens,
                    outputTokens,
                    cacheReadTokens,
                    0L,
                    reasoningTokens,
                    total);
            StopReason finalReason = stopReason == StopReason.STOP && hasToolCalls
                    ? StopReason.TOOL_USE
                    : stopReason;
            return accumulator.complete(finalReason, usage, responseId);
        }

        /** Invalidates previously emitted tool calls when the stream ends without a finishReason. */
        @Override
        public void onError(JaException error) {
            if (terminalReasonReceived) {
                return;
            }
            String reason = "Incomplete Gemini response without finishReason (" + error.code() + ")";
            for (int index : toolCallIndices) {
                accumulator.invalidateToolCall(index, reason);
            }
        }

        /** Routes each Gemini content part to thinking, text, or tool-call events. */
        private void processParts(JsonArray parts) {
            for (int index = 0; index < parts.size(); index++) {
                JsonValue partValue = parts.get(index);
                if (!(partValue instanceof JsonObject part)) {
                    throw wrongType("candidates[0].content.parts[" + index + "]", "object");
                }
                boolean isThought = booleanValue(part, "thought");
                String thoughtSignature = string(part, "thoughtSignature");
                String text = string(part, "text");
                JsonObject functionCall = object(part, "functionCall");

                if (isThought) {
                    ensureOpenBlock(OpenBlockKind.THINKING);
                    if (thoughtSignature != null && !thoughtSignature.isBlank()) {
                        accumulator.updateThinkingSignature(openIndex, thoughtSignature);
                    }
                    if (text != null) {
                        accumulator.appendThinking(openIndex, text);
                    }
                } else if (functionCall != null) {
                    closeOpenBlock();
                    emitFunctionCall(functionCall, thoughtSignature);
                } else if (text != null) {
                    ensureOpenBlock(OpenBlockKind.TEXT);
                    accumulator.appendText(openIndex, text);
                }
            }
        }

        /**
         * Emits one complete tool call, assigning a deterministic synthetic id when omitted and
         * preserving any opaque Gemini {@code thoughtSignature} for subsequent turn replay.
         */
        private void emitFunctionCall(JsonObject functionCall, String thoughtSignature) {
            String name = string(functionCall, "name");
            if (name == null || name.isBlank()) {
                throw JaException.protocolError("Gemini functionCall is missing a non-blank name");
            }
            String providedId = string(functionCall, "id");
            int currentCallIndex = callIndex++;
            String callId = (providedId != null && !providedId.isBlank())
                    ? providedId
                    : "gemini-call-" + currentCallIndex;
            JsonObject args = object(functionCall, "args");
            JsonObject safeArgs = args == null ? JsonObject.empty() : args;
            String normalizedSignature = (thoughtSignature != null && !thoughtSignature.isBlank())
                    ? thoughtSignature
                    : null;
            int contentIndex = accumulator.beginToolCall(callId, name);
            toolCallIndices.add(contentIndex);
            if (normalizedSignature != null) {
                accumulator.updateToolCallThoughtSignature(contentIndex, normalizedSignature);
            }
            String serializedArgs = codec().toJson(safeArgs);
            if (!serializedArgs.isEmpty()) {
                accumulator.appendToolCall(contentIndex, serializedArgs);
            }
            ToolCall finalized = ToolCall.of(callId, name, safeArgs);
            if (normalizedSignature != null) {
                finalized = finalized.withThoughtSignature(normalizedSignature);
            }
            accumulator.endToolCall(contentIndex, finalized);
            hasToolCalls = true;
        }

        /** Opens a block of the requested kind, closing any different open block first. */
        private void ensureOpenBlock(OpenBlockKind target) {
            if (openKind == target) {
                return;
            }
            closeOpenBlock();
            if (target == OpenBlockKind.TEXT) {
                openIndex = accumulator.beginText();
                openKind = OpenBlockKind.TEXT;
            } else if (target == OpenBlockKind.THINKING) {
                openIndex = accumulator.beginThinking();
                openKind = OpenBlockKind.THINKING;
            }
        }

        /** Emits the matching terminal event for the currently open text or thinking block. */
        private void closeOpenBlock() {
            if (openKind == OpenBlockKind.TEXT) {
                accumulator.endText(openIndex);
            } else if (openKind == OpenBlockKind.THINKING) {
                accumulator.endThinking(openIndex);
            }
            openKind = OpenBlockKind.NONE;
            openIndex = -1;
        }

        /** Updates cumulative token usage fields reported in {@code usageMetadata}. */
        private void readUsage(JsonObject usage) {
            if (present(usage, "promptTokenCount")) {
                inputTokens = longValue(usage, "promptTokenCount");
            }
            if (present(usage, "candidatesTokenCount")) {
                outputTokens = longValue(usage, "candidatesTokenCount");
            }
            if (present(usage, "cachedContentTokenCount")) {
                cacheReadTokens = longValue(usage, "cachedContentTokenCount");
            }
            if (present(usage, "thoughtsTokenCount")) {
                reasoningTokens = longValue(usage, "thoughtsTokenCount");
            }
            if (present(usage, "totalTokenCount")) {
                totalTokens = longValue(usage, "totalTokenCount");
            }
            accumulator.updateUsage(new Usage(
                    inputTokens,
                    outputTokens,
                    cacheReadTokens,
                    0L,
                    reasoningTokens,
                    totalTokens));
        }

        /** Rejects prompt-level safety blocks when Gemini returns no candidates. */
        private void checkPromptFeedback(JsonObject root) {
            JsonObject feedback = object(root, "promptFeedback");
            if (feedback == null) {
                return;
            }
            String blockReason = string(feedback, "blockReason");
            if (blockReason != null
                    && !blockReason.isBlank()
                    && !"BLOCK_REASON_UNSPECIFIED".equals(blockReason)) {
                throw JaException.providerError(
                        "Gemini blocked prompt: "
                                + SensitiveDataSanitizer.sanitizeDiagnostic(blockReason, 128),
                        false,
                        null,
                        null);
            }
        }

        /** Maps Gemini finish reasons to normalized stop reasons or structured terminal errors. */
        private StopReason mapFinishReason(String reason) {
            return switch (reason) {
                case "STOP" -> StopReason.STOP;
                case "MAX_TOKENS" -> StopReason.LENGTH;
                case "FINISH_REASON_UNSPECIFIED" -> null;
                case "SAFETY",
                        "RECITATION",
                        "BLOCKLIST",
                        "PROHIBITED_CONTENT",
                        "MALFORMED_FUNCTION_CALL",
                        "SPII",
                        "IMAGE_SAFETY",
                        "LANGUAGE",
                        "OTHER" -> throw JaException.providerError(
                        "Gemini stopped with finishReason="
                                + SensitiveDataSanitizer.sanitizeDiagnostic(reason, 128),
                        false,
                        null,
                        null);
                default -> throw JaException.protocolError(
                        "Unknown Gemini finishReason: "
                                + SensitiveDataSanitizer.sanitizeDiagnostic(reason, 128));
            };
        }

        /** Maps in-band Gemini SSE error payloads while preserving overflow and rate-limit codes. */
        private JaException streamError(JsonObject root) {
            JsonValue errorValue = root.get("error");
            JsonObject error = errorValue instanceof JsonObject nested ? nested : root;
            String code = optionalString(error, "code");
            String status = optionalString(error, "status");
            String rawMessage = errorValue instanceof JsonString text
                    ? text.value()
                    : Objects.toString(optionalString(error, "message"), "Gemini stream error");
            String message = SensitiveDataSanitizer.sanitizeDiagnostic(rawMessage, 1_024);
            String normalizedStatus = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
            if ("RESOURCE_EXHAUSTED".equals(normalizedStatus)) {
                return JaException.rateLimited(message, 429, null);
            }
            if ("UNAVAILABLE".equals(normalizedStatus)
                    || "DEADLINE_EXCEEDED".equals(normalizedStatus)
                    || "INTERNAL".equals(normalizedStatus)) {
                return JaException.providerError(message, true, null, null);
            }
            return ContextOverflowClassifier.classify(null, code, status, rawMessage, null)
                    .map(classified -> JaException.of(
                            classified.errorCode(), false, null, null, message, null))
                    .orElseGet(() -> JaException.providerError(message, false, null, null));
        }

        /** Returns whether a JSON object field is present and not JSON null. */
        private boolean present(JsonObject object, String key) {
            JsonValue value = object.get(key);
            return value != null && !(value instanceof JsonNull);
        }
    }
}
