/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.support;

import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.util.Objects;
import java.util.concurrent.CompletionException;

/**
 * Replaces a mock response's terminal reason to exercise LENGTH and ABORTED safety paths deterministically.
 *
 * @author kongweiguang
 */
public final class StopReasonMockProvider implements ModelProvider {
    private final ScriptedMockProvider delegate;
    private final StopReason stopReason;

    /** Creates a terminal-reason adapter around request-scoped mock scripts. */
    public StopReasonMockProvider(ScriptedMockProvider delegate, StopReason stopReason) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.stopReason = Objects.requireNonNull(stopReason, "stopReason");
    }

    /** Returns the wrapped mock protocol. */
    @Override
    public String api() {
        return delegate.api();
    }

    /** Replays mock events and replaces only the authoritative final message and Done event. */
    @Override
    public EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
        ModelEventSink safeSink = sink == null ? ModelEventSink.noop() : sink;
        EventStream<AssistantMessageEvent, AssistantMessage> source =
                delegate.stream(request, cancellation, ModelEventSink.noop());
        DefaultEventStream<AssistantMessageEvent, AssistantMessage> target = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> source.cancel("Cancelled"));
        Thread.startVirtualThread(() -> replay(source, target, safeSink));
        return target;
    }

    /** Copies the source history and completes with the overridden terminal reason. */
    private void replay(
            EventStream<AssistantMessageEvent, AssistantMessage> source,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> target,
            ModelEventSink sink) {
        try {
            AssistantMessage message = source.result().toCompletableFuture().join();
            for (SequencedEvent<AssistantMessageEvent> sequenced : source.historySince(0)) {
                if (!(sequenced.event() instanceof AssistantMessageEvent.Done)
                        && !(sequenced.event() instanceof AssistantMessageEvent.Error)) {
                    sink.accept(sequenced.event());
                    target.emit(sequenced.event());
                }
            }
            AssistantMessage transformed = withStopReason(message, stopReason);
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(stopReason, transformed);
            sink.accept(done);
            target.complete(done, transformed);
        } catch (Throwable error) {
            Throwable cause = error instanceof CompletionException && error.getCause() != null
                    ? error.getCause()
                    : error;
            target.fail(cause);
        } finally {
            source.close();
        }
    }

    /** Copies every assistant field while replacing only the normalized stop reason. */
    private static AssistantMessage withStopReason(AssistantMessage message, StopReason reason) {
        return new AssistantMessage(
                message.content(),
                message.api(),
                message.provider(),
                message.model(),
                message.responseId(),
                message.usage(),
                reason,
                message.errorMessage(),
                message.timestamp(),
                message.duration());
    }
}
