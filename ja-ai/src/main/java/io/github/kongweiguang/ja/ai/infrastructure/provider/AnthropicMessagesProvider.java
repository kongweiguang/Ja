/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.spi.SseEvent;
import io.github.kongweiguang.ja.ai.infrastructure.http.ContextOverflowClassifier;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import okhttp3.OkHttpClient;

/**
 * Anthropic Messages SSE adapter with signed thinking and indexed mixed content blocks.
 *
 * @author kongweiguang
 */
public final class AnthropicMessagesProvider extends AbstractStreamingProvider {
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    /** Creates a provider with the default Jackson codec. */
    public AnthropicMessagesProvider(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        super(transport, credentials, retryPolicy);
    }

    /** Creates a provider with explicit codec and strategy ports. */
    public AnthropicMessagesProvider(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        super(transport, codec, credentials, retryPolicy);
    }

    /** Creates a provider around a caller-owned OkHttp client. */
    public AnthropicMessagesProvider(
            OkHttpClient client, CredentialResolver credentials, RetryPolicy retryPolicy) {
        this(new OkHttpTransport(client), credentials, retryPolicy);
    }

    /** Returns the Anthropic protocol route identifier. */
    @Override
    public String api() {
        return ModelApi.ANTHROPIC_MESSAGES;
    }

    /** Returns the protocol ceiling intersected with the route's declared model capabilities. */
    @Override
    public ModelCapabilities capabilities(ModelRef model) {
        return ProviderRequestSupport.effectiveCapabilities(model);
    }

    /** Rejects unsupported structured-output and attachment requests before any HTTP attempt. */
    @Override
    protected void validateRequest(CompletionRequest request) {
        ProviderRequestSupport.validateRequestConstraints(
                request, capabilities(request.model()), api());
    }

    /** Builds a Messages API request with top-level system instructions and input_schema tools. */
    @Override
    protected HttpRequestSpec buildRequest(CompletionRequest request, String credential) {
        CompatibilityProfile compatibility = request.model().compatibility();
        boolean forcedToolChoice = isForcedToolChoice(request.toolChoice());
        int thinkingBudget = forcedToolChoice ? 0 : thinkingBudget(request.thinkingLevel());
        int maxTokens = request.maxTokens() == null
                ? Math.max(1_024, thinkingBudget + 1_024)
                : request.maxTokens();
        if (thinkingBudget > 0 && maxTokens <= thinkingBudget) {
            throw JaException.invalidArgument("Anthropic maxTokens must exceed the thinking budget");
        }

        PromptCachePolicy cachePolicy = ProviderRequestSupport.cachePolicy(request);
        JsonObject cacheControl = cachePolicy.isEnabled() ? cacheControl(cachePolicy) : null;

        List<String> stableSystemParts = new ArrayList<>();
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            stableSystemParts.add(request.systemPrompt());
        }
        List<Message> nonSystemMessages = new ArrayList<>();
        List<JsonObject> messageObjects = new ArrayList<>();
        for (Message message : request.messages()) {
            if (message instanceof SystemMessage system) {
                String rendered = ProviderRequestSupport.renderSystem(system);
                if (!rendered.isBlank()) {
                    stableSystemParts.add(rendered);
                }
            } else {
                nonSystemMessages.add(message);
                messageObjects.add(toMessage(message));
            }
        }
        if (messageObjects.isEmpty()) {
            throw JaException.invalidArgument("Anthropic requires at least one non-system message");
        }
        if (cachePolicy.isEnabled() && cachePolicy.cacheHistoryBreakpoint()) {
            applyHistoryCacheBreakpoint(nonSystemMessages, messageObjects, cacheControl);
        }

