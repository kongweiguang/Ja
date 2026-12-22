/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Configurable recording {@link AgentTool} for deterministic unit and runtime tests.
 *
 * <p>Captures every invocation's context, arguments, start timestamp, and observed cancellation
 * state while supporting canned responses, cancellation-aware delays, policy flags, replay rules,
 * and per-invocation fault injection without mocking frameworks.
 *
 * @author kongweiguang
 */
public final class RecordingTool implements AgentTool {
    private static final Logger LOGGER = LoggerFactory.getLogger(RecordingTool.class);
    private static final JsonObject EMPTY_SCHEMA = JsonObject.builder()
            .put("type", "object")
            .put("properties", JsonObject.empty())
            .build();

    private final ToolDefinition definition;
    private final ToolFlags flags;
    private final Clock clock;
    private final Duration delay;
    private final Supplier<CompletionStage<ToolResult>> defaultHandler;
    private final BiFunction<Invocation, CancellationToken, CompletionStage<ToolResult>> customHandler;
    private final Map<Integer, Supplier<CompletionStage<ToolResult>>> perInvocationHandlers;
    private final List<Invocation> invocations = new ArrayList<>();

    /**
     * Immutable record of one observed tool execution attempt.
     *
     * @param context explicit tenant/run/call context passed by the executor
     * @param arguments validated JSON arguments received for this call
     * @param startedAt timestamp captured from the configured clock when execution began
     * @param cancelled {@code true} when cancellation was observed before or during execution
     */
    public record Invocation(
            ToolCallContext context,
            JsonObject arguments,
            Instant startedAt,
            boolean cancelled) {
        /** Rejects missing invocation metadata at capture time. */
        public Invocation {
            Objects.requireNonNull(context, "context");
            Objects.requireNonNull(arguments, "arguments");
            Objects.requireNonNull(startedAt, "startedAt");
        }
    }

    /** Freezes immutable builder configuration into a thread-safe recording tool. */
    private RecordingTool(Builder builder) {
        this.definition = new ToolDefinition(builder.name, builder.description, builder.parameters);
        this.flags = builder.flags;
        this.clock = builder.clock;
        this.delay = builder.delay;
        this.defaultHandler = builder.defaultHandler;
        this.customHandler = builder.customHandler;
        this.perInvocationHandlers = Map.copyOf(builder.perInvocationHandlers);
    }

    /** Creates a builder for a recording tool named {@code name}. */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /** Convenience factory returning a recording tool that always succeeds with {@code text}. */
    public static RecordingTool returningText(String name, String text) {
        return builder(name).returnsText(text).build();
    }

    /** Returns the tool's model-facing definition. */
    @Override
    public ToolDefinition definition() {
        return definition;
    }

    /** Returns the tool's execution and replay flags. */
    @Override
    public ToolFlags flags() {
        return flags;
    }

