/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Programmatic queue-driven provider for deterministic tests and local demos without credentials.
 *
 * <p>Steps are consumed by one active stream at a time, making script ownership and failure replay explicit.
 *
 * @author kongweiguang
 */
public final class MockModelProvider implements ModelProvider {
    private static final Logger LOGGER = LoggerFactory.getLogger(MockModelProvider.class);

    private final Queue<Step> steps = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final JsonCodec codec;

    /** Creates a mock with the default Jackson 2 codec. */
    public MockModelProvider() {
        this(new JacksonJsonCodec());
    }

    /** Creates a mock with an explicit codec for argument fragment serialization. */
    public MockModelProvider(JsonCodec codec) {
        this.codec = Objects.requireNonNull(codec, "codec");
    }

    /** Returns the mock protocol route. */
    @Override
    public String api() {
        return ModelApi.MOCK;
    }

    /** Returns the route's declared capabilities because the mock protocol imposes no ceiling. */
    @Override
    public ModelCapabilities capabilities(ModelRef model) {
        return model == null ? ModelCapabilities.textOnly() : model.capabilities();
    }

    /** Enqueues one text block split into the supplied deltas. */
    public MockModelProvider enqueueText(String... chunks) {
        steps.add(new TextStep(scriptChunks(chunks)));
        return this;
    }

    /** Enqueues one reasoning block split into the supplied deltas. */
    public MockModelProvider enqueueThinking(String... chunks) {
        steps.add(new ThinkingStep(scriptChunks(chunks)));
        return this;
    }

    /** Enqueues a valid tool call and emits its serialized arguments as one fragment. */
    public MockModelProvider enqueueToolCall(String id, String name, JsonObject arguments) {
        steps.add(new ToolStep(ToolCall.of(id, name, arguments)));
        return this;
    }

    /** Enqueues an explicitly invalid tool call for consumer-side validation tests. */
    public MockModelProvider enqueueInvalidToolCall(String id, String name, String argumentsError) {
        steps.add(new ToolStep(ToolCall.invalid(id, name, argumentsError)));
        return this;
    }

