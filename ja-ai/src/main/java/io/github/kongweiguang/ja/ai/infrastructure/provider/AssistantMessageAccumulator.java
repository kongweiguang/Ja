/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Mutable per-request assembly boundary producing immutable partial and terminal message snapshots.
 *
 * @author kongweiguang
 */
public final class AssistantMessageAccumulator {
    private final CompletionRequest request;
    private final DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream;
    private final List<ContentBlock> content = new ArrayList<>();
    private final Instant timestamp = Instant.now();
    private final long startedNanos = System.nanoTime();

    private String responseId;
    private Usage usage = Usage.ZERO;
    private StopReason stopReason = StopReason.STOP;
    private String errorMessage;
    private boolean started;
    private volatile boolean visibleOutput;

    /** Creates an accumulator owned by one logical request, shared only by its retry attempts. */
    public AssistantMessageAccumulator(
            CompletionRequest request,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream) {
        this.request = Objects.requireNonNull(request, "request");
        this.stream = Objects.requireNonNull(stream, "stream");
    }

    /** Emits Start exactly once across all retry attempts. */
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        stream.emit(new AssistantMessageEvent.Start(snapshot(false)));
    }

    /** Starts a text block and returns its stable content index. */
    public synchronized int beginText() {
        visibleOutput = true;
        content.add(TextContent.of(""));
        int index = content.size() - 1;
        stream.emit(new AssistantMessageEvent.TextStart(index, snapshot(false)));
        return index;
    }

    /** Appends text to an existing block and emits its immutable partial snapshot. */
    public synchronized void appendText(int index, String delta) {
        Objects.requireNonNull(delta, "delta");
        TextContent block = block(index, TextContent.class);
        content.set(index, new TextContent(block.text() + delta, block.textSignature()));
        visibleOutput = true;
        stream.emit(new AssistantMessageEvent.TextDelta(index, delta, snapshot(false)));
    }

    /** Emits the authoritative end of a text block. */
    public synchronized void endText(int index) {
        TextContent block = block(index, TextContent.class);
        stream.emit(new AssistantMessageEvent.TextEnd(index, block.text(), snapshot(false)));
    }

    /** Starts a visible reasoning block. */
    public synchronized int beginThinking() {
        return beginThinking(null, false);
    }

    /** Starts a reasoning block with an optional opaque signature and redaction marker. */
    public synchronized int beginThinking(String signature, boolean redacted) {
        visibleOutput = true;
        content.add(new ThinkingContent("", signature, redacted));
        int index = content.size() - 1;
        stream.emit(new AssistantMessageEvent.ThinkingStart(index, snapshot(false)));
        return index;
    }

    /** Appends reasoning text while preserving signature and redaction metadata. */
    public synchronized void appendThinking(int index, String delta) {
        Objects.requireNonNull(delta, "delta");
        ThinkingContent block = block(index, ThinkingContent.class);
        content.set(index, new ThinkingContent(
                block.thinking() + delta, block.thinkingSignature(), block.redacted()));
        visibleOutput = true;
        stream.emit(new AssistantMessageEvent.ThinkingDelta(index, delta, snapshot(false)));
    }

    /** Updates opaque reasoning replay metadata without inventing a user-visible text delta. */
    public synchronized void updateThinkingSignature(int index, String signature) {
        ThinkingContent block = block(index, ThinkingContent.class);
        content.set(index, new ThinkingContent(block.thinking(), signature, block.redacted()));
    }

    /** Emits the authoritative end of a reasoning block. */
    public synchronized void endThinking(int index) {
        ThinkingContent block = block(index, ThinkingContent.class);
        stream.emit(new AssistantMessageEvent.ThinkingEnd(index, block.thinking(), snapshot(false)));
    }

    /** Starts a tool call whose arguments are still incomplete and must not be executed. */
    public synchronized int beginToolCall(String id, String name) {
        visibleOutput = true;
        content.add(ToolCall.of(id, name, io.github.kongweiguang.ja.ai.domain.json.JsonObject.empty()));
        int index = content.size() - 1;
        stream.emit(new AssistantMessageEvent.ToolCallStart(index, id, name, snapshot(false)));
        return index;
    }

    /** Emits a raw argument fragment without treating it as valid JSON. */
    public synchronized void appendToolCall(int index, String delta) {
        Objects.requireNonNull(delta, "delta");
        block(index, ToolCall.class);
        visibleOutput = true;
        stream.emit(new AssistantMessageEvent.ToolCallDelta(index, delta, snapshot(false)));
    }

    /** Replaces a partial call with its final parsed or explicitly invalid value. */
    public synchronized void endToolCall(int index, ToolCall toolCall) {
        Objects.requireNonNull(toolCall, "toolCall");
        content.set(index, toolCall);
        stream.emit(new AssistantMessageEvent.ToolCallEnd(index, toolCall, snapshot(false)));
    }

    /** Marks an interrupted call invalid so no consumer can mistake partial arguments for valid input. */
    public synchronized void invalidateToolCall(int index, String error) {
        ToolCall call = block(index, ToolCall.class);
        content.set(index, ToolCall.invalid(call.id(), call.name(), error));
    }

    /** Returns the current partial call for protocol assembly bookkeeping. */
    public synchronized ToolCall toolCall(int index) {
        return block(index, ToolCall.class);
    }

    /** Returns the current content count for adapters allocating block indices. */
    public synchronized int contentSize() {
        return content.size();
    }

    /** Updates the upstream response identifier when supplied. */
    public synchronized void updateResponseId(String value) {
        if (value != null && !value.isBlank()) {
            responseId = value;
        }
    }

    /** Replaces usage with the latest cumulative provider report. */
    public synchronized void updateUsage(Usage value) {
        if (value != null) {
            usage = value;
        }
    }

    /** Returns whether any content structure or delta makes retry replay unsafe. */
    public boolean hasEmittedVisibleOutput() {
        return visibleOutput;
    }

    /** Builds the successful terminal message with monotonic elapsed duration. */
    public synchronized AssistantMessage complete(
            StopReason reason, Usage finalUsage, String finalResponseId) {
        stopReason = Objects.requireNonNull(reason, "reason");
        usage = Objects.requireNonNull(finalUsage, "finalUsage");
        responseId = finalResponseId == null || finalResponseId.isBlank() ? null : finalResponseId;
        errorMessage = null;
        return snapshot(true);
    }

    /** Builds the failed terminal message with ERROR or ABORTED semantics. */
    public synchronized AssistantMessage error(JaException cause) {
        Objects.requireNonNull(cause, "cause");
        stopReason = cause.errorCode() == JaErrorCode.CANCELLED ? StopReason.ABORTED : StopReason.ERROR;
        errorMessage = SensitiveDataSanitizer.sanitizeDiagnostic(cause.getMessage(), 1_024);
        return snapshot(true);
    }

    /** Returns the normalized terminal reason selected by {@link #error(JaException)}. */
    public synchronized StopReason errorStopReason() {
        return stopReason;
    }

    /** Creates an immutable snapshot; only terminal snapshots include elapsed duration and errors. */
    private AssistantMessage snapshot(boolean terminal) {
        return new AssistantMessage(
                List.copyOf(content),
                request.model().api(),
                request.model().provider(),
                request.model().model(),
                responseId,
                usage,
                stopReason,
                terminal ? errorMessage : null,
                timestamp,
                terminal ? Duration.ofNanos(Math.max(0, System.nanoTime() - startedNanos)) : Duration.ZERO);
    }

    /** Returns a correctly typed block or identifies an adapter bug as an internal failure. */
    private <T> T block(int index, Class<T> type) {
        if (index < 0 || index >= content.size() || !type.isInstance(content.get(index))) {
            throw JaException.internalError("Invalid content block index " + index, null);
        }
        return type.cast(content.get(index));
    }
}