        JsonObject.Builder body = JsonObject.builder()
                .put("model", request.model().model())
                .put("max_tokens", maxTokens)
                .put("stream", true)
                .put("messages", new JsonArray(new ArrayList<JsonValue>(messageObjects)));
        JsonValue systemValue = encodeSystem(
                stableSystemParts, request.dynamicContextPrompt(), cachePolicy, cacheControl);
        if (systemValue != null) {
            body.put("system", systemValue);
        }
        if (!request.tools().isEmpty()) {
            List<JsonValue> tools = new ArrayList<>();
            boolean cacheTools = cachePolicy.isEnabled() && cachePolicy.cacheTools();
            int lastToolIndex = request.tools().size() - 1;
            for (int index = 0; index < request.tools().size(); index++) {
                ToolDefinition tool = request.tools().get(index);
                JsonObject.Builder toolBuilder = JsonObject.builder()
                        .put("name", tool.name())
                        .put("description", tool.description())
                        .put("input_schema", tool.parameters());
                if (cacheTools && index == lastToolIndex) {
                    toolBuilder.put("cache_control", cacheControl);
                }
                tools.add(toolBuilder.build());
            }
            body.put("tools", new JsonArray(tools));
        }
        JsonValue toolChoice = encodeToolChoice(request.toolChoice());
        if (toolChoice != null) {
            body.put("tool_choice", toolChoice);
        }
        if (request.responseFormat() != null) {
            ResponseFormat format = request.responseFormat();
            body.put("output_config", JsonObject.builder()
                    .put("format", JsonObject.builder()
                            .put("type", "json_schema")
                            .put("schema", format.schema())
                            .build())
                    .build());
        }
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (thinkingBudget > 0) {
            body.put("thinking", JsonObject.builder()
                    .put("type", "enabled")
                    .put("budget_tokens", thinkingBudget)
                    .build());
        }
        ProviderRequestSupport.applyExtraBody(body, compatibility, codec());

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-api-key", credential);
        headers.put("anthropic-version", ANTHROPIC_VERSION);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "text/event-stream");
        headers.putAll(ProviderRequestSupport.headers(request, compatibility));
        return HttpRequestSpec.post(
                request.model().endpoint(), headers, codec().toJson(body.build()));
    }

    /** Creates fresh indexed content-block state for one attempt. */
    @Override
    protected StreamParser createParser(
            CompletionRequest request, AssistantMessageAccumulator accumulator) {
        return new AnthropicParser(accumulator);
    }

    /** Converts one non-system domain message to Anthropic format. */
    private JsonObject toMessage(Message message) {
        if (message instanceof UserMessage user) {
            return JsonObject.builder()
                    .put("role", "user")
                    .put("content", userContent(user.content()))
                    .build();
        }
        if (message instanceof AssistantMessage assistant) {
            List<JsonValue> content = new ArrayList<>();
            for (ContentBlock block : assistant.content()) {
                if (block instanceof TextContent text) {
                    content.add(JsonObject.builder()
                            .put("type", "text")
                            .put("text", text.text())
                            .build());
                } else if (block instanceof ThinkingContent thinking) {
                    if (thinking.redacted()) {
                        content.add(JsonObject.builder()
                                .put("type", "redacted_thinking")
                                .put("data", Objects.toString(
                                        thinking.thinkingSignature(), thinking.thinking()))
                                .build());
                    } else {
                        JsonObject.Builder converted = JsonObject.builder()
                                .put("type", "thinking")
                                .put("thinking", thinking.thinking());
                        if (thinking.thinkingSignature() != null) {
                            converted.put("signature", thinking.thinkingSignature());
                        }
                        content.add(converted.build());
                    }
                } else if (block instanceof ToolCall call) {
                    if (call.hasArgumentsError()) {
                        throw JaException.invalidArgument(
                                "Cannot replay invalid tool call arguments: " + call.id());
                    }
                    content.add(JsonObject.builder()
                            .put("type", "tool_use")
                            .put("id", call.id())
                            .put("name", call.name())
                            .put("input", call.arguments())
                            .build());
                } else {
                    throw JaException.invalidArgument("Unsupported Anthropic assistant content block");
                }
            }
            return JsonObject.builder()
                    .put("role", "assistant")
                    .put("content", new JsonArray(content))
                    .build();
        }
        if (message instanceof ToolResultMessage result) {
            rejectToolResultAttachments(result.content());
            return JsonObject.builder()
                    .put("role", "user")
                    .put("content", new JsonArray(List.of(JsonObject.builder()
                            .put("type", "tool_result")
                            .put("tool_use_id", result.toolCallId())
                            .put("content", ProviderRequestSupport.text(result.content()))
                            .put("is_error", result.isError())
                            .build())))
                    .build();
        }
        throw JaException.internalError("Unsupported Anthropic message type", null);
    }

    /**
     * Builds an Anthropic {@code cache_control} object from the request's caching policy.
     *
     * <p>Extended retention only attaches {@code ttl: "1h"} when explicitly requested so standard
     * ephemeral breakpoints stay minimal and compatible with default Anthropic caching behavior.
     */
    private static JsonObject cacheControl(PromptCachePolicy policy) {
        JsonObject.Builder control = JsonObject.builder().put("type", "ephemeral");
        if (policy.mode() == PromptCachePolicy.Mode.EXTENDED
                && "1h".equals(policy.retention())) {
            control.put("ttl", "1h");
        }
        return control.build();
    }

    /**
     * Encodes the stable system prefix and optional dynamic context suffix for Anthropic Messages.
     *
     * <p>When caching is disabled and no dynamic suffix is present, a plain string keeps requests
     * minimal. When caching is enabled with either system caching or a dynamic suffix, emitting
     * separate text blocks lets Anthropic cache only the stable prefix so per-turn context never
     * busts the cache.
     */
    private static JsonValue encodeSystem(
            List<String> stableParts,
            String dynamicContextPrompt,
            PromptCachePolicy cachePolicy,
            JsonObject cacheControl) {
        boolean hasStable = !stableParts.isEmpty();
        boolean hasDynamic = dynamicContextPrompt != null && !dynamicContextPrompt.isBlank();
        if (!hasStable && !hasDynamic) {
            return null;
        }
        String stableText = hasStable ? String.join("\n\n", stableParts) : null;
        if (cachePolicy.isEnabled() && (cachePolicy.cacheSystemPrompt() || hasDynamic)) {
            List<JsonValue> blocks = new ArrayList<>();
            if (hasStable) {
                JsonObject.Builder stableBlock = JsonObject.builder()
                        .put("type", "text")
                        .put("text", stableText);
                if (cachePolicy.cacheSystemPrompt()) {
                    stableBlock.put("cache_control", cacheControl);
                }
                blocks.add(stableBlock.build());
            }
            if (hasDynamic) {
                blocks.add(JsonObject.builder()
                        .put("type", "text")
                        .put("text", dynamicContextPrompt)
                        .build());
            }
            return new JsonArray(blocks);
        }
        if (hasStable && hasDynamic) {
            return new JsonString(stableText + "\n\n" + dynamicContextPrompt);
        }
        return new JsonString(hasStable ? stableText : dynamicContextPrompt);
    }

    /**
     * Marks the last cacheable content block of the last non-final user or tool-result message.
     *
     * <p>Placing a single breakpoint before the active final message bounds Anthropic cache
     * breakpoints to at most three (system + tools + history), staying within the four-breakpoint
     * protocol ceiling while preserving reuse across multi-turn conversations.
     */
    private static void applyHistoryCacheBreakpoint(
            List<Message> sourceMessages, List<JsonObject> encodedMessages, JsonObject cacheControl) {
        if (encodedMessages.size() < 2) {
            return;
        }
        for (int index = encodedMessages.size() - 2; index >= 0; index--) {
            Message source = sourceMessages.get(index);
            if (!(source instanceof UserMessage) && !(source instanceof ToolResultMessage)) {
                continue;
            }
            JsonObject updated = attachCacheControlToLastBlock(
                    encodedMessages.get(index), cacheControl);
            if (updated != null) {
                encodedMessages.set(index, updated);
                return;
            }
        }
    }

    /**
     * Attaches {@code cache_control} to the last cacheable block of a serialized message,
     * promoting plain-string user text into a single text content block when required.
     */
    private static JsonObject attachCacheControlToLastBlock(
            JsonObject message, JsonObject cacheControl) {
        JsonValue content = message.get("content");
        if (content instanceof JsonString text) {
            if (text.value().isBlank()) {
                return null;
            }
            JsonObject block = JsonObject.builder()
                    .put("type", "text")
                    .put("text", text.value())
                    .put("cache_control", cacheControl)
                    .build();
            return withField(message, "content", new JsonArray(List.of(block)));
        }
        if (content instanceof JsonArray array && array.size() > 0) {
            for (int targetIndex = array.size() - 1; targetIndex >= 0; targetIndex--) {
                if (!(array.get(targetIndex) instanceof JsonObject block)) {
                    continue;
                }
                if ("text".equals(block.getString("type"))) {
                    String text = block.getString("text");
                    if (text == null || text.isBlank()) {
                        continue;
                    }
                }
                List<JsonValue> updatedBlocks = new ArrayList<>(array.values());
                updatedBlocks.set(targetIndex, withField(block, "cache_control", cacheControl));
                return withField(message, "content", new JsonArray(updatedBlocks));
            }
        }
        return null;
    }

    /** Returns a copy of {@code object} with {@code key} inserted or replaced in field order. */
    private static JsonObject withField(JsonObject object, String key, JsonValue value) {
        JsonObject.Builder copy = JsonObject.builder();
        object.fields().forEach((fieldKey, fieldValue) -> copy.put(fieldKey, fieldValue));
        copy.put(key, value);
        return copy.build();
    }

    /**
     * Maps provider-neutral tool selection onto Anthropic Messages wire objects.
     *
     * <p>Automatic selection is omitted to preserve the baseline request shape; required and named
     * modes use Anthropic's any/tool forms, and callers must also omit extended thinking because
     * Anthropic rejects forced tool choice combined with thinking.
     */
    private static JsonValue encodeToolChoice(ToolChoice toolChoice) {
        if (toolChoice instanceof ToolChoice.Auto) {
            return null;
        }
        if (toolChoice instanceof ToolChoice.None) {
            return JsonObject.builder().put("type", "none").build();
        }
        if (toolChoice instanceof ToolChoice.Required) {
            return JsonObject.builder().put("type", "any").build();
        }
        if (toolChoice instanceof ToolChoice.Named named) {
            return JsonObject.builder()
                    .put("type", "tool")
                    .put("name", named.name())
                    .build();
        }
        throw JaException.invalidArgument("Unsupported tool choice: " + toolChoice);
    }

    /** Returns whether the request forces a tool and therefore must omit extended thinking. */
    private static boolean isForcedToolChoice(ToolChoice toolChoice) {
        return toolChoice instanceof ToolChoice.Required || toolChoice instanceof ToolChoice.Named;
    }

    /** Rejects tool-result attachments because this provider maps tool results as plain text. */
    private static void rejectToolResultAttachments(List<ContentBlock> content) {
        for (ContentBlock block : content) {
            if (block instanceof AttachmentContent attachment) {
                throw JaException.unsupportedMedia(
                        "Anthropic tool results support text content only; unsupported attachment modality "
                                + attachment.modality() + " with MIME type " + attachment.mimeType());
            }
        }
    }

    /** Encodes PDFs as base64 documents and text files as Anthropic native text documents. */
    private static JsonObject documentBlock(DocumentContent document) {
        if ("application/pdf".equals(document.mimeType())) {
            return JsonObject.builder()
                    .put("type", "document")
                    .put("source", JsonObject.builder()
                            .put("type", "base64")
                            .put("media_type", "application/pdf")
                            .put("data", document.base64Data())
                            .build())
                    .put("title", document.fileName())
                    .build();
        }
        return JsonObject.builder()
                .put("type", "document")
                .put("source", JsonObject.builder()
                        .put("type", "text")
                        .put("media_type", "text/plain")
                        .put("data", ProviderRequestSupport.decodeTextDocument(document))
                        .build())
                .put("title", document.fileName())
                .build();
    }

    /** Converts user text, images, and documents to Anthropic content blocks. */
    private static JsonValue userContent(List<ContentBlock> content) {
        if (content.size() == 1 && content.get(0) instanceof TextContent text) {
            return new JsonString(text.text());
        }
        List<JsonValue> values = new ArrayList<>();
        for (ContentBlock block : content) {
            if (block instanceof TextContent text) {
                values.add(JsonObject.builder()
                        .put("type", "text")
                        .put("text", text.text())
                        .build());
            } else if (block instanceof ImageContent image) {
                values.add(JsonObject.builder()
                        .put("type", "image")
                        .put("source", JsonObject.builder()
                                .put("type", "base64")
                                .put("media_type", image.mimeType())
                                .put("data", image.base64Data())
                                .build())
                        .build());
            } else if (block instanceof DocumentContent document) {
                values.add(documentBlock(document));
            } else {
                throw JaException.invalidArgument("Unsupported Anthropic user content block");
            }
        }
        return new JsonArray(values);
    }

    /** Maps normalized reasoning effort to Anthropic budget tokens. */
    private static int thinkingBudget(ThinkingLevel level) {
        return switch (level) {
            case OFF -> 0;
            case MINIMAL -> 1_024;
            case LOW -> 2_048;
            case MEDIUM -> 4_096;
            case HIGH -> 8_192;
        };
    }

    /** Indexed SSE parser for Anthropic content blocks and cumulative message usage. */
    private final class AnthropicParser implements StreamParser {
        private final AssistantMessageAccumulator accumulator;
        private final Map<Integer, BlockAssembly> blocksByIndex = new LinkedHashMap<>();
        private final List<BlockAssembly> blockOrder = new ArrayList<>();
        private boolean terminal;
        private boolean stopReasonReceived;
        private StopReason stopReason = StopReason.STOP;
        private String responseId;
        private long inputTokens;
        private long outputTokens;
        private long cacheReadTokens;
        private long cacheWriteTokens;
        private long reasoningTokens;
        private long totalTokens;

        /** Creates parser state sharing only the logical message accumulator. */
        private AnthropicParser(AssistantMessageAccumulator accumulator) {
            this.accumulator = accumulator;
        }

        /** Routes one Anthropic SSE event by its type field. */
        @Override
        public void onEvent(SseEvent event) {
            if (terminal || event.data().isBlank()) {
                return;
            }
            String rawEvent = event.data();
            JsonObject root = codec().parseObject(rawEvent);
            String type = ProviderRequestSupport.string(root, "type");
            if (type == null) {
                type = event.event();
            }
            if (type == null) {
                throw JaException.protocolError("Anthropic event is missing its type");
            }
            switch (type) {
                case "message_start" -> startMessage(root);
                case "content_block_start" -> startBlock(root, rawEvent);
                case "content_block_delta" -> appendBlockDelta(root);
                case "content_block_stop" -> finishBlock(requireBlock(root));
                case "message_delta" -> appendMessageDelta(root);
                case "message_stop" -> terminateMessage(root);
                case "error" -> throw streamError(root);
                case "ping" -> {
                    // Keepalive requires no state transition.
                }
                default -> {
                    // Ignore new compatible event types rather than failing an otherwise valid stream.
                }
            }
        }

        /** Requires message_stop, closes remaining blocks, and computes total usage. */
        @Override
        public AssistantMessage complete() {
            if (!terminal) {
                throw JaException.providerError(
                        "Anthropic stream ended before message_stop", true, null, null);
            }
            if (!stopReasonReceived) {
                throw JaException.protocolError(
                        "Anthropic stream reached message_stop without a non-empty stop_reason");
            }
            blockOrder.forEach(this::finishBlock);
            long total = totalTokens != 0 ? totalTokens : Math.addExact(inputTokens, outputTokens);
            Usage usage = new Usage(
                    inputTokens,
                    outputTokens,
                    cacheReadTokens,
                    cacheWriteTokens,
                    reasoningTokens,
                    total);
            StopReason finalReason = stopReason == StopReason.STOP && hasToolCalls()
                    ? StopReason.TOOL_USE
                    : stopReason;
            return accumulator.complete(finalReason, usage, responseId);
        }

        /** Invalidates every unfinished tool call before an error snapshot becomes visible. */
        @Override
        public void onError(JaException error) {
            for (BlockAssembly block : blockOrder) {
                if (!block.ended && block.kind == BlockKind.TOOL) {
                    int rawLength = block.hasDelta
                            ? block.deltaJson.length()
                            : block.initialInputRaw == null
                                    ? 0
                                    : block.initialInputRaw.length();
                    accumulator.invalidateToolCall(
                            block.contentIndex,
                            "Incomplete tool arguments after stream failure (raw length="
                                    + rawLength + ")");
                    block.ended = true;
                }
            }
        }

        /** Reads message identity and initial input/cache usage. */
        private void startMessage(JsonObject root) {
            JsonObject message = ProviderRequestSupport.object(root, "message");
            if (message == null) {
                throw JaException.protocolError("message_start is missing message");
            }
            responseId = ProviderRequestSupport.string(message, "id");
            accumulator.updateResponseId(responseId);
            JsonObject usage = ProviderRequestSupport.object(message, "usage");
            if (usage != null) {
                readUsage(usage);
            }
        }

        /** Starts a text, thinking, redacted-thinking, or tool-use block at its provider index. */
        private void startBlock(JsonObject root, String rawEvent) {
            int providerIndex = index(root);
            // P1-05B: Reject duplicate content_block_start for an already-allocated index
            // BEFORE creating any second assembly or emitting events. A duplicate start would
            // otherwise overwrite the indexed map while leaving both assemblies in blockOrder.
            if (blocksByIndex.containsKey(providerIndex)) {
                throw JaException.protocolError(
                        "Duplicate Anthropic content_block_start for index: " + providerIndex);
            }
            JsonObject block = ProviderRequestSupport.object(root, "content_block");
            if (block == null) {
                throw JaException.protocolError("content_block_start is missing content_block");
            }
            String type = ProviderRequestSupport.string(block, "type");
            BlockAssembly assembly;
            if ("text".equals(type)) {
                assembly = new BlockAssembly(BlockKind.TEXT, accumulator.beginText());
            } else if ("thinking".equals(type)) {
                assembly = new BlockAssembly(
                        BlockKind.THINKING,
                        accumulator.beginThinking(ProviderRequestSupport.string(block, "signature"), false));
            } else if ("redacted_thinking".equals(type)) {
                assembly = new BlockAssembly(
                        BlockKind.THINKING,
                        accumulator.beginThinking(ProviderRequestSupport.string(block, "data"), true));
            } else if ("tool_use".equals(type)) {
                String id = Objects.toString(ProviderRequestSupport.string(block, "id"), "");
                String name = Objects.toString(ProviderRequestSupport.string(block, "name"), "");
                // P1-05: Anthropic tool_use blocks carry their immutable identity in the start
                // event. Reject blank identities immediately because later deltas only carry
                // input_json fragments and can never repair a missing id or name.
                if (id.isBlank()) {
                    throw JaException.protocolError(
                            "Anthropic tool_use block at index " + providerIndex
                                    + " is missing a non-blank id");
                }
                if (name.isBlank()) {
                    throw JaException.protocolError(
                            "Anthropic tool_use block '" + id
                                    + "' is missing a non-blank name");
                }
                assembly = new BlockAssembly(
                        BlockKind.TOOL, accumulator.beginToolCall(id, name), id, name);
                // Hold the initial object until stop so an empty placeholder cannot concatenate
                // with streamed input_json_delta fragments into invalid JSON like {}{...}.
                // The raw input slice is isolated before the lenient event tree is built so
                // duplicate keys inside tool_use.input remain visible to strict parsing.
                JsonValue input = block.get("input");
                if (input != null && !(input instanceof JsonNull)) {
                    if (!(input instanceof JsonObject)) {
                        throw JaException.protocolError(
                                "Anthropic tool_use input must be a JSON object");
                    }
                    String rawBlock = extractRawObjectField(rawEvent, "content_block");
                    String rawInput = rawBlock == null
                            ? null
                            : extractRawObjectField(rawBlock, "input");
                    if (rawInput == null) {
                        throw JaException.protocolError(
                                "Anthropic tool_use input could not be isolated for strict parsing");
                    }
                    try {
                        JsonObject strictInput = codec().parseStrictObject(rawInput);
                        assembly.initialInputRaw = codec().toJson(strictInput);
                        assembly.initialInputNonEmpty = strictInput.size() > 0;
                    } catch (JaException error) {
                        // Keep a bounded parse failure on this tool call instead of aborting the
                        // whole stream or silently executing a collapsed duplicate-key object.
                        assembly.initialInputRaw = rawInput;
                        assembly.initialInputInvalid = true;
                        assembly.initialInputNonEmpty = true;
                    }
                }
            } else {
                throw JaException.protocolError("Unsupported Anthropic content block type: " + type);
            }
            blocksByIndex.put(providerIndex, assembly);
            blockOrder.add(assembly);
        }

        /** Routes a delta by both provider block index and delta type. */
        private void appendBlockDelta(JsonObject root) {
            BlockAssembly assembly = requireBlock(root);
            // P1-05B: Reject deltas targeting an already-ended block. A delta arriving after
            // content_block_stop would silently mutate finalized state or resurrect a closed block.
            if (assembly.ended) {
                throw JaException.protocolError(
                        "Anthropic content_block_delta targets already-stopped block index: "
                                + index(root));
            }
            JsonObject delta = ProviderRequestSupport.object(root, "delta");
            if (delta == null) {
                throw JaException.protocolError("content_block_delta is missing delta");
            }
            String type = ProviderRequestSupport.string(delta, "type");
            switch (Objects.toString(type, "")) {
                case "text_delta" -> {
                    requireKind(assembly, BlockKind.TEXT);
                    accumulator.appendText(
                            assembly.contentIndex,
                            Objects.toString(ProviderRequestSupport.string(delta, "text"), ""));
                }
                case "thinking_delta" -> {
                    requireKind(assembly, BlockKind.THINKING);
                    accumulator.appendThinking(
                            assembly.contentIndex,
                            Objects.toString(ProviderRequestSupport.string(delta, "thinking"), ""));
                }
                case "signature_delta" -> {
                    requireKind(assembly, BlockKind.THINKING);
                    accumulator.updateThinkingSignature(
                            assembly.contentIndex, ProviderRequestSupport.string(delta, "signature"));
                }
                case "input_json_delta" -> {
                    requireKind(assembly, BlockKind.TOOL);
                    String fragment = Objects.toString(
                            ProviderRequestSupport.string(delta, "partial_json"), "");
                    if (!fragment.isEmpty()) {
                        if (assembly.initialInputNonEmpty) {
                            throw JaException.protocolError(
                                    "Conflicting Anthropic tool_use initial input and input_json_delta");
                        }
                        assembly.hasDelta = true;
                        assembly.deltaJson.append(fragment);
                        accumulator.appendToolCall(assembly.contentIndex, fragment);
                    }
                }
                default -> throw JaException.protocolError("Unsupported Anthropic delta type: " + type);
            }
        }

        /** Reads stop_reason and cumulative output usage from message_delta. */
        private void appendMessageDelta(JsonObject root) {
            JsonObject delta = ProviderRequestSupport.object(root, "delta");
            if (delta != null) {
                String reason = ProviderRequestSupport.string(delta, "stop_reason");
                if (reason != null && !reason.isBlank()) {
                    stopReason = mapStopReason(reason);
                    stopReasonReceived = true;
                }
            }
            JsonObject usage = ProviderRequestSupport.object(root, "usage");
            if (usage != null) {
                readUsage(usage);
            }
        }

        /** Closes the stream only after a real terminal reason has been observed. */
        private void terminateMessage(JsonObject root) {
            if (!stopReasonReceived) {
                throw JaException.protocolError(
                        "Anthropic stream reached message_stop without a non-empty stop_reason");
            }
            terminal = true;
        }

        /**
         * Ends one block and parses complete tool input exactly once, rejecting future block kinds
         * explicitly instead of silently leaving their accumulated state unfinished.
         */
        private void finishBlock(BlockAssembly block) {
            if (block.ended) {
                return;
            }
            switch (block.kind) {
                case TEXT -> accumulator.endText(block.contentIndex);
                case THINKING -> accumulator.endThinking(block.contentIndex);
                case TOOL -> {
                    String raw;
                    if (block.hasDelta) {
                        raw = block.deltaJson.toString();
                    } else if (block.initialInputRaw != null) {
                        raw = block.initialInputRaw;
                        if (!block.initialInputInvalid && !raw.isEmpty()) {
                            accumulator.appendToolCall(block.contentIndex, raw);
                        }
                    } else {
                        raw = "";
                    }
                    accumulator.endToolCall(
                            block.contentIndex,
                            ProviderRequestSupport.parseToolCall(
                                    block.id, block.name, raw, codec()));
                }
                default -> throw JaException.protocolError(
                        "Unsupported Anthropic content block kind: " + block.kind);
            }
            block.ended = true;
        }

        /** Returns indexed state or rejects an invalid delta association. */
        private BlockAssembly requireBlock(JsonObject root) {
            int providerIndex = index(root);
            BlockAssembly block = blocksByIndex.get(providerIndex);
            if (block == null) {
                throw JaException.protocolError("Unknown Anthropic content block index: " + providerIndex);
            }
            return block;
        }

        /** Reads a provider content index with protocol-level overflow handling. */
        private static int index(JsonObject root) {
            try {
                return Math.toIntExact(ProviderRequestSupport.longValue(root, "index"));
            } catch (ArithmeticException error) {
                throw JaException.protocolError("Anthropic content index is out of range", error);
            }
        }

        /** Verifies that a delta matches the started block kind. */
        private static void requireKind(BlockAssembly block, BlockKind expected) {
            if (block.kind != expected) {
                throw JaException.protocolError("Anthropic delta does not match its content block type");
            }
        }

        /** Updates only fields present in a cumulative usage object, preserving message_start values. */
        private void readUsage(JsonObject usage) {
            if (present(usage, "input_tokens")) {
                inputTokens = ProviderRequestSupport.longValue(usage, "input_tokens");
            }
            if (present(usage, "output_tokens")) {
                outputTokens = ProviderRequestSupport.longValue(usage, "output_tokens");
            }
            if (present(usage, "cache_read_input_tokens")) {
                cacheReadTokens = ProviderRequestSupport.longValue(usage, "cache_read_input_tokens");
            }
            if (present(usage, "cache_creation_input_tokens")) {
                cacheWriteTokens = ProviderRequestSupport.longValue(usage, "cache_creation_input_tokens");
            }
            if (present(usage, "reasoning_tokens")) {
                reasoningTokens = ProviderRequestSupport.longValue(usage, "reasoning_tokens");
            }
            if (present(usage, "total_tokens")) {
                totalTokens = ProviderRequestSupport.longValue(usage, "total_tokens");
            }
            accumulator.updateUsage(new Usage(
                    inputTokens,
                    outputTokens,
                    cacheReadTokens,
                    cacheWriteTokens,
                    reasoningTokens,
                    totalTokens));
        }

        /** Returns whether a usage field is present and not JSON null. */
        private static boolean present(JsonObject object, String key) {
            JsonValue value = object.get(key);
            return value != null && !(value instanceof JsonNull);
        }

        /** Returns whether any tool block has started. */
        private boolean hasToolCalls() {
            return blockOrder.stream().anyMatch(block -> block.kind == BlockKind.TOOL);
        }

        /** Maps Anthropic stop reasons without silently accepting unknown terminal states. */
        private static StopReason mapStopReason(String reason) {
            return switch (reason) {
                case "end_turn", "stop_sequence" -> StopReason.STOP;
                case "max_tokens" -> StopReason.LENGTH;
                case "tool_use" -> StopReason.TOOL_USE;
                case "refusal" -> throw JaException.providerError(
                        "Anthropic refused the response", false, null, null);
                default -> throw JaException.protocolError("Unknown Anthropic stop_reason: " + reason);
            };
        }

        /** Maps stream error payloads, preserving retryability for overload/rate limits and classifying overflow. */
        private JaException streamError(JsonObject root) {
            JsonValue errorValue = root.get("error");
            JsonObject error = errorValue instanceof JsonObject object ? object : root;
            String type = ProviderRequestSupport.optionalString(error, "type");
            String code = ProviderRequestSupport.optionalString(error, "code");
            String message = errorValue instanceof JsonString string
                    ? string.value()
                    : Objects.toString(
                            ProviderRequestSupport.optionalString(error, "message"), "Anthropic stream error");
            if ("overloaded_error".equals(type)) {
                return JaException.providerError(message, true, null, null);
            }
            if ("rate_limit_error".equals(type)) {
                return JaException.rateLimited(message, null, null);
            }
            return ContextOverflowClassifier.classify(null, code, type, message, null)
                    .map(classified -> JaException.of(
                            classified.errorCode(), false, null, null, message, null))
                    .orElseGet(() -> JaException.providerError(message, false, null, null));
        }
    }

    /** Content block kind used to validate delta routing. */
    private enum BlockKind {
        TEXT,
        THINKING,
        TOOL
    }

    /**
     * Finds a raw JSON member value inside an already validated object without reserializing it.
     *
     * <p>Anthropic content_block_start carries tool_use.input inside the same event envelope as
     * status metadata. Parsing the envelope into a tree first would collapse duplicate input keys,
     * so this scanner slices the exact raw value for strict parsing while the later tree parse only
     * supplies metadata such as block type, id, and name.
     */
    private static String extractRawObjectField(String json, String fieldName) {
        int objectStart = skipJsonWhitespace(json, 0);
        if (objectStart >= json.length() || json.charAt(objectStart) != '{') {
            throw JaException.protocolError("Anthropic event root must be a JSON object");
        }
        int index = skipJsonWhitespace(json, objectStart + 1);
        if (index < json.length() && json.charAt(index) == '}') {
            return null;
        }
        String found = null;
        while (index < json.length()) {
            if (json.charAt(index) != '"') {
                throw JaException.protocolError("Anthropic event object field is malformed");
            }
            int keyEnd = findJsonStringEnd(json, index);
            String key = decodeJsonString(json, index, keyEnd);
            index = skipJsonWhitespace(json, keyEnd);
            if (index >= json.length() || json.charAt(index) != ':') {
                throw JaException.protocolError("Anthropic event object is missing a separator");
            }
            int valueStart = skipJsonWhitespace(json, index + 1);
            int valueEnd = findJsonValueEnd(json, valueStart);
            if (fieldName.equals(key)) {
                found = json.substring(valueStart, valueEnd);
            }
            index = skipJsonWhitespace(json, valueEnd);
            if (index >= json.length()) {
                break;
            }
            char next = json.charAt(index);
            if (next == ',') {
                index = skipJsonWhitespace(json, index + 1);
                continue;
            }
            if (next == '}') {
                break;
            }
            throw JaException.protocolError("Anthropic event object is malformed");
        }
        return found;
    }

    /** Returns the exclusive end offset of a JSON string token beginning at its quote. */
    private static int findJsonStringEnd(String json, int quoteStart) {
        int index = quoteStart + 1;
        while (index < json.length()) {
            char current = json.charAt(index);
            if (current == '\\') {
                index += 2;
                continue;
            }
            if (current == '"') {
                return index + 1;
            }
            index++;
        }
        throw JaException.protocolError("Anthropic event contains an unterminated string");
    }

    /** Returns the exclusive end offset of any JSON value beginning at the supplied offset. */
    private static int findJsonValueEnd(String json, int valueStart) {
        if (valueStart >= json.length()) {
            throw JaException.protocolError("Anthropic event value is missing");
        }
        char first = json.charAt(valueStart);
        if (first == '"') {
            return findJsonStringEnd(json, valueStart);
        }
        if (first == '{' || first == '[') {
            int depth = 0;
            int index = valueStart;
            while (index < json.length()) {
                char current = json.charAt(index);
                if (current == '"') {
                    index = findJsonStringEnd(json, index);
                    continue;
                }
                if (current == '{' || current == '[') {
                    depth++;
                } else if (current == '}' || current == ']') {
                    depth--;
                    if (depth == 0) {
                        return index + 1;
                    }
                }
                index++;
            }
            throw JaException.protocolError("Anthropic event value is unterminated");
        }
        int index = valueStart;
        while (index < json.length()) {
            char current = json.charAt(index);
            if (current == ',' || current == '}' || current == ']'
                    || Character.isWhitespace(current)) {
                break;
            }
            index++;
        }
        if (index == valueStart) {
            throw JaException.protocolError("Anthropic event value is malformed");
        }
        return index;
    }

    /** Decodes a JSON string token for exact field-name comparison. */
    private static String decodeJsonString(String json, int quoteStart, int quoteEnd) {
        StringBuilder decoded = new StringBuilder(quoteEnd - quoteStart);
        int index = quoteStart + 1;
        while (index < quoteEnd - 1) {
            char current = json.charAt(index);
            if (current != '\\') {
                decoded.append(current);
                index++;
                continue;
            }
            if (index + 1 >= quoteEnd - 1) {
                throw JaException.protocolError("Anthropic event string escape is malformed");
            }
            char escaped = json.charAt(index + 1);
            switch (escaped) {
                case '"' -> decoded.append('"');
                case '\\' -> decoded.append('\\');
                case '/' -> decoded.append('/');
                case 'b' -> decoded.append('\b');
                case 'f' -> decoded.append('\f');
                case 'n' -> decoded.append('\n');
                case 'r' -> decoded.append('\r');
                case 't' -> decoded.append('\t');
                case 'u' -> {
                    if (index + 5 >= quoteEnd) {
                        throw JaException.protocolError("Anthropic event unicode escape is malformed");
                    }
                    int code = parseHex4(json, index + 2);
                    decoded.append((char) code);
                    index += 4;
                }
                default -> throw JaException.protocolError(
                        "Anthropic event string escape is invalid");
            }
            index += 2;
        }
        return decoded.toString();
    }

    /** Parses four hexadecimal digits for a JSON unicode escape. */
    private static int parseHex4(String json, int start) {
        int value = 0;
        for (int offset = 0; offset < 4; offset++) {
            int digit = Character.digit(json.charAt(start + offset), 16);
            if (digit < 0) {
                throw JaException.protocolError("Anthropic event unicode escape is invalid");
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    /** Skips JSON whitespace starting at the supplied offset. */
    private static int skipJsonWhitespace(String json, int start) {
        int index = start;
        while (index < json.length() && Character.isWhitespace(json.charAt(index))) {
            index++;
        }
        return index;
    }

    /** Mutable assembly state for one provider-indexed content block. */
    private static final class BlockAssembly {
        private final BlockKind kind;
        private final int contentIndex;
        private final String id;
        private final String name;
        private String initialInputRaw;
        private boolean initialInputNonEmpty;
        private boolean initialInputInvalid;
        private final StringBuilder deltaJson = new StringBuilder();
        private boolean hasDelta;
        private boolean ended;

        /** Creates a text or thinking block without tool identity. */
        private BlockAssembly(BlockKind kind, int contentIndex) {
            this(kind, contentIndex, "", "");
        }

        /** Creates a block with optional tool identity tracked apart from initial input state. */
        private BlockAssembly(BlockKind kind, int contentIndex, String id, String name) {
            this.kind = kind;
            this.contentIndex = contentIndex;
            this.id = id;
            this.name = name;
        }
    }
}
