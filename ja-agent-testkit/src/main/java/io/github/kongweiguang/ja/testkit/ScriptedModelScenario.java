/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.AssistantMessageAccumulator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.Assertions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deterministic multi-turn {@link ModelProvider} that records every incoming
 * {@link CompletionRequest} and replays scripted streaming responses without network or Jackson
 * dependencies.
 *
 * <p>Unlike {@code MockModelProvider}, which rejects overlapping streams and uses low-level block
 * steps, {@code ScriptedModelScenario} queues complete turn responses so multi-turn agent loops,
 * retries, truncation closure, and concurrent parent/child runs can be scripted concisely.
 *
 * @author kongweiguang
 */
public final class ScriptedModelScenario implements ModelProvider {
    private static final Logger LOGGER = LoggerFactory.getLogger(ScriptedModelScenario.class);

    private final String api;
    private final Queue<TurnScript> scripts = new ConcurrentLinkedQueue<>();
    private final List<CompletionRequest> recordedRequests = new ArrayList<>();

    /** Creates a scenario handling {@link ModelApi#MOCK}. */
    public ScriptedModelScenario() {
        this(ModelApi.MOCK);
    }

    /** Creates a scenario handling an explicit protocol identifier. */
    public ScriptedModelScenario(String api) {
        if (api == null || api.isBlank()) {
            throw new IllegalArgumentException("api cannot be blank");
        }
        this.api = api;
    }

    /** Returns the protocol identifier served by this scenario. */
    @Override
    public String api() {
        return api;
    }

    /** Returns the model's declared capabilities because scripted streams impose no protocol ceiling. */
    @Override
    public ModelCapabilities capabilities(ModelRef model) {
        return model == null ? ModelCapabilities.textOnly() : model.capabilities();
    }

    /** Enqueues a normal {@link StopReason#STOP} text response streamed across {@code chunks}. */
    public ScriptedModelScenario respondText(String... chunks) {
        return respondText(Usage.ZERO, chunks);
    }

    /** Enqueues a normal {@link StopReason#STOP} text response carrying explicit token {@code usage}. */
    public ScriptedModelScenario respondText(Usage usage, String... chunks) {
        Objects.requireNonNull(usage, "usage");
        List<String> copy = copyChunks(chunks);
        scripts.add(new TurnScript(
                null,
                (request, cancellation, accumulator, stream) -> emitBlocks(
                        cancellation, accumulator, stream, copy, List.of(), StopReason.STOP, usage)));
        return this;
    }

    /** Enqueues a single {@link StopReason#TOOL_USE} turn calling one tool. */
    public ScriptedModelScenario respondToolCall(String id, String name, JsonObject arguments) {
        return respondToolCalls(List.of(ToolCall.of(id, name, arguments)));
    }

    /** Enqueues a single {@link StopReason#TOOL_USE} turn emitting multiple tool calls in order. */
    public ScriptedModelScenario respondToolCalls(ToolCall... calls) {
        Objects.requireNonNull(calls, "calls");
        return respondToolCalls(Arrays.asList(calls));
    }

    /** Enqueues a single {@link StopReason#TOOL_USE} turn emitting the supplied tool calls in order. */
    public ScriptedModelScenario respondToolCalls(List<ToolCall> calls) {
        return respondToolCalls(Usage.ZERO, calls);
    }

