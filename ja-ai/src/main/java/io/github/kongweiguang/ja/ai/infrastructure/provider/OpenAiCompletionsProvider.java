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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import okhttp3.OkHttpClient;

/**
 * OpenAI chat-completions SSE adapter with parallel tool-fragment and reasoning support.
 *
 * @author kongweiguang
 */
public final class OpenAiCompletionsProvider extends AbstractStreamingProvider {
    /** Creates a provider with the default Jackson codec. */
    public OpenAiCompletionsProvider(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        super(transport, credentials, retryPolicy);
    }

    /** Creates a provider with explicit codec and strategy ports. */
    public OpenAiCompletionsProvider(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        super(transport, codec, credentials, retryPolicy);
    }

    /** Creates a provider around a caller-owned OkHttp client. */
    public OpenAiCompletionsProvider(
            OkHttpClient client, CredentialResolver credentials, RetryPolicy retryPolicy) {
        this(new OkHttpTransport(client), credentials, retryPolicy);
    }

    /** Returns the open protocol route identifier. */
    @Override
    public String api() {
        return ModelApi.OPENAI_COMPLETIONS;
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

    /**
     * Builds a chat/completions request, keeping the stable prefix ahead of dynamic context and
     * applying compatibility extensions last.
     */
    @Override
    protected HttpRequestSpec buildRequest(CompletionRequest request, String credential) {
        CompatibilityProfile compatibility = request.model().compatibility();
        PromptCachePolicy cachePolicy = ProviderRequestSupport.cachePolicy(request);
        JsonObject.Builder body = JsonObject.builder()
                .put("model", request.model().model())
                .put("stream", true);

        // Trailing system/developer placement keeps both systemPrompt and prior history byte-stable
        // across turns so prefix caches are not invalidated by volatile per-turn context.
        String systemRole = compatibility.useDeveloperRole() ? "developer" : "system";
        List<JsonValue> messages = new ArrayList<>();
        if (request.systemPrompt() != null) {
            messages.add(systemMessage(systemRole, request.systemPrompt()));
        }
        for (Message message : request.messages()) {
            messages.add(toMessage(message, compatibility));
        }
        String dynamicContext = request.dynamicContextPrompt();
        if (dynamicContext != null && !dynamicContext.isBlank()) {
            messages.add(systemMessage(systemRole, dynamicContext));
        }
        body.put("messages", new JsonArray(messages));

        if (!request.tools().isEmpty()) {
            List<JsonValue> tools = new ArrayList<>();
            for (ToolDefinition tool : request.tools()) {
                tools.add(JsonObject.builder()
                        .put("type", "function")
                        .put("function", JsonObject.builder()
                                .put("name", tool.name())
                                .put("description", tool.description())
                                .put("parameters", tool.parameters())
                                .build())
                        .build());
            }
            body.put("tools", new JsonArray(tools));
        }
        if (request.responseFormat() != null) {
            ResponseFormat format = request.responseFormat();
            body.put("response_format", JsonObject.builder()
                    .put("type", "json_schema")
                    .put("json_schema", JsonObject.builder()
                            .put("name", format.name())
                            .put("strict", format.strict())
                            .put("schema", format.schema())
                            .build())
                    .build());
        }
        JsonValue toolChoice = encodeToolChoice(request.toolChoice());
        if (toolChoice != null) {
            body.put("tool_choice", toolChoice);
        }
        if (compatibility.supportsStreamUsage()) {
            body.put("stream_options", JsonObject.builder().put("include_usage", true).build());
        }
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (request.maxTokens() != null) {
            body.put("max_tokens", request.maxTokens().longValue());
        }
        if (compatibility.supportsReasoningEffort()
                && request.thinkingLevel() != ThinkingLevel.OFF) {
            body.put("reasoning_effort", request.thinkingLevel().name().toLowerCase(Locale.ROOT));
        }
        if (cachePolicy.isEnabled()) {
            if (cachePolicy.cacheKey() != null) {
                body.put("prompt_cache_key", cachePolicy.cacheKey());
            }
            if (cachePolicy.retention() != null) {
                body.put("prompt_cache_retention", cachePolicy.retention());
            }
        }
        ProviderRequestSupport.applyExtraBody(body, compatibility, codec());

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + credential);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "text/event-stream");
        headers.putAll(ProviderRequestSupport.headers(request, compatibility));
        return HttpRequestSpec.post(
                request.model().endpoint(), headers, codec().toJson(body.build()));
    }

    /** Creates fresh per-attempt SSE assembly state. */
    @Override
    protected StreamParser createParser(
            CompletionRequest request, AssistantMessageAccumulator accumulator) {
        return new CompletionsParser(request, accumulator);
    }

    /** Converts one domain message to its OpenAI chat representation. */
    private JsonObject toMessage(Message message, CompatibilityProfile compatibility) {
        if (message instanceof SystemMessage system) {
            return systemMessage(
                    compatibility.useDeveloperRole() ? "developer" : "system",
                    ProviderRequestSupport.renderSystem(system));
        }
        if (message instanceof UserMessage user) {
            return JsonObject.builder()
                    .put("role", "user")
                    .put("content", userContent(user.content()))
                    .build();
        }
        if (message instanceof AssistantMessage assistant) {
            JsonObject.Builder converted = JsonObject.builder().put("role", "assistant");
            String text = ProviderRequestSupport.text(assistant.content());
            if (text.isEmpty()) {
                converted.putNull("content");
            } else {
                converted.put("content", text);
            }
            if (!assistant.thinking().isEmpty()
                    && compatibility.reasoningContentField() != null) {
                converted.put(compatibility.reasoningContentField(), assistant.thinking());
            }
            if (assistant.hasToolCalls()) {
                List<JsonValue> calls = new ArrayList<>();
                for (ToolCall call : assistant.toolCalls()) {
                    if (call.hasArgumentsError()) {
                        throw JaException.invalidArgument(
                                "Cannot replay invalid tool call arguments: " + call.id());
                    }
                    calls.add(JsonObject.builder()
                            .put("id", call.id())
                            .put("type", "function")
                            .put("function", JsonObject.builder()
                                    .put("name", call.name())
                                    .put("arguments", codec().toJson(call.arguments()))
                                    .build())
                            .build());
                }
                converted.put("tool_calls", new JsonArray(calls));
            }
            return converted.build();
        }
        if (message instanceof ToolResultMessage result) {
            rejectToolResultAttachments(result.content());
            return JsonObject.builder()
                    .put("role", "tool")
                    .put("tool_call_id", result.toolCallId())
                    .put("name", result.toolName())
                    .put("content", ProviderRequestSupport.text(result.content()))
                    .build();
        }
        throw JaException.internalError("Unsupported message type: " + message.getClass().getName(), null);
    }

    /** Creates a system or developer message with plain text content. */
    private static JsonObject systemMessage(String role, String content) {
        return JsonObject.builder().put("role", role).put("content", content).build();
    }

    /**
     * Maps provider-neutral tool selection onto OpenAI chat-completions wire objects.
     *
     * <p>Automatic selection stays omitted so pre-existing requests keep their exact body shape;
     * every explicit mode is serialized so callers can forbid or force tools deterministically.
     */
    private static JsonValue encodeToolChoice(ToolChoice toolChoice) {
        if (toolChoice instanceof ToolChoice.Auto) {
            return null;
        }
        if (toolChoice instanceof ToolChoice.None) {
            return new JsonString("none");
        }
        if (toolChoice instanceof ToolChoice.Required) {
            return new JsonString("required");
        }
        if (toolChoice instanceof ToolChoice.Named named) {
            return JsonObject.builder()
                    .put("type", "function")
                    .put("function", JsonObject.builder().put("name", named.name()).build())
                    .build();
        }
        throw JaException.invalidArgument("Unsupported tool choice: " + toolChoice);
    }

    /** Rejects tool-result attachments because this provider maps tool results as plain text. */
    private static void rejectToolResultAttachments(List<ContentBlock> content) {
        for (ContentBlock block : content) {
            if (block instanceof AttachmentContent attachment) {
                throw JaException.unsupportedMedia(
                        "OpenAI tool results support text content only; unsupported attachment modality "
                                + attachment.modality() + " with MIME type " + attachment.mimeType());
            }
        }
    }

    /** Converts text, images, and documents to OpenAI content while rejecting assistant-only blocks. */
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
                        .put("type", "image_url")
                        .put("image_url", JsonObject.builder()
                                .put("url", "data:" + image.mimeType() + ";base64," + image.base64Data())
                                .build())
                        .build());
            } else if (block instanceof DocumentContent document) {
                values.add(documentContent(document));
            } else {
                throw JaException.invalidArgument("Unsupported user content block: " + block.getClass().getName());
            }
        }
        return new JsonArray(values);
    }

    /** Encodes PDFs as OpenAI file inputs and text documents as delimited text blocks. */
    private static JsonValue documentContent(DocumentContent document) {
        if ("application/pdf".equals(document.mimeType())) {
            return JsonObject.builder()
                    .put("type", "file")
                    .put("file", JsonObject.builder()
                            .put("filename", document.fileName())
                            .put("file_data", "data:application/pdf;base64," + document.base64Data())
                            .build())
                    .build();
        }
        return JsonObject.builder()
                .put("type", "text")
                .put("text", ProviderRequestSupport.delimitedDocument(document))
                .build();
    }

    /** Mutable protocol assembly for one attempt; no state is shared across HTTP responses. */
    private final class CompletionsParser implements StreamParser {
        private final CompletionRequest request;
        private final AssistantMessageAccumulator accumulator;
        private final Map<Integer, ToolAssembly> toolsByProviderIndex = new LinkedHashMap<>();
        private final List<ToolAssembly> toolOrder = new ArrayList<>();
        private Integer activeText;
        private Integer activeThinking;
        private boolean doneMarker;
        private StopReason stopReason = StopReason.STOP;
        private Usage usage = Usage.ZERO;
        private String responseId;

        /** Creates parser state linked to the logical request's shared accumulator. */
        private CompletionsParser(CompletionRequest request, AssistantMessageAccumulator accumulator) {
            this.request = request;
            this.accumulator = accumulator;
        }

        /** Decodes one chunk and routes each delta to its independent block assembler. */
        @Override
        public void onEvent(SseEvent event) {
            if (doneMarker) {
                return;
            }
            if (event.isDoneMarker()) {
                doneMarker = true;
                return;
            }
            if (event.data().isBlank()) {
                return;
            }
            JsonObject root = codec().parseObject(event.data());
            raiseProviderError(root);
            String id = ProviderRequestSupport.string(root, "id");
            if (id != null) {
                responseId = id;
                accumulator.updateResponseId(id);
            }
            JsonObject usageObject = ProviderRequestSupport.object(root, "usage");
            if (usageObject != null) {
                usage = parseUsage(usageObject);
                accumulator.updateUsage(usage);
            }
            JsonArray choices = ProviderRequestSupport.array(root, "choices");
            if (choices == null || choices.size() == 0) {
                return;
            }
            JsonObject choice = ProviderRequestSupport.objectAt(choices, 0);
            JsonObject delta = ProviderRequestSupport.object(choice, "delta");
            if (delta != null) {
                String reasoningField = request.model().compatibility().reasoningContentField();
                if (reasoningField != null) {
                    String reasoning = ProviderRequestSupport.string(delta, reasoningField);
                    if (reasoning != null && !reasoning.isEmpty()) {
                        appendThinking(reasoning);
                    }
                }
                String text = ProviderRequestSupport.string(delta, "content");
                if (text != null && !text.isEmpty()) {
                    appendText(text);
                }
                JsonArray toolCalls = ProviderRequestSupport.array(delta, "tool_calls");
                if (toolCalls != null) {
                    appendToolCalls(toolCalls);
                }
            }
            String finishReason = ProviderRequestSupport.string(choice, "finish_reason");
            if (finishReason != null && !finishReason.isEmpty()) {
                stopReason = mapFinishReason(finishReason);
            }
        }

        /** Requires [DONE], closes open blocks, and parses complete tool argument texts. */
        @Override
        public AssistantMessage complete() {
            if (!doneMarker) {
                throw JaException.providerError(
                        "OpenAI completions stream ended before [DONE]", true, null, null);
            }
            closeText();
            closeThinking();
            for (ToolAssembly assembly : toolOrder) {
                finishToolCall(assembly);
            }
            StopReason finalReason = stopReason == StopReason.STOP && !toolOrder.isEmpty()
                    ? StopReason.TOOL_USE
                    : stopReason;
            return accumulator.complete(finalReason, usage, responseId);
        }

        /** Prevents incomplete argument fragments from appearing as executable calls in the error message. */
        @Override
        public void onError(JaException error) {
            for (ToolAssembly assembly : toolOrder) {
                if (!assembly.ended) {
                    accumulator.invalidateToolCall(
                            assembly.contentIndex,
                            "Incomplete tool arguments after stream failure (raw length="
                                    + assembly.raw.length() + ")");
                    assembly.ended = true;
                }
            }
        }

        /** Appends visible text, closing reasoning when the provider switches modalities. */
        private void appendText(String text) {
            closeThinking();
            if (activeText == null) {
                activeText = accumulator.beginText();
            }
            accumulator.appendText(activeText, text);
        }

        /** Appends reasoning, closing text when reasoning resumes. */
        private void appendThinking(String thinking) {
            closeText();
            if (activeThinking == null) {
                activeThinking = accumulator.beginThinking();
            }
            accumulator.appendThinking(activeThinking, thinking);
        }

        /** Ends the current text block if present. */
        private void closeText() {
            if (activeText != null) {
                accumulator.endText(activeText);
                activeText = null;
            }
        }

        /** Ends the current reasoning block if present. */
        private void closeThinking() {
            if (activeThinking != null) {
                accumulator.endThinking(activeThinking);
                activeThinking = null;
            }
        }

        /** Routes interleaved tool fragments by provider index rather than arrival order alone. */
        private void appendToolCalls(JsonArray calls) {
            closeText();
            closeThinking();
            for (int index = 0; index < calls.size(); index++) {
                JsonObject call = ProviderRequestSupport.objectAt(calls, index);
                int providerIndex = providerIndex(call);
                JsonObject function = ProviderRequestSupport.object(call, "function");
                ToolAssembly assembly = toolsByProviderIndex.get(providerIndex);
                if (assembly == null) {
                    String id = function == null ? "" : Objects.toString(
                            ProviderRequestSupport.string(call, "id"), "");
                    String name = function == null
                            ? ""
                            : Objects.toString(ProviderRequestSupport.string(function, "name"), "");
                    assembly = new ToolAssembly(
                            accumulator.beginToolCall(id, name), id, name);
                    toolsByProviderIndex.put(providerIndex, assembly);
                    toolOrder.add(assembly);
                }
                // P1-05: Ignore blank identity placeholders in subsequent deltas once a non-blank
                // value is set, and reject conflicting non-blank identities as protocol errors.
                // A compatible gateway emitting empty "" placeholders must not erase a valid
                // identity assembled from earlier chunks.
                String id = ProviderRequestSupport.string(call, "id");
                if (id != null && !id.isBlank()) {
                    if (assembly.id != null && !assembly.id.isBlank() && !assembly.id.equals(id)) {
                        throw JaException.protocolError(
                                "Conflicting OpenAI tool call id for index " + providerIndex
                                        + ": already '" + assembly.id + "' but delta supplies '" + id + "'");
                    }
                    assembly.id = id;
                    // P1-05C: Synchronize the resolved identity into the accumulator immediately
                    // so an interrupted stream never exposes pending placeholder sentinels.
                    accumulator.updateToolCallIdentity(assembly.contentIndex, id, null);
                }
                if (function != null) {
                    String name = ProviderRequestSupport.string(function, "name");
                    if (name != null && !name.isBlank()) {
                        if (assembly.name != null && !assembly.name.isBlank()
                                && !assembly.name.equals(name)) {
                            throw JaException.protocolError(
                                    "Conflicting OpenAI tool call name for index " + providerIndex
                                            + ": already '" + assembly.name
                                            + "' but delta supplies '" + name + "'");
                        }
                        assembly.name = name;
                        // P1-05C: Synchronize the resolved identity into the accumulator.
                        accumulator.updateToolCallIdentity(assembly.contentIndex, null, name);
                    }
                    String fragment = ProviderRequestSupport.string(function, "arguments");
                    if (fragment != null && !fragment.isEmpty()) {
                        assembly.raw.append(fragment);
                        accumulator.appendToolCall(assembly.contentIndex, fragment);
                    }
                }
            }
        }

        /** Parses a non-negative provider tool index and reports overflow as a protocol failure. */
        private static int providerIndex(JsonObject call) {
            try {
                int index = Math.toIntExact(ProviderRequestSupport.longValue(call, "index"));
                if (index < 0) {
                    throw JaException.protocolError("OpenAI tool index cannot be negative");
                }
                return index;
            } catch (ArithmeticException error) {
                throw JaException.protocolError("OpenAI tool index is out of range", error);
            }
        }

        /**
         * Parses and emits one complete tool call exactly once.
         *
         * <p>P1-05: Finalized calls must carry a non-blank {@code id} and {@code name}; a stream
         * that never delivered a real identity is a protocol failure rather than a silent
         * blank-identifier call that would break tool-result correlation.
         */
        private void finishToolCall(ToolAssembly assembly) {
            if (assembly.ended) {
                return;
            }
            if (assembly.id == null || assembly.id.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI tool call at content index " + assembly.contentIndex
                                + " finished without a non-blank id");
            }
            if (assembly.name == null || assembly.name.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI tool call '" + assembly.id
                                + "' finished without a non-blank name");
            }
            ToolCall call = ProviderRequestSupport.parseToolCall(
                    assembly.id, assembly.name, assembly.raw.toString(), codec());
            accumulator.endToolCall(assembly.contentIndex, call);
            assembly.ended = true;
        }

        /** Maps known finish reasons and rejects silent unknown-state fallback. */
        private static StopReason mapFinishReason(String reason) {
            return switch (reason) {
                case "stop", "stop_sequence" -> StopReason.STOP;
                case "length", "max_tokens" -> StopReason.LENGTH;
                case "tool_calls", "function_call" -> StopReason.TOOL_USE;
                case "content_filter", "refusal" -> throw JaException.providerError(
                        "Model output was filtered: " + reason, false, null, null);
                default -> throw JaException.protocolError("Unknown OpenAI finish_reason: " + reason);
            };
        }

        /** Parses cumulative OpenAI usage including cache and reasoning subsets. */
        private static Usage parseUsage(JsonObject usage) {
            long input = ProviderRequestSupport.longValue(usage, "prompt_tokens");
            long output = ProviderRequestSupport.longValue(usage, "completion_tokens");
            long cacheRead = 0;
            long cacheWrite = ProviderRequestSupport.longValue(usage, "cache_write_tokens");
            JsonObject promptDetails = ProviderRequestSupport.object(usage, "prompt_tokens_details");
            if (promptDetails != null) {
                cacheRead = ProviderRequestSupport.longValue(promptDetails, "cached_tokens");
                if (cacheWrite == 0) {
                    cacheWrite = ProviderRequestSupport.longValue(promptDetails, "cache_write_tokens");
                }
            }
            long reasoning = 0;
            JsonObject completionDetails = ProviderRequestSupport.object(usage, "completion_tokens_details");
            if (completionDetails != null) {
                reasoning = ProviderRequestSupport.longValue(completionDetails, "reasoning_tokens");
            }
            long total = ProviderRequestSupport.longValue(usage, "total_tokens");
            if (total == 0 && (input != 0 || output != 0)) {
                total = Math.addExact(input, output);
            }
            return new Usage(input, output, cacheRead, cacheWrite, reasoning, total);
        }

        /** Raises an error payload even when a gateway returned HTTP 200. */
        private void raiseProviderError(JsonObject root) {
            JsonValue error = root.get("error");
            if (error == null || error instanceof JsonNull) {
                return;
            }
            String code = ProviderRequestSupport.optionalString(root, "code");
            String type = ProviderRequestSupport.optionalString(root, "type");
            String rawMessage;
            if (error instanceof JsonObject object) {
                String nestedCode = ProviderRequestSupport.optionalString(object, "code");
                if (nestedCode != null) {
                    code = nestedCode;
                }
                String nestedType = ProviderRequestSupport.optionalString(object, "type");
                if (nestedType != null) {
                    type = nestedType;
                }
                String nestedMessage = ProviderRequestSupport.optionalString(object, "message");
                rawMessage = nestedMessage != null ? nestedMessage : error.toString();
            } else if (error instanceof JsonString string) {
                rawMessage = string.value();
            } else {
                rawMessage = codec().toJson(error);
            }
            String diagnostic = "OpenAI stream error: " + rawMessage;
            throw ContextOverflowClassifier.classify(null, code, type, rawMessage, null)
                    .map(classified -> JaException.of(
                            classified.errorCode(), false, null, null, diagnostic, null))
                    .orElseGet(() -> JaException.providerError(diagnostic, false, null, null));
        }
    }

    /** Complete raw state for one provider-indexed tool call. */
    private static final class ToolAssembly {
        private final int contentIndex;
        private final StringBuilder raw = new StringBuilder();
        private String id;
        private String name;
        private boolean ended;

        /** Creates assembly state after the corresponding start event has been emitted. */
        private ToolAssembly(int contentIndex, String id, String name) {
            this.contentIndex = contentIndex;
            this.id = id;
            this.name = name;
        }
    }
}
