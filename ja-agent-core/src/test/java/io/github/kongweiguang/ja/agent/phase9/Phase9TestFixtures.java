/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Shared local in-memory mock providers, clocks, tool builders, and bounded wait helpers for Ja 1.0
 * Phase 9 test suites. Keeps every test deterministic with zero external network calls.
 *
 * @author kongweiguang
 */
public final class Phase9TestFixtures {
    private static final long AWAIT_SECONDS = 10L;
    private static final JsonCodec JSON_CODEC = new JacksonJsonCodec();

    /** Prevents instantiation of this test-fixture holder. */
    private Phase9TestFixtures() {
    }

    /** Returns a shared Jackson-backed {@link JsonCodec} for local wire and payload checks. */
    public static JsonCodec jsonCodec() {
        return JSON_CODEC;
    }

    /** Creates a runtime builder wired to a single local mock provider. */
    public static AgentRuntime.Builder runtime(ModelProvider provider) {
        return Ja.agent()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(provider)));
    }

    /** Waits for a run's terminal result within a bounded timeout and cancels on expiry. */
    public static <T> AgentResult<T> await(AgentRun<T> run) throws Exception {
        try {
            return run.result().toCompletableFuture().get(AWAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            run.abort("Phase 9 test timeout");
            throw error;
        }
    }

    /** Polls a condition until true or fails with a clear message before hanging CI. */
    public static void awaitUntil(String description, BooleanSupplier condition)
            throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
        while (System.nanoTime() < deadlineNanos) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        fail("Timed out waiting for: " + description);
    }

    /** Returns the model-visible message projection from a session's active read view. */
    public static List<Message> activeMessages(AgentSession session) {
        return ContextManager.project(session.readActive(), null);
    }

    /** Returns all persisted tool-result messages on the session's active path in order. */
    public static List<ToolResultMessage> toolResults(AgentSession session) {
        return session.readActive().activeEntries().stream()
                .filter(entry -> entry.type() == EntryType.MESSAGE)
                .map(SessionEntry::payload)
                .map(MessageCodec::fromJson)
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    /** Concatenates all visible text blocks of a tool result message. */
    public static String toolResultText(ToolResultMessage message) {
        StringBuilder builder = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block instanceof TextContent text) {
                builder.append(text.text());
            }
        }
        return builder.toString();
    }

    /** Builds a minimal assistant message fixture with explicit stop reason and usage. */
    public static AssistantMessage assistantMessage(
            List<ContentBlock> content, StopReason stopReason, Usage usage, ModelRef model) {
        ModelRef effective = model == null ? ModelRef.mock("test-model") : model;
        return new AssistantMessage(
                content,
                effective.api(),
                effective.provider(),
                effective.model(),
                "resp-" + System.nanoTime(),
                usage == null ? Usage.ZERO : usage,
                stopReason == null ? StopReason.STOP : stopReason,
                null,
                Instant.EPOCH,
                Duration.ZERO);
    }

    /** Creates a minimal object schema allowing arbitrary properties unless narrowed by the caller. */
    public static JsonObject openObjectSchema() {
        return JsonObject.builder().put("type", "object").build();
    }

    /** Creates a simple custom {@link AgentTool} with explicit flags and callback. */
    public static AgentTool tool(
            String name,
            ToolFlags flags,
            BiFunction<ToolCallContext, JsonObject, CompletionStage<ToolResult>> handler) {
        return new AgentTool() {
            private final ToolDefinition definition =
                    new ToolDefinition(name, "Test tool " + name, openObjectSchema());

            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolFlags flags() {
                return flags;
            }

            @Override
            public CompletionStage<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                return handler.apply(context, arguments);
            }
        };
    }

    /** Creates a safe read-only parallel tool returning plain text. */
    public static AgentTool readOnlyTool(String name, Function<JsonObject, String> handler) {
        ToolFlags flags = ToolFlags.builder()
                .readOnly(true)
                .concurrencySafe(true)
                .replayPolicy(ReplayPolicy.SAFE)
                .build();
        return tool(name, flags, (ctx, args) ->
                CompletableFuture.completedFuture(ToolResult.text(handler.apply(args))));
    }

    /** Captures live events from an {@link AgentRun} into a thread-safe list. */
    public static List<AgentEvent> captureEvents(AgentRun<?> run) {
        List<AgentEvent> events = new CopyOnWriteArrayList<>();
        run.events().subscribe(event -> events.add(event.event()));
        return events;
    }

    /** Mutable deterministic UTC clock for lease, expiry, and deadline tests. */
    public static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        /** Creates a mutable clock starting at {@code initial}. */
        public MutableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        /** Creates a mutable clock with explicit zone. */
        private MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
            this.zone = Objects.requireNonNull(zone, "zone");
        }

        /** Advances the clock forward by {@code duration}. */
        public void advance(Duration duration) {
            current.updateAndGet(now -> now.plus(duration));
        }

        /** Moves the clock to an exact instant. */
        public void set(Instant instant) {
            current.set(Objects.requireNonNull(instant, "instant"));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId targetZone) {
            return new MutableClock(current.get(), targetZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    /**
     * Request-scoped mock {@link ModelProvider} recording every incoming request and executing
     * scripted responses synchronously on a virtual thread without external I/O.
     *
     * @author kongweiguang
     */
    public static final class ScriptedProvider implements ModelProvider {
        private final String api;
        private final ModelCapabilities capabilities;
        private final Queue<ScriptStep> steps = new ConcurrentLinkedQueue<>();
        private final List<CompletionRequest> recordedRequests = new CopyOnWriteArrayList<>();

        /** Creates a mock provider supporting tools and native JSON Schema. */
        public ScriptedProvider() {
            this(ModelApi.MOCK, ModelCapabilities.openAiOfficialDefaults());
        }

        /** Creates a mock provider with an explicit protocol id and capability profile. */
        public ScriptedProvider(String api, ModelCapabilities capabilities) {
            this.api = Objects.requireNonNull(api, "api");
            this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        }

        /** Returns all completion requests observed by this provider in arrival order. */
        public List<CompletionRequest> recordedRequests() {
            return List.copyOf(recordedRequests);
        }

        /** Enqueues a plain text assistant response split into optional delta chunks. */
        public ScriptedProvider enqueueText(String... chunks) {
            String[] copy = chunks.clone();
            return enqueue((req, cancel) -> emitAssistant(
                    assistantMessage(
                            List.of(TextContent.of(String.join("", copy))),
                            StopReason.STOP,
                            Usage.ZERO,
                            req.model()),
                    List.of(copy),
                    null));
        }

        /** Enqueues a single text response carrying explicit token usage. */
        public ScriptedProvider enqueueTextWithUsage(String text, Usage usage) {
            return enqueue((req, cancel) -> emitAssistant(
                    assistantMessage(
                            List.of(TextContent.of(text)),
                            StopReason.STOP,
                            usage,
                            req.model()),
                    List.of(text),
                    null));
        }

        /** Enqueues one or more tool calls with an explicit stop reason. */
        public ScriptedProvider enqueueToolCalls(StopReason stopReason, ToolCall... calls) {
            List<ContentBlock> blocks = List.of(calls);
            return enqueue((req, cancel) -> emitAssistant(
                    assistantMessage(blocks, stopReason, Usage.ZERO, req.model()),
                    List.of(),
                    null));
        }

        /** Enqueues a single tool call with normal {@code TOOL_USE} stop reason. */
        public ScriptedProvider enqueueToolCall(String id, String name, JsonObject arguments) {
            return enqueueToolCalls(StopReason.TOOL_USE, ToolCall.of(id, name, arguments));
        }

        /** Enqueues a provider error thrown on stream failure without emitting visible text. */
        public ScriptedProvider enqueueError(JaException error) {
            return enqueue((req, cancel) -> emitFailure(error));
        }

        /** Enqueues partial text emitted before a mid-stream failure for draft-reset testing. */
        public ScriptedProvider enqueuePartialTextThenError(String partialText, JaException error) {
            return enqueue((req, cancel) -> emitAssistant(
                    assistantMessage(List.of(), StopReason.ERROR, Usage.ZERO, req.model()),
                    List.of(partialText),
                    error));
        }

        /** Enqueues a custom step producing an event stream. */
        public ScriptedProvider enqueue(ScriptStep step) {
            steps.add(Objects.requireNonNull(step, "step"));
            return this;
        }

        @Override
        public String api() {
            return api;
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return capabilities;
        }

        private static final ThreadLocal<ModelEventSink> ACTIVE_SINK =
                ThreadLocal.withInitial(ModelEventSink::noop);

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            recordedRequests.add(request);
            ScriptStep step = steps.poll();
            ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
            ModelEventSink previous = ACTIVE_SINK.get();
            ACTIVE_SINK.set(safeSink);
            try {
                if (step == null) {
                    return emitAssistant(
                            assistantMessage(List.of(), StopReason.STOP, Usage.ZERO, request.model()),
                            List.of(),
                            null,
                            safeSink);
                }
                return step.execute(request, cancellation);
            } finally {
                ACTIVE_SINK.set(previous);
            }
        }

        /** Builds a virtual-thread stream emitting optional text chunks followed by completion or error. */
        public static EventStream<AssistantMessageEvent, AssistantMessage> emitAssistant(
                AssistantMessage finalMessage, List<String> textDeltas, JaException failure) {
            return emitAssistant(finalMessage, textDeltas, failure, ACTIVE_SINK.get());
        }

        /** Builds a virtual-thread stream delivering every event synchronously to {@code sink}. */
        public static EventStream<AssistantMessageEvent, AssistantMessage> emitAssistant(
                AssistantMessage finalMessage,
                List<String> textDeltas,
                JaException failure,
                ModelEventSink sink) {
            ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                    new DefaultEventStream<>();
            Thread.startVirtualThread(() -> {
                if (!textDeltas.isEmpty()) {
                    AssistantMessageEvent.Start start = new AssistantMessageEvent.Start(finalMessage);
                    safeSink.accept(start);
                    stream.emit(start);
                    for (String chunk : textDeltas) {
                        AssistantMessageEvent.TextDelta delta =
                                new AssistantMessageEvent.TextDelta(0, chunk, finalMessage);
                        safeSink.accept(delta);
                        stream.emit(delta);
                    }
                }
                if (failure != null) {
                    safeSink.accept(new AssistantMessageEvent.Error(StopReason.ERROR, finalMessage, failure));
                    stream.fail(failure);
                    return;
                }
                AssistantMessageEvent.Done done =
                        new AssistantMessageEvent.Done(finalMessage.stopReason(), finalMessage);
                safeSink.accept(done);
                stream.complete(done, finalMessage);
            });
            return stream;
        }

        /** Builds a stream that fails immediately with the supplied {@link JaException}. */
        public static EventStream<AssistantMessageEvent, AssistantMessage> emitFailure(
                JaException error) {
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                    new DefaultEventStream<>();
            Thread.startVirtualThread(() -> stream.fail(error));
            return stream;
        }
    }

    /** Functional step invoked once per completion request on a {@link ScriptedProvider}. */
    @FunctionalInterface
    public interface ScriptStep {
        /** Starts streaming one mock completion response. */
        EventStream<AssistantMessageEvent, AssistantMessage> execute(
                CompletionRequest request, CancellationToken cancellation);
    }

    /**
     * Routes one shared runtime's mock calls by explicit {@code sessionId} request metadata so
     * parallel sessions stay completely isolated without thread-local state.
     *
     * @author kongweiguang
     */
    public static final class SessionRoutingProvider implements ModelProvider {
        private final Map<String, ScriptedProvider> routes = new ConcurrentHashMap<>();

        /** Registers independent mock scripts for one session identifier. */
        public SessionRoutingProvider register(String sessionId, ScriptedProvider provider) {
            routes.put(sessionId, Objects.requireNonNull(provider, "provider"));
            return this;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return ModelCapabilities.openAiOfficialDefaults();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            Object sessionId = request.metadata().get("sessionId");
            ScriptedProvider provider = sessionId == null ? null : routes.get(sessionId.toString());
            if (provider == null) {
                throw JaException.invalidArgument("No mock script for session: " + sessionId);
            }
            return provider.stream(request, cancellation, sink);
        }
    }
}