    /** Enqueues a {@link StopReason#TOOL_USE} turn with explicit token {@code usage}. */
    public ScriptedModelScenario respondToolCalls(Usage usage, List<ToolCall> calls) {
        Objects.requireNonNull(usage, "usage");
        List<ToolCall> copy = List.copyOf(Objects.requireNonNull(calls, "calls"));
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("respondToolCalls requires at least one ToolCall");
        }
        scripts.add(new TurnScript(
                null,
                (request, cancellation, accumulator, stream) -> emitBlocks(
                        cancellation, accumulator, stream, List.of(), copy, StopReason.TOOL_USE, usage)));
        return this;
    }

    /**
     * Enqueues a {@link StopReason#LENGTH} truncated turn containing optional partial text so tests
     * can assert G05 truncation safety.
     */
    public ScriptedModelScenario respondLengthTruncated(String partialText) {
        return respondLengthTruncated(partialText, List.of());
    }

    /**
     * Enqueues a {@link StopReason#LENGTH} truncated turn carrying visible unexecuted tool calls so
     * tests can verify zero execution and explicit closure messages.
     */
    public ScriptedModelScenario respondLengthTruncated(String partialText, ToolCall... unexecutedCalls) {
        Objects.requireNonNull(unexecutedCalls, "unexecutedCalls");
        return respondLengthTruncated(partialText, Arrays.asList(unexecutedCalls));
    }

    /**
     * Enqueues a {@link StopReason#LENGTH} truncated turn carrying partial text and optional
     * unexecuted tool calls.
     */
    public ScriptedModelScenario respondLengthTruncated(String partialText, List<ToolCall> unexecutedCalls) {
        Objects.requireNonNull(partialText, "partialText");
        List<ToolCall> calls = List.copyOf(Objects.requireNonNull(unexecutedCalls, "unexecutedCalls"));
        List<String> textChunks = partialText.isEmpty() ? List.of() : List.of(partialText);
        scripts.add(new TurnScript(
                null,
                (request, cancellation, accumulator, stream) -> emitBlocks(
                        cancellation,
                        accumulator,
                        stream,
                        textChunks,
                        calls,
                        StopReason.LENGTH,
                        Usage.ZERO)));
        return this;
    }

    /** Enqueues a failing turn that terminates the assistant stream with {@code error}. */
    public ScriptedModelScenario respondError(JaException error) {
        Objects.requireNonNull(error, "error");
        scripts.add(new TurnScript(
                null,
                (request, cancellation, accumulator, stream) -> {
                    accumulator.start();
                    AssistantMessage errorMessage = accumulator.error(error);
                    stream.fail(
                            new AssistantMessageEvent.Error(
                                    errorMessage.stopReason(), errorMessage, error),
                            error);
                }));
        return this;
    }

    /**
     * Enqueues a turn that inspects the captured {@link CompletionRequest} before returning the
     * supplied {@link AssistantMessage}.
     */
    public ScriptedModelScenario respondWith(
            Consumer<CompletionRequest> inspector, AssistantMessage response) {
        Objects.requireNonNull(inspector, "inspector");
        Objects.requireNonNull(response, "response");
        return respondWith(inspector, request -> response);
    }

    /**
     * Enqueues a turn that inspects the captured {@link CompletionRequest} and dynamically computes
     * the {@link AssistantMessage} response.
     */
    public ScriptedModelScenario respondWith(
            Consumer<CompletionRequest> inspector,
            Function<CompletionRequest, AssistantMessage> responder) {
        Objects.requireNonNull(inspector, "inspector");
        Objects.requireNonNull(responder, "responder");
        scripts.add(new TurnScript(
                inspector,
                (request, cancellation, accumulator, stream) -> {
                    AssistantMessage message = Objects.requireNonNull(
                            responder.apply(request), "scripted AssistantMessage");
                    emitMessage(cancellation, accumulator, stream, message);
                }));
        return this;
    }

    /**
     * Enqueues a turn that inspects the captured {@link CompletionRequest} and replies with the
     * supplied streamed text chunks.
     */
    public ScriptedModelScenario respondWith(
            Consumer<CompletionRequest> inspector, String... chunks) {
        Objects.requireNonNull(inspector, "inspector");
        List<String> copy = copyChunks(chunks);
        scripts.add(new TurnScript(
                inspector,
                (request, cancellation, accumulator, stream) -> emitBlocks(
                        cancellation, accumulator, stream, copy, List.of(), StopReason.STOP, Usage.ZERO)));
        return this;
    }

    /**
     * Enqueues a custom streaming turn handler receiving the live request and cancellation token.
     */
    public ScriptedModelScenario respondWithStream(
            Consumer<CompletionRequest> inspector,
            BiFunction<
                    CompletionRequest,
                    CancellationToken,
                    EventStream<AssistantMessageEvent, AssistantMessage>> handler) {
        Objects.requireNonNull(inspector, "inspector");
        Objects.requireNonNull(handler, "handler");
        scripts.add(new TurnScript(inspector, handler));
        return this;
    }

    /** Returns an immutable snapshot of every {@link CompletionRequest} received so far. */
    public List<CompletionRequest> requests() {
        synchronized (recordedRequests) {
            return List.copyOf(recordedRequests);
        }
    }

    /** Returns the most recently captured request, failing the assertion if none were recorded. */
    public CompletionRequest lastRequest() {
        synchronized (recordedRequests) {
            if (recordedRequests.isEmpty()) {
                return Assertions.fail("ScriptedModelScenario has not received any requests");
            }
            return recordedRequests.getLast();
        }
    }

    /** Asserts that the exact number of requests recorded equals {@code expected}. */
    public ScriptedModelScenario assertRequestCount(int expected) {
        int actual;
        synchronized (recordedRequests) {
            actual = recordedRequests.size();
        }
        Assertions.assertEquals(
                expected,
                actual,
                "Expected " + expected + " model request(s) but recorded " + actual);
        return this;
    }

    /** Returns the number of scripted turns still queued for consumption. */
    public int remainingSteps() {
        return scripts.size();
    }

    /** Records the request and replays the next scripted turn on a virtual thread. */
    @Override
    public EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        if (!supports(request.model())) {
            throw JaException.invalidArgument(
                    "ScriptedModelScenario handles api '" + api + "' but received '"
                            + request.model().api() + "'");
        }
        int requestNumber;
        synchronized (recordedRequests) {
            recordedRequests.add(request);
            requestNumber = recordedRequests.size();
        }
        TurnScript script = scripts.poll();
        if (script == null) {
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> exhausted =
                    new DefaultEventStream<>();
            JaException error = JaException.internalError(
                    "ScriptedModelScenario has no scripted response remaining for request #"
                            + requestNumber,
                    null);
            AssistantMessageAccumulator accumulator =
                    new AssistantMessageAccumulator(request, exhausted);
            accumulator.start();
            AssistantMessage message = accumulator.error(error);
            exhausted.fail(
                    new AssistantMessageEvent.Error(message.stopReason(), message, error), error);
            return exhausted;
        }
        if (script.streamHandler != null) {
            if (script.inspector != null) {
                script.inspector.accept(request);
            }
            return Objects.requireNonNull(
                    script.streamHandler.apply(request, cancellation), "scripted EventStream");
        }

        CancellationTokenSource requestCancellation = new CancellationTokenSource();
        AutoCloseable parentRegistration = cancellation.onCancel(
                () -> requestCancellation.cancel(cancellation.reason()));
        DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> requestCancellation.cancel("Stream cancelled"));
        AssistantMessageAccumulator accumulator = new AssistantMessageAccumulator(request, stream);
        Thread.startVirtualThread(() -> {
            try {
                if (script.inspector != null) {
                    script.inspector.accept(request);
                }
                requestCancellation.throwIfCancelled();
                script.emitter.emit(request, requestCancellation, accumulator, stream);
            } catch (Throwable error) {
                JaException failure = requestCancellation.isCancelled()
                        ? JaException.cancelled(requestCancellation.reason(), error)
                        : error instanceof JaException jaException
                                ? jaException
                                : JaException.internalError("Scripted model turn failed", error);
                accumulator.start();
                AssistantMessage message = accumulator.error(failure);
                stream.fail(
                        new AssistantMessageEvent.Error(message.stopReason(), message, failure),
                        failure);
            } finally {
                closeQuietly(parentRegistration);
                requestCancellation.close();
            }
        });
        return stream;
    }

    /** Emits text blocks, tool calls, usage, and a terminal Done event through the standard accumulator. */
    private static void emitBlocks(
            CancellationToken cancellation,
            AssistantMessageAccumulator accumulator,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream,
            List<String> textChunks,
            List<ToolCall> toolCalls,
            StopReason stopReason,
            Usage usage) {
        accumulator.start();
        if (!textChunks.isEmpty()) {
            int index = accumulator.beginText();
            for (String chunk : textChunks) {
                cancellation.throwIfCancelled();
                accumulator.appendText(index, chunk);
            }
            accumulator.endText(index);
        }
        for (ToolCall call : toolCalls) {
            cancellation.throwIfCancelled();
            int index = accumulator.beginToolCall(call.id(), call.name());
            if (!call.hasArgumentsError()) {
                accumulator.appendToolCall(index, writeJson(call.arguments()));
            }
            accumulator.endToolCall(index, call);
        }
        accumulator.updateUsage(usage);
        AssistantMessage message = accumulator.complete(stopReason, usage, null);
        stream.complete(new AssistantMessageEvent.Done(message.stopReason(), message), message);
    }

    /** Replays an explicit {@link AssistantMessage} snapshot as standard assistant streaming events. */
    private static void emitMessage(
            CancellationToken cancellation,
            AssistantMessageAccumulator accumulator,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream,
            AssistantMessage response) {
        accumulator.start();
        for (ContentBlock block : response.content()) {
            cancellation.throwIfCancelled();
            if (block instanceof TextContent text) {
                int index = accumulator.beginText();
                accumulator.appendText(index, text.text());
                accumulator.endText(index);
            } else if (block instanceof ThinkingContent thinking) {
                int index = accumulator.beginThinking(
                        thinking.thinkingSignature(), thinking.redacted());
                accumulator.appendThinking(index, thinking.thinking());
                accumulator.endThinking(index);
            } else if (block instanceof ToolCall call) {
                int index = accumulator.beginToolCall(call.id(), call.name());
                if (!call.hasArgumentsError()) {
                    accumulator.appendToolCall(index, writeJson(call.arguments()));
                }
                accumulator.endToolCall(index, call);
            }
        }
        accumulator.updateUsage(response.usage());
        accumulator.updateResponseId(response.responseId());
        if (response.stopReason() == StopReason.ERROR
                || response.stopReason() == StopReason.ABORTED) {
            String message = response.errorMessage() == null
                    ? "Scripted error response"
                    : response.errorMessage();
            JaException failure = response.stopReason() == StopReason.ABORTED
                    ? JaException.cancelled(message)
                    : JaException.providerError(message, false, null, null);
            AssistantMessage errorSnapshot = accumulator.error(failure);
            stream.fail(
                    new AssistantMessageEvent.Error(
                            errorSnapshot.stopReason(), errorSnapshot, failure),
                    failure);
            return;
        }
        AssistantMessage completed = accumulator.complete(
                response.stopReason(), response.usage(), response.responseId());
        stream.complete(new AssistantMessageEvent.Done(completed.stopReason(), completed), completed);
    }

    /** Copies chunk varargs defensively and enforces non-empty text scripts. */
    private static List<String> copyChunks(String[] chunks) {
        Objects.requireNonNull(chunks, "chunks");
        if (chunks.length == 0) {
            throw new IllegalArgumentException("Scripted text requires at least one chunk");
        }
        return List.copyOf(Arrays.asList(chunks));
    }

    /** Closes cancellation registrations without masking turn outcomes. */
    private static void closeQuietly(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close scripted model cancellation registration", error);
        }
    }

    /** Minimal JSON serializer avoiding any Jackson infrastructure import inside testkit. */
    private static String writeJson(JsonValue value) {
        StringBuilder buffer = new StringBuilder();
        appendJson(buffer, value);
        return buffer.toString();
    }

    /** Recursively encodes the closed {@link JsonValue} union as RFC 8259 JSON. */
    private static void appendJson(StringBuilder buffer, JsonValue value) {
        switch (value) {
            case JsonNull ignored -> buffer.append("null");
            case JsonBoolean bool -> buffer.append(bool.value());
            case JsonNumber number -> buffer.append(number.value().toPlainString());
            case JsonString string -> appendJsonString(buffer, string.value());
            case JsonArray array -> {
                buffer.append('[');
                List<JsonValue> values = array.values();
                for (int index = 0; index < values.size(); index++) {
                    if (index > 0) {
                        buffer.append(',');
                    }
                    appendJson(buffer, values.get(index));
                }
                buffer.append(']');
            }
            case JsonObject object -> {
                buffer.append('{');
                int index = 0;
                for (Map.Entry<String, JsonValue> entry : object.fields().entrySet()) {
                    if (index > 0) {
                        buffer.append(',');
                    }
                    appendJsonString(buffer, entry.getKey());
                    buffer.append(':');
                    appendJson(buffer, entry.getValue());
                    index++;
                }
                buffer.append('}');
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported JsonValue type: " + value.getClass().getName());
        }
    }

    /** Escapes control characters, quotes, and backslashes per RFC 8259 string rules. */
    private static void appendJsonString(StringBuilder buffer, String text) {
        buffer.append('"');
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            switch (ch) {
                case '"' -> buffer.append("\\\"");
                case '\\' -> buffer.append("\\\\");
                case '\b' -> buffer.append("\\b");
                case '\f' -> buffer.append("\\f");
                case '\n' -> buffer.append("\\n");
                case '\r' -> buffer.append("\\r");
                case '\t' -> buffer.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        buffer.append(String.format("\\u%04x", (int) ch));
                    } else {
                        buffer.append(ch);
                    }
                }
            }
        }
        buffer.append('"');
    }

    /** Internal callback emitting events into a newly opened stream. */
    @FunctionalInterface
    private interface TurnEmitter {
        void emit(
                CompletionRequest request,
                CancellationToken cancellation,
                AssistantMessageAccumulator accumulator,
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream);
    }

    /** Queued script pairing an optional request inspector with either an emitter or stream handler. */
    private static final class TurnScript {
        private final Consumer<CompletionRequest> inspector;
        private final TurnEmitter emitter;
        private final BiFunction<
                CompletionRequest,
                CancellationToken,
                EventStream<AssistantMessageEvent, AssistantMessage>> streamHandler;

        private TurnScript(Consumer<CompletionRequest> inspector, TurnEmitter emitter) {
            this.inspector = inspector;
            this.emitter = emitter;
            this.streamHandler = null;
        }

        private TurnScript(
                Consumer<CompletionRequest> inspector,
                BiFunction<
                        CompletionRequest,
                        CancellationToken,
                        EventStream<AssistantMessageEvent, AssistantMessage>> streamHandler) {
            this.inspector = inspector;
            this.emitter = null;
            this.streamHandler = streamHandler;
        }
    }
}