    /** Executes the configured script/fault hook while recording full invocation telemetry. */
    @Override
    public CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(cancellation, "cancellation");
        Instant startedAt = clock.instant();
        Invocation initial = new Invocation(context, arguments, startedAt, cancellation.isCancelled());
        int slot;
        int invocationNumber;
        synchronized (invocations) {
            slot = invocations.size();
            invocations.add(initial);
            invocationNumber = invocations.size();
        }
        try {
            awaitDelay(delay, cancellation);
            Supplier<CompletionStage<ToolResult>> override =
                    perInvocationHandlers.get(invocationNumber - 1);
            CompletionStage<ToolResult> stage;
            if (override != null) {
                stage = override.get();
            } else if (customHandler != null) {
                stage = customHandler.apply(initial, cancellation);
            } else {
                stage = defaultHandler.get();
            }
            if (cancellation.isCancelled()) {
                markCancelled(slot);
            }
            return stage.whenComplete((ignored, error) -> {
                if (cancellation.isCancelled()) {
                    markCancelled(slot);
                }
            });
        } catch (RuntimeException error) {
            if (cancellation.isCancelled()) {
                markCancelled(slot);
            }
            return CompletableFuture.failedFuture(error);
        }
    }

    /** Returns an immutable snapshot of all recorded invocations in start order. */
    public List<Invocation> invocations() {
        synchronized (invocations) {
            return List.copyOf(invocations);
        }
    }

    /** Returns the total number of invocations recorded so far. */
    public int invocationCount() {
        synchronized (invocations) {
            return invocations.size();
        }
    }

    /** Returns the most recent invocation, throwing if none have been recorded. */
    public Invocation lastInvocation() {
        synchronized (invocations) {
            if (invocations.isEmpty()) {
                throw new IllegalStateException(
                        "RecordingTool '" + definition.name() + "' has not been invoked");
            }
            return invocations.getLast();
        }
    }

    /** Clears all recorded invocations so the same tool instance can be reused across phases. */
    public void reset() {
        synchronized (invocations) {
            invocations.clear();
        }
    }

    /** Updates the recorded slot when cancellation fires while the invocation is in flight. */
    private void markCancelled(int slot) {
        synchronized (invocations) {
            if (slot >= 0 && slot < invocations.size()) {
                Invocation previous = invocations.get(slot);
                if (!previous.cancelled()) {
                    invocations.set(
                            slot,
                            new Invocation(
                                    previous.context(),
                                    previous.arguments(),
                                    previous.startedAt(),
                                    true));
                }
            }
        }
    }

    /** Waits for the configured delay while waking immediately on cooperative cancellation. */
    private static void awaitDelay(Duration delay, CancellationToken cancellation) {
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
            throw JaException.cancelled("RecordingTool delay interrupted", error);
        } finally {
            try {
                registration.close();
            } catch (Exception error) {
                LOGGER.warn("Failed to close RecordingTool cancellation registration", error);
            }
        }
    }

    /**
     * Fluent builder configuring schema, flags, replay semantics, timing, and fault injection.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private final String name;
        private String description;
        private JsonObject parameters = EMPTY_SCHEMA;
        private ToolFlags flags = ToolFlags.defaults();
        private Clock clock = Clock.systemUTC();
        private Duration delay = Duration.ZERO;
        private Supplier<CompletionStage<ToolResult>> defaultHandler =
                () -> CompletableFuture.completedFuture(ToolResult.text("ok"));
        private BiFunction<Invocation, CancellationToken, CompletionStage<ToolResult>> customHandler;
        private final Map<Integer, Supplier<CompletionStage<ToolResult>>> perInvocationHandlers =
                new HashMap<>();

        /** Initializes a builder with a required non-blank tool name. */
        private Builder(String name) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("name cannot be blank");
            }
            this.name = name;
            this.description = "Recording test tool: " + name;
        }

        /** Sets the model-facing tool description. */
        public Builder description(String description) {
            this.description = Objects.requireNonNull(description, "description");
            return this;
        }

        /** Sets the JSON Schema describing accepted arguments. */
        public Builder parameters(JsonObject parameters) {
            this.parameters = Objects.requireNonNull(parameters, "parameters");
            return this;
        }

        /** Replaces all {@link ToolFlags}. */
        public Builder flags(ToolFlags flags) {
            this.flags = Objects.requireNonNull(flags, "flags");
            return this;
        }

        /** Sets the {@link ReplayPolicy} flag while preserving other flags. */
        public Builder replayPolicy(ReplayPolicy replayPolicy) {
            Objects.requireNonNull(replayPolicy, "replayPolicy");
            this.flags = this.flags.toBuilder().replayPolicy(replayPolicy).build();
            return this;
        }

        /** Sets whether calls require human approval while preserving other flags. */
        public Builder requiresApproval(boolean requiresApproval) {
            this.flags = this.flags.toBuilder().requiresApproval(requiresApproval).build();
            return this;
        }

        /** Sets whether calls are read-only while preserving other flags. */
        public Builder readOnly(boolean readOnly) {
            this.flags = this.flags.toBuilder().readOnly(readOnly).build();
            return this;
        }

        /** Sets whether calls are safe to run concurrently while preserving other flags. */
        public Builder concurrencySafe(boolean concurrencySafe) {
            this.flags = this.flags.toBuilder().concurrencySafe(concurrencySafe).build();
            return this;
        }

        /** Sets whether the completed batch may return directly while preserving other flags. */
        public Builder returnDirect(boolean returnDirect) {
            this.flags = this.flags.toBuilder().returnDirect(returnDirect).build();
            return this;
        }

        /** Sets the clock used to timestamp recorded {@link Invocation#startedAt()} values. */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /** Adds a cancellation-aware delay before each invocation executes its handler. */
        public Builder delay(Duration delay) {
            Objects.requireNonNull(delay, "delay");
            if (delay.isNegative()) {
                throw new IllegalArgumentException("delay cannot be negative: " + delay);
            }
            this.delay = delay;
            return this;
        }

        /** Configures a canned {@link ToolResult} returned for every non-overridden invocation. */
        public Builder returns(ToolResult result) {
            Objects.requireNonNull(result, "result");
            this.defaultHandler = () -> CompletableFuture.completedFuture(result);
            this.customHandler = null;
            return this;
        }

        /** Configures a canned successful text result. */
        public Builder returnsText(String text) {
            return returns(ToolResult.text(text));
        }

        /** Configures a canned error {@link ToolResult} (non-throwing tool failure). */
        public Builder returnsError(String error) {
            return returns(ToolResult.error(error));
        }

        /** Configures a runtime exception thrown on every non-overridden invocation. */
        public Builder failsWith(Supplier<RuntimeException> errorSupplier) {
            Objects.requireNonNull(errorSupplier, "errorSupplier");
            this.defaultHandler = () -> CompletableFuture.failedFuture(errorSupplier.get());
            this.customHandler = null;
            return this;
        }

        /** Configures a fixed custom handler inspecting the invocation and cancellation token. */
        public Builder handler(
                BiFunction<Invocation, CancellationToken, CompletionStage<ToolResult>> handler) {
            this.customHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /** Injects a custom result supplier for the zero-based {@code invocationIndex}. */
        public Builder onCall(int invocationIndex, Supplier<CompletionStage<ToolResult>> handler) {
            if (invocationIndex < 0) {
                throw new IllegalArgumentException("invocationIndex cannot be negative");
            }
            Objects.requireNonNull(handler, "handler");
            this.perInvocationHandlers.put(invocationIndex, handler);
            return this;
        }

        /** Injects a failure for the zero-based {@code invocationIndex} only. */
        public Builder failOnCall(int invocationIndex, Supplier<RuntimeException> errorSupplier) {
            Objects.requireNonNull(errorSupplier, "errorSupplier");
            return onCall(invocationIndex, () -> CompletableFuture.failedFuture(errorSupplier.get()));
        }

        /** Builds the immutable thread-safe {@link RecordingTool}. */
        public RecordingTool build() {
            return new RecordingTool(this);
        }
    }
}