    /** Enqueues a non-negative delay which remains responsive to cancellation. */
    public MockModelProvider enqueueDelay(Duration delay) {
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw JaException.invalidArgument("Mock delay cannot be negative");
        }
        steps.add(new DelayStep(delay));
        return this;
    }

    /** Enqueues a failure which terminates the next stream with an Error event. */
    public MockModelProvider enqueueError(JaException error) {
        steps.add(new ErrorStep(Objects.requireNonNull(error, "error")));
        return this;
    }

    /** Enqueues cumulative usage returned in the final message. */
    public MockModelProvider enqueueUsage(Usage usage) {
        steps.add(new UsageStep(Objects.requireNonNull(usage, "usage")));
        return this;
    }

    /** Starts replaying the queued script through the standard assistant event protocol and sink. */
    @Override
    public EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(sink, "sink");
        if (!supports(request.model())) {
            throw JaException.invalidArgument("Mock provider requires ModelApi.MOCK");
        }
        if (!running.compareAndSet(false, true)) {
            throw JaException.invalidArgument("Mock provider already has an active scripted stream");
        }
        CancellationTokenSource requestCancellation = new CancellationTokenSource();
        AutoCloseable parentRegistration = cancellation.onCancel(
                () -> requestCancellation.cancel(cancellation.reason()));
        DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> requestCancellation.cancel("Stream cancelled"));
        Thread.startVirtualThread(
                () -> execute(request, requestCancellation, parentRegistration, stream, sink));
        return stream;
    }

    /** Replays steps and converts every failure into the standard terminal event/result pair. */
    private void execute(
            CompletionRequest request,
            CancellationTokenSource requestCancellation,
            AutoCloseable parentRegistration,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream,
            ModelEventSink sink) {
        AtomicReference<Throwable> sinkFailure = new AtomicReference<>();
        ModelEventSink guardedSink =
                AbstractStreamingProvider.guardedSink(sink, requestCancellation, sinkFailure);
        AssistantMessageAccumulator accumulator =
                new AssistantMessageAccumulator(request, stream, guardedSink);
        try {
            requestCancellation.throwIfCancelled();
            accumulator.start();
            Usage usage = Usage.ZERO;
            boolean toolCalled = false;
            while (true) {
                requestCancellation.throwIfCancelled();
                Step step = steps.poll();
                if (step == null) {
                    break;
                }
                if (step instanceof TextStep text) {
                    int index = accumulator.beginText();
                    for (String chunk : text.chunks()) {
                        accumulator.appendText(index, chunk);
                    }
                    accumulator.endText(index);
                } else if (step instanceof ThinkingStep thinking) {
                    int index = accumulator.beginThinking();
                    for (String chunk : thinking.chunks()) {
                        accumulator.appendThinking(index, chunk);
                    }
                    accumulator.endThinking(index);
                } else if (step instanceof ToolStep tool) {
                    ToolCall call = tool.call();
                    int index = accumulator.beginToolCall(call.id(), call.name());
                    if (!call.hasArgumentsError()) {
                        String raw = codec.toJson(call.arguments());
                        accumulator.appendToolCall(index, raw);
                    }
                    accumulator.endToolCall(index, call);
                    toolCalled = true;
                } else if (step instanceof DelayStep delay) {
                    await(delay.delay(), requestCancellation);
                } else if (step instanceof ErrorStep error) {
                    throw error.error();
                } else if (step instanceof UsageStep reportedUsage) {
                    usage = reportedUsage.usage();
                    accumulator.updateUsage(usage);
                }
            }
            AssistantMessage message = accumulator.complete(
                    toolCalled ? StopReason.TOOL_USE : StopReason.STOP, usage, null);
            accumulator.completeStream(
                    new AssistantMessageEvent.Done(message.stopReason(), message), message);
        } catch (Throwable error) {
            Throwable recordedSinkFailure = sinkFailure.get();
            JaException failure = recordedSinkFailure != null
                    ? AbstractStreamingProvider.normalizeSinkFailure(recordedSinkFailure)
                    : requestCancellation.isCancelled()
                            ? JaException.cancelled(requestCancellation.reason(), error)
                            : error instanceof JaException jaException
                                    ? jaException
                                    : JaException.internalError("Mock provider failed", error);
            AbstractStreamingProvider.failTerminal(accumulator, stream, failure, sinkFailure);
        } finally {
            running.set(false);
            closeRegistration(parentRegistration);
            requestCancellation.close();
        }
    }

    /**
     * Waits for a scripted delay with immediate cancellation notification, using the latch result
     * for the fast path and re-checking the token after timeout to avoid a cancellation race.
     */
    private static void await(Duration delay, CancellationToken cancellation) {
        if (delay.isZero()) {
            cancellation.throwIfCancelled();
            return;
        }
        CountDownLatch cancelled = new CountDownLatch(1);
        AutoCloseable registration = cancellation.onCancel(cancelled::countDown);
        try {
            if (cancelled.await(delay.toNanos(), TimeUnit.NANOSECONDS)) {
                cancellation.throwIfCancelled();
            }
            cancellation.throwIfCancelled();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Mock delay was interrupted", error);
        } finally {
            closeRegistration(registration);
        }
    }

    /** Copies script chunks and rejects an empty block script. */
    private static List<String> scriptChunks(String[] chunks) {
        Objects.requireNonNull(chunks, "chunks");
        if (chunks.length == 0) {
            throw JaException.invalidArgument("Mock content requires at least one chunk");
        }
        return List.copyOf(Arrays.asList(chunks));
    }

    /** Closes a registration without hiding the script outcome. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close mock cancellation registration", error);
        }
    }

    /** Sealed script step union. */
    private sealed interface Step {
    }

    /** Text script step. */
    private record TextStep(List<String> chunks) implements Step {
    }

    /** Thinking script step. */
    private record ThinkingStep(List<String> chunks) implements Step {
    }

    /** Tool script step. */
    private record ToolStep(ToolCall call) implements Step {
    }

    /** Delay script step. */
    private record DelayStep(Duration delay) implements Step {
    }

    /** Error script step. */
    private record ErrorStep(JaException error) implements Step {
    }

    /** Usage script step. */
    private record UsageStep(Usage usage) implements Step {
    }
}
