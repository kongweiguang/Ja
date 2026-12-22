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
 * OpenAI Responses SSE adapter with item-correlated reasoning, text, and function arguments.
 *
 * @author kongweiguang
 */
public final class OpenAiResponsesProvider extends AbstractStreamingProvider {
    /** Creates a provider with the default Jackson codec. */
    public OpenAiResponsesProvider(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        super(transport, credentials, retryPolicy);
    }

    /** Creates a provider with explicit codec and strategy ports. */
    public OpenAiResponsesProvider(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        super(transport, codec, credentials, retryPolicy);
    }

    /** Creates a provider around a caller-owned OkHttp client. */
    public OpenAiResponsesProvider(
            OkHttpClient client, CredentialResolver credentials, RetryPolicy retryPolicy) {
        this(new OkHttpTransport(client), credentials, retryPolicy);
    }

    /** Returns the responses protocol route identifier. */
    @Override
    public String api() {
        return ModelApi.OPENAI_RESPONSES;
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
     * Builds a Responses API request using input items and function tool schemas while keeping
     * instructions byte-stable ahead of volatile dynamic context.
     */
    @Override
    protected HttpRequestSpec buildRequest(CompletionRequest request, String credential) {
        CompatibilityProfile compatibility = request.model().compatibility();
        PromptCachePolicy cachePolicy = ProviderRequestSupport.cachePolicy(request);
        JsonObject.Builder body = JsonObject.builder()
                .put("model", request.model().model())
                .put("stream", true);
        if (request.systemPrompt() != null) {
            body.put("instructions", request.systemPrompt());
        }
        List<JsonValue> input = new ArrayList<>();
        for (Message message : request.messages()) {
            input.addAll(toInputItems(message));
        }
        // Emit dynamicContextPrompt as a trailing developer item so instructions, tools, and prior
        // input items remain prefix-stable across turns.
        String dynamicContext = request.dynamicContextPrompt();
        if (dynamicContext != null && !dynamicContext.isBlank()) {
            input.add(inputMessage("developer", dynamicContext));
        }
        body.put("input", new JsonArray(input));
        if (!request.tools().isEmpty()) {
            List<JsonValue> tools = new ArrayList<>();
            for (ToolDefinition tool : request.tools()) {
                tools.add(JsonObject.builder()
                        .put("type", "function")
                        .put("name", tool.name())
                        .put("description", tool.description())
                        .put("parameters", tool.parameters())
                        .build());
            }
            body.put("tools", new JsonArray(tools));
        }
        if (request.responseFormat() != null) {
            ResponseFormat format = request.responseFormat();
            body.put("text", JsonObject.builder()
                    .put("format", JsonObject.builder()
                            .put("type", "json_schema")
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
        if (compatibility.supportsReasoningEffort()
                && request.thinkingLevel() != ThinkingLevel.OFF) {
            body.put("reasoning", JsonObject.builder()
                    .put("effort", request.thinkingLevel().name().toLowerCase(Locale.ROOT))
                    .put("summary", "auto")
                    .build());
        }
        if (request.temperature() != null) {
            body.put("temperature", request.temperature());
        }
        if (request.maxTokens() != null) {
            body.put("max_output_tokens", request.maxTokens().longValue());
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

    /** Creates fresh item-correlated parser state for each HTTP attempt. */
    @Override
    protected StreamParser createParser(
            CompletionRequest request, AssistantMessageAccumulator accumulator) {
        return new ResponsesParser(accumulator);
    }

    /** Converts domain history to Responses input messages and function call items. */
    private List<JsonValue> toInputItems(Message message) {
        List<JsonValue> items = new ArrayList<>();
        if (message instanceof SystemMessage system) {
            items.add(inputMessage("system", ProviderRequestSupport.renderSystem(system)));
        } else if (message instanceof UserMessage user) {
            if (user.content().size() == 1
                    && user.content().get(0) instanceof TextContent text) {
                items.add(inputMessage("user", text.text()));
            } else {
                List<JsonValue> content = new ArrayList<>();
                for (ContentBlock block : user.content()) {
                    if (block instanceof TextContent text) {
                        content.add(JsonObject.builder()
                                .put("type", "input_text")
                                .put("text", text.text())
                                .build());
                    } else if (block instanceof ImageContent image) {
                        content.add(JsonObject.builder()
                                .put("type", "input_image")
                                .put("image_url", "data:" + image.mimeType()
                                        + ";base64," + image.base64Data())
                                .build());
                    } else if (block instanceof DocumentContent document) {
                        content.add(documentContent(document));
                    } else {
                        throw JaException.invalidArgument("Unsupported Responses user content block");
                    }
                }
                items.add(JsonObject.builder()
                        .put("role", "user")
                        .put("content", new JsonArray(content))
                        .build());
            }
        } else if (message instanceof AssistantMessage assistant) {
            String text = ProviderRequestSupport.text(assistant.content());
            if (!text.isEmpty()) {
                items.add(JsonObject.builder()
                        .put("role", "assistant")
                        .put("content", new JsonArray(List.of(JsonObject.builder()
                                .put("type", "output_text")
                                .put("text", text)
                                .build())))
                        .build());
            }
            for (ToolCall call : assistant.toolCalls()) {
                if (call.hasArgumentsError()) {
                    throw JaException.invalidArgument(
                            "Cannot replay invalid tool call arguments: " + call.id());
                }
                items.add(JsonObject.builder()
                        .put("type", "function_call")
                        .put("call_id", call.id())
                        .put("name", call.name())
                        .put("arguments", codec().toJson(call.arguments()))
                        .build());
            }
        } else if (message instanceof ToolResultMessage result) {
            rejectToolResultAttachments(result.content());
            items.add(JsonObject.builder()
                    .put("type", "function_call_output")
                    .put("call_id", result.toolCallId())
                    .put("output", ProviderRequestSupport.text(result.content()))
                    .build());
        } else {
            throw JaException.internalError("Unsupported message type: " + message.getClass().getName(), null);
        }
        return items;
    }

    /**
     * Maps provider-neutral tool selection onto Responses API wire objects.
     *
     * <p>Automatic selection stays omitted for wire compatibility with existing requests; explicit
     * modes use the Responses-specific flat named-function shape rather than chat-completions nesting.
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
                    .put("name", named.name())
                    .build();
        }
        throw JaException.invalidArgument("Unsupported tool choice: " + toolChoice);
    }

    /** Rejects tool-result attachments because this provider maps tool results as plain text. */
    private static void rejectToolResultAttachments(List<ContentBlock> content) {
        for (ContentBlock block : content) {
            if (block instanceof AttachmentContent attachment) {
                throw JaException.unsupportedMedia(
                        "OpenAI Responses tool results support text content only; unsupported attachment modality "
                                + attachment.modality() + " with MIME type " + attachment.mimeType());
            }
        }
    }

    /** Encodes PDFs as Responses input_file items and text documents as delimited input_text. */
    private static JsonObject documentContent(DocumentContent document) {
        if ("application/pdf".equals(document.mimeType())) {
            return JsonObject.builder()
                    .put("type", "input_file")
                    .put("filename", document.fileName())
                    .put("file_data", "data:application/pdf;base64," + document.base64Data())
                    .build();
        }
        return JsonObject.builder()
                .put("type", "input_text")
                .put("text", ProviderRequestSupport.delimitedDocument(document))
                .build();
    }

    /** Creates a plain input message accepted by the Responses API. */
    private static JsonObject inputMessage(String role, String text) {
        return JsonObject.builder().put("role", role).put("content", text).build();
    }

    /** Decodes Responses event types while ignoring unknown events for forward compatibility. */
    private final class ResponsesParser implements StreamParser {
        private final AssistantMessageAccumulator accumulator;
        private final Map<String, ToolAssembly> toolsByItemId = new LinkedHashMap<>();
        private final List<ToolAssembly> toolOrder = new ArrayList<>();
        private Integer activeText;
        private Integer activeThinking;
        private String activeTextItem;
        private String activeThinkingItem;
        private boolean terminal;
        private StopReason stopReason = StopReason.STOP;
        private Usage usage = Usage.ZERO;
        private String responseId;

        /** Creates parser state sharing only the logical accumulator. */
        private ResponsesParser(AssistantMessageAccumulator accumulator) {
            this.accumulator = accumulator;
        }

        /** Routes one Responses SSE event to its item assembler. */
        @Override
        public void onEvent(SseEvent event) {
            if (terminal || event.data().isBlank()) {
                return;
            }
            JsonObject root = codec().parseObject(event.data());
            String type = ProviderRequestSupport.string(root, "type");
            if (type == null) {
                type = event.event();
            }
            if (type == null) {
                throw JaException.protocolError("Responses event is missing its type");
            }
            switch (type) {
                case "response.created", "response.in_progress" -> readResponse(root);
                case "response.output_item.added" -> addOutputItem(root);
                case "response.output_item.done" -> completeOutputItem(root);
                case "response.function_call_arguments.delta" -> appendArguments(root);
                case "response.function_call_arguments.done" -> completeArguments(root);
                case "response.output_text.delta" -> appendText(root);
                case "response.output_text.done" -> closeText();
                case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" ->
                        appendThinking(root);
                case "response.reasoning_summary_text.done", "response.reasoning_text.done" ->
                        closeThinking();
                case "response.completed" -> completeResponse(root, false);
                case "response.incomplete" -> completeResponse(root, true);
                case "response.failed" -> throw responseFailure(root);
                case "error" -> throw responseFailure(root);
                default -> {
                    // Unknown event types are ignored so newer compatible servers remain usable.
                }
            }
        }

        /** Requires a terminal response event and finalizes all outstanding item state. */
        @Override
        public AssistantMessage complete() {
            if (!terminal) {
                throw JaException.providerError(
                        "OpenAI Responses stream ended without a terminal response event",
                        true,
                        null,
                        null);
            }
            closeText();
            closeThinking();
            toolOrder.forEach(this::finishToolCall);
            StopReason finalReason = stopReason == StopReason.STOP && !toolOrder.isEmpty()
                    ? StopReason.TOOL_USE
                    : stopReason;
            return accumulator.complete(finalReason, usage, responseId);
        }

        /** Marks interrupted function arguments invalid before publishing the error snapshot. */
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

        /** Reads response id and cumulative usage from a response-bearing event. */
        private void readResponse(JsonObject root) {
            JsonObject response = ProviderRequestSupport.object(root, "response");
            if (response == null) {
                return;
            }
            String id = ProviderRequestSupport.string(response, "id");
            if (id != null) {
                responseId = id;
                accumulator.updateResponseId(id);
            }
            JsonObject usageObject = ProviderRequestSupport.object(response, "usage");
            if (usageObject != null) {
                usage = parseUsage(usageObject);
                accumulator.updateUsage(usage);
            }
        }

        /** Starts a function call when its output item is added. */
        private void addOutputItem(JsonObject root) {
            JsonObject item = ProviderRequestSupport.object(root, "item");
            if (item == null || !"function_call".equals(ProviderRequestSupport.string(item, "type"))) {
                return;
            }
            closeText();
            closeThinking();
            String itemId = itemId(item);
            // P1-05A: item.id and call_id are DIFFERENT protocol identifiers. Never substitute
            // item.id for a missing call_id — a tool result correlated by the wrong identifier
            // would silently misroute execution. Require an authentic call_id from the start.
            String callId = ProviderRequestSupport.string(item, "call_id");
            String name = ProviderRequestSupport.string(item, "name");
            if (callId == null || callId.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI Responses function_call item '" + itemId
                                + "' is missing a non-blank call_id");
            }
            if (name == null || name.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI Responses function_call item '" + itemId
                                + "' is missing a non-blank name");
            }
            // P1-05A: Reject duplicate output_item.added for an already-allocated item key
            // BEFORE mutating any map, list, or emitting events. A second added event for the
            // same item would otherwise overwrite the assembly map while leaving both assemblies
            // in toolOrder, producing divergent argument state.
            if (toolsByItemId.containsKey(itemId)) {
                throw JaException.protocolError(
                        "Duplicate OpenAI Responses output_item.added for item_id: " + itemId);
            }
            ToolAssembly assembly = new ToolAssembly(
                    accumulator.beginToolCall(callId, name), callId, name);
            toolsByItemId.put(itemId, assembly);
            toolOrder.add(assembly);
            String initialArguments = ProviderRequestSupport.string(item, "arguments");
            if (initialArguments != null && !initialArguments.isEmpty()) {
                assembly.raw.append(initialArguments);
                accumulator.appendToolCall(assembly.contentIndex, initialArguments);
            }
        }

        /** Uses a completed output item as a fallback when no separate arguments.done arrived. */
        private void completeOutputItem(JsonObject root) {
            JsonObject item = ProviderRequestSupport.object(root, "item");
            if (item == null || !"function_call".equals(ProviderRequestSupport.string(item, "type"))) {
                return;
            }
            String itemId = itemId(item);
            ToolAssembly assembly = toolsByItemId.get(itemId);
            if (assembly == null) {
                throw JaException.protocolError(
                        "Unknown Responses function output_item.done item_id: " + itemId);
            }
            // P1-05A: output_item.done may carry call_id/name that must match the identity
            // established by output_item.added — even after arguments.done already finalized.
            // A conflicting identity here would corrupt tool-result correlation.
            mergeIdentity(assembly, item, itemId);
            if (!assembly.ended) {
                String arguments = ProviderRequestSupport.string(item, "arguments");
                if (arguments != null) {
                    assembly.raw.setLength(0);
                    assembly.raw.append(arguments);
                }
                finishToolCall(assembly);
            }
        }

        /**
         * Merges non-blank call_id and name from an event item into the assembly, rejecting
         * any conflicting non-blank value as a protocol error.
         *
         * <p>P1-05A: Identity is established once and never silently overwritten. A later event
         * supplying a DIFFERENT non-blank call_id or name — including output_item.done arriving
         * after arguments.done finalized the call — indicates a protocol violation that would
         * misroute tool-result correlation.
         */
        private void mergeIdentity(ToolAssembly assembly, JsonObject item, String itemId) {
            String callId = ProviderRequestSupport.string(item, "call_id");
            if (callId != null && !callId.isBlank()) {
                if (assembly.id != null && !assembly.id.isBlank() && !assembly.id.equals(callId)) {
                    throw JaException.protocolError(
                            "Conflicting OpenAI Responses call_id for item '" + itemId
                                    + "': already '" + assembly.id + "' but event supplies '"
                                    + callId + "'");
                }
                assembly.id = callId;
                accumulator.updateToolCallIdentity(assembly.contentIndex, callId, null);
            }
            String name = ProviderRequestSupport.string(item, "name");
            if (name != null && !name.isBlank()) {
                if (assembly.name != null && !assembly.name.isBlank() && !assembly.name.equals(name)) {
                    throw JaException.protocolError(
                            "Conflicting OpenAI Responses name for item '" + itemId
                                    + "': already '" + assembly.name + "' but event supplies '"
                                    + name + "'");
                }
                assembly.name = name;
                accumulator.updateToolCallIdentity(assembly.contentIndex, null, name);
            }
        }

        /** Appends one arguments delta to the call identified by item_id. */
        private void appendArguments(JsonObject root) {
            ToolAssembly assembly = requireTool(root);
            // P1-05A: Merge any non-blank call_id/name supplied alongside the delta, rejecting
            // conflicts with the identity established by output_item.added.
            mergeIdentity(assembly, root, itemId(root));
            String delta = ProviderRequestSupport.string(root, "delta");
            if (delta == null) {
                throw JaException.protocolError("Function argument delta is missing delta text");
            }
            if (!delta.isEmpty()) {
                assembly.raw.append(delta);
                accumulator.appendToolCall(assembly.contentIndex, delta);
            }
        }

        /** Replaces fragments with the authoritative complete arguments text and emits ToolCallEnd. */
        private void completeArguments(JsonObject root) {
            ToolAssembly assembly = requireTool(root);
            // P1-05A: Merge any non-blank call_id/name supplied alongside arguments.done,
            // rejecting conflicts before finalizing the call.
            mergeIdentity(assembly, root, itemId(root));
            String arguments = ProviderRequestSupport.string(root, "arguments");
            if (arguments == null) {
                throw JaException.protocolError("Function arguments.done is missing arguments");
            }
            assembly.raw.setLength(0);
            assembly.raw.append(arguments);
            finishToolCall(assembly);
        }

        /** Appends output text, separating different item ids into different content blocks. */
        private void appendText(JsonObject root) {
            closeThinking();
            String itemId = itemId(root);
            if (activeText != null && !itemId.equals(activeTextItem)) {
                closeText();
            }
            if (activeText == null) {
                activeText = accumulator.beginText();
                activeTextItem = itemId;
            }
            String delta = ProviderRequestSupport.string(root, "delta");
            if (delta != null && !delta.isEmpty()) {
                accumulator.appendText(activeText, delta);
            }
        }

        /** Appends reasoning summary or reasoning text with item-based block separation. */
        private void appendThinking(JsonObject root) {
            closeText();
            String itemId = itemId(root);
            if (activeThinking != null && !itemId.equals(activeThinkingItem)) {
                closeThinking();
            }
            if (activeThinking == null) {
                activeThinking = accumulator.beginThinking();
                activeThinkingItem = itemId;
            }
            String delta = ProviderRequestSupport.string(root, "delta");
            if (delta != null && !delta.isEmpty()) {
                accumulator.appendThinking(activeThinking, delta);
            }
        }

        /** Ends the active text block and clears its item association. */
        private void closeText() {
            if (activeText != null) {
                accumulator.endText(activeText);
                activeText = null;
                activeTextItem = null;
            }
        }

        /** Ends the active reasoning block and clears its item association. */
        private void closeThinking() {
            if (activeThinking != null) {
                accumulator.endThinking(activeThinking);
                activeThinking = null;
                activeThinkingItem = null;
            }
        }

        /**
         * Marks completed or incomplete responses and validates the exact incomplete termination reason.
         *
         * <p>Only {@code max_output_tokens} means the provider hit the output token limit. Other reasons
         * (filtering, timeout, unknown, or missing metadata) must surface as real failures rather than a
         * fake {@link StopReason#LENGTH} which could alter tool truncation handling.
         */
        private void completeResponse(JsonObject root, boolean incomplete) {
            readResponse(root);
            if (!incomplete) {
                terminal = true;
                stopReason = StopReason.STOP;
                return;
            }
            JsonObject response = ProviderRequestSupport.object(root, "response");
            JsonObject details = response == null
                    ? null
                    : ProviderRequestSupport.object(response, "incomplete_details");
            if (details == null) {
                details = ProviderRequestSupport.object(root, "incomplete_details");
            }
            String reason = details == null
                    ? null
                    : ProviderRequestSupport.string(details, "reason");
            if ("max_output_tokens".equals(reason)) {
                terminal = true;
                stopReason = StopReason.LENGTH;
                return;
            }
            if ("content_filter".equals(reason)) {
                throw JaException.providerError(
                        "OpenAI Responses output was filtered: content_filter", false, null, null);
            }
            if (reason == null || reason.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI Responses incomplete event is missing incomplete_details.reason");
            }
            throw JaException.protocolError(
                    "OpenAI Responses incomplete event has unsupported reason: " + reason);
        }

        /**
         * Returns and parses one final tool call exactly once.
         *
         * <p>P1-05: The Responses API correlates function calls by immutable item identity, so
         * id/name cannot be overwritten by later deltas. Finalization still rejects blank
         * identities because a function_call item that never carried a real name or call_id
         * would produce an uncorrelatable tool-result pair.
         */
        private void finishToolCall(ToolAssembly assembly) {
            if (assembly.ended) {
                return;
            }
            if (assembly.id == null || assembly.id.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI Responses function call at content index " + assembly.contentIndex
                                + " finished without a non-blank call_id");
            }
            if (assembly.name == null || assembly.name.isBlank()) {
                throw JaException.protocolError(
                        "OpenAI Responses function call '" + assembly.id
                                + "' finished without a non-blank name");
            }
            ToolCall call = ProviderRequestSupport.parseToolCall(
                    assembly.id, assembly.name, assembly.raw.toString(), codec());
            accumulator.endToolCall(assembly.contentIndex, call);
            assembly.ended = true;
        }

        /** Resolves mandatory item_id state or fails instead of associating fragments blindly. */
        private ToolAssembly requireTool(JsonObject root) {
            String itemId = itemId(root);
            ToolAssembly assembly = toolsByItemId.get(itemId);
            if (assembly == null) {
                throw JaException.protocolError("Unknown Responses function item_id: " + itemId);
            }
            return assembly;
        }

        /** Reads an item id from either an event root or an output item. */
        private static String itemId(JsonObject object) {
            String itemId = ProviderRequestSupport.string(object, "item_id");
            if (itemId == null) {
                itemId = ProviderRequestSupport.string(object, "id");
            }
            if (itemId == null) {
                itemId = ProviderRequestSupport.string(object, "call_id");
            }
            if (itemId == null || itemId.isBlank()) {
                throw JaException.protocolError("Responses event is missing item_id");
            }
            return itemId;
        }

        /** Parses Responses usage and its cache/reasoning detail subsets. */
        private static Usage parseUsage(JsonObject usage) {
            long input = ProviderRequestSupport.longValue(usage, "input_tokens");
            long output = ProviderRequestSupport.longValue(usage, "output_tokens");
            long cacheRead = 0;
            long cacheWrite = ProviderRequestSupport.longValue(usage, "cache_write_tokens");
            JsonObject inputDetails = ProviderRequestSupport.object(usage, "input_tokens_details");
            if (inputDetails != null) {
                cacheRead = ProviderRequestSupport.longValue(inputDetails, "cached_tokens");
                if (cacheWrite == 0) {
                    cacheWrite = ProviderRequestSupport.longValue(inputDetails, "cache_write_tokens");
                }
            }
            long reasoning = 0;
            JsonObject outputDetails = ProviderRequestSupport.object(usage, "output_tokens_details");
            if (outputDetails != null) {
                reasoning = ProviderRequestSupport.longValue(outputDetails, "reasoning_tokens");
            }
            long total = ProviderRequestSupport.longValue(usage, "total_tokens");
            if (total == 0 && (input != 0 || output != 0)) {
                total = Math.addExact(input, output);
            }
            return new Usage(input, output, cacheRead, cacheWrite, reasoning, total);
        }

        /** Extracts a safe provider error from response.failed or error events. */
        private JaException responseFailure(JsonObject root) {
            JsonObject response = ProviderRequestSupport.object(root, "response");
            JsonObject container = response == null ? root : response;
            JsonValue error = container.get("error");
            String code = ProviderRequestSupport.optionalString(container, "code");
            String type = ProviderRequestSupport.optionalString(container, "type");
            String message = ProviderRequestSupport.optionalString(container, "message");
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
                if (nestedMessage != null) {
                    message = nestedMessage;
                }
            } else if (error instanceof JsonString string) {
                message = string.value();
            } else if (error != null && !(error instanceof JsonNull) && message == null) {
                message = codec().toJson(error);
            }
            String effectiveMessage = Objects.toString(message, "unknown provider error");
            String diagnostic = "OpenAI Responses error: " + effectiveMessage;
            return ContextOverflowClassifier.classify(null, code, type, effectiveMessage, null)
                    .map(classified -> JaException.of(
                            classified.errorCode(), false, null, null, diagnostic, null))
                    .orElseGet(() -> JaException.providerError(diagnostic, false, null, null));
        }
    }

    /** Raw function-call state correlated by Responses item id. */
    private static final class ToolAssembly {
        private final int contentIndex;
        private final StringBuilder raw = new StringBuilder();
        private String id;
        private String name;
        private boolean ended;

        /** Creates mutable identity plus mutable argument assembly state. */
        private ToolAssembly(int contentIndex, String id, String name) {
            this.contentIndex = contentIndex;
            this.id = id;
            this.name = name;
        }
    }
}
