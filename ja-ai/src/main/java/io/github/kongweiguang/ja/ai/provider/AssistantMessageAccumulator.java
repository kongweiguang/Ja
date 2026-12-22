/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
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
    /** Sentinel id used only for the transient placeholder before a streamed identity arrives. */
    private static final String PENDING_TOOL_CALL_ID = "__ja-pending-tool-call-id__";
    /** Sentinel name used only for the transient placeholder before a streamed identity arrives. */
    private static final String PENDING_TOOL_CALL_NAME = "__ja-pending-tool-call-name__";

    private final CompletionRequest request;
    private final DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream;
    private final ModelEventSink sink;
    private final List<ContentBlock> content = new ArrayList<>();
    private final Instant timestamp = Instant.now();
    private final long startedNanos = System.nanoTime();

    private String responseId;
    private Usage usage = Usage.ZERO;
    private StopReason stopReason = StopReason.STOP;
    private String errorMessage;
    private boolean started;
    private boolean terminalDelivered;
    private volatile boolean visibleOutput;

    /** Creates an accumulator owned by one logical request, shared only by its retry attempts. */
    public AssistantMessageAccumulator(
            CompletionRequest request,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream) {
        this(request, stream, ModelEventSink.noop());
    }

    /**
     * Creates an accumulator owned by one logical request that forwards every ordered event to
     * both the lossless internal sink and the bounded external event stream.
     */
    public AssistantMessageAccumulator(
            CompletionRequest request,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream,
            ModelEventSink sink) {
        this.request = Objects.requireNonNull(request, "request");
        this.stream = Objects.requireNonNull(stream, "stream");
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /** Emits Start exactly once across all retry attempts. */
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        emit(new AssistantMessageEvent.Start(snapshot(false)));
    }

    /** Starts a text block and returns its stable content index. */
    public synchronized int beginText() {
        visibleOutput = true;
        content.add(TextContent.of(""));
        int index = content.size() - 1;
        emit(new AssistantMessageEvent.TextStart(index, snapshot(false)));
        return index;
    }

    /** Appends text to an existing block and emits its immutable partial snapshot. */
    public synchronized void appendText(int index, String delta) {
        Objects.requireNonNull(delta, "delta");
        TextContent block = block(index, TextContent.class);
        content.set(index, new TextContent(block.text() + delta, block.textSignature()));
        visibleOutput = true;
        emit(new AssistantMessageEvent.TextDelta(index, delta, snapshot(false)));
    }

    /** Emits the authoritative end of a text block. */
    public synchronized void endText(int index) {
        TextContent block = block(index, TextContent.class);
        emit(new AssistantMessageEvent.TextEnd(index, block.text(), snapshot(false)));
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
        emit(new AssistantMessageEvent.ThinkingStart(index, snapshot(false)));
        return index;
    }

    /** Appends reasoning text while preserving signature and redaction metadata. */
    public synchronized void appendThinking(int index, String delta) {
        Objects.requireNonNull(delta, "delta");
        ThinkingContent block = block(index, ThinkingContent.class);
        content.set(index, new ThinkingContent(
                block.thinking() + delta, block.thinkingSignature(), block.redacted()));
        visibleOutput = true;
        emit(new AssistantMessageEvent.ThinkingDelta(index, delta, snapshot(false)));
    }

    /** Updates opaque reasoning replay metadata without inventing a user-visible text delta. */
    public synchronized void updateThinkingSignature(int index, String signature) {
        ThinkingContent block = block(index, ThinkingContent.class);
        content.set(index, new ThinkingContent(block.thinking(), signature, block.redacted()));
    }

    /** Emits the authoritative end of a reasoning block. */
    public synchronized void endThinking(int index) {
        ThinkingContent block = block(index, ThinkingContent.class);
        emit(new AssistantMessageEvent.ThinkingEnd(index, block.thinking(), snapshot(false)));
    }

    /**
     * Starts a tool call whose arguments are still incomplete and must not be executed.
     *
     * <p>Streaming providers may not have received the real {@code id} or {@code name} yet when
     * the first fragment arrives. Because {@link ToolCall} now rejects blank identities at the
     * domain boundary, this placeholder substitutes a clearly-marked non-blank sentinel for blank
     * inputs INTERNALLY ONLY. The sentinel never appears in any emitted event or snapshot — the
     * {@link AssistantMessageEvent.ToolCallStart} event carries empty strings for unresolved
     * identity fields, and {@link #snapshot(boolean)} filters any ToolCall still carrying a
     * sentinel from published {@link AssistantMessage} instances. The placeholder is always
     * replaced by {@link #endToolCall(int, ToolCall)},
     * {@link #updateToolCallIdentity(int, String, String)}, or
     * {@link #invalidateToolCall(int, String)} before any terminal snapshot is published.
     */
    public synchronized int beginToolCall(String id, String name) {
        visibleOutput = true;
        boolean pendingId = id == null || id.isBlank();
        boolean pendingName = name == null || name.isBlank();
        String internalId = pendingId ? PENDING_TOOL_CALL_ID : id;
        String internalName = pendingName ? PENDING_TOOL_CALL_NAME : name;
        content.add(ToolCall.of(
                internalId,
                internalName,
                io.github.kongweiguang.ja.ai.json.JsonObject.empty()));
        int index = content.size() - 1;
        // P1-05C: Never emit placeholder sentinels in the event — pass empty strings for
        // unresolved identity fields so no subscriber can observe the internal sentinels.
        emit(new AssistantMessageEvent.ToolCallStart(
                index,
                pendingId ? "" : id,
                pendingName ? "" : name,
                snapshot(false)));
        return index;
    }

    /**
     * Updates the accumulator's pending tool-call identity slot when a provider resolves a
     * non-blank {@code id} or {@code name} from a later streaming delta.
     *
     * <p>P1-05C: Without this synchronization, a stream that begins with a blank identity and is
     * later interrupted would expose the internal {@code __ja-pending-tool-call-id__} /
     * {@code __ja-pending-tool-call-name__} sentinels as a genuine {@link ToolCall} identity in
     * terminal/error snapshots. Providers must call this method whenever they resolve a real
     * identity value so the accumulator always reflects the latest authentic identity.
     *
     * @param index content index returned by {@link #beginToolCall(String, String)}
     * @param id resolved non-blank call id, or {@code null} to leave the current id unchanged
     * @param name resolved non-blank tool name, or {@code null} to leave the current name unchanged
     */
    public synchronized void updateToolCallIdentity(int index, String id, String name) {
        ToolCall call = block(index, ToolCall.class);
        String resolvedId = id != null && !id.isBlank() ? id : call.id();
        String resolvedName = name != null && !name.isBlank() ? name : call.name();
        // Never regress an authentic identity back to a pending placeholder.
        if (PENDING_TOOL_CALL_ID.equals(resolvedId) && !PENDING_TOOL_CALL_ID.equals(call.id())) {
            resolvedId = call.id();
        }
        if (PENDING_TOOL_CALL_NAME.equals(resolvedName) && !PENDING_TOOL_CALL_NAME.equals(call.name())) {
            resolvedName = call.name();
        }
        if (!resolvedId.equals(call.id()) || !resolvedName.equals(call.name())) {
            content.set(index, new ToolCall(
                    resolvedId,
                    resolvedName,
                    call.arguments(),
                    call.argumentsError(),
                    call.thoughtSignature()));
        }
    }

    /**
     * Updates opaque provider replay metadata on a tool call without emitting a user-visible delta.
     *
     * <p>Mirrors {@link #updateThinkingSignature(int, String)} so protocols like Gemini can carry
     * thought signatures across multi-turn tool replay without leaking them into streaming deltas.
     */
    public synchronized void updateToolCallThoughtSignature(int index, String thoughtSignature) {
        ToolCall call = block(index, ToolCall.class);
        if (!Objects.equals(call.thoughtSignature(), thoughtSignature)) {
            content.set(index, call.withThoughtSignature(thoughtSignature));
        }
    }

    /** Emits a raw argument fragment without treating it as valid JSON. */
    public synchronized void appendToolCall(int index, String delta) {
        Objects.requireNonNull(delta, "delta");
        block(index, ToolCall.class);
        visibleOutput = true;
        emit(new AssistantMessageEvent.ToolCallDelta(index, delta, snapshot(false)));
    }

    /**
     * Replaces a partial call with its final parsed or explicitly invalid value, preserving any
     * previously recorded thought signature when the finalized call omits one.
     */
    public synchronized void endToolCall(int index, ToolCall toolCall) {
        Objects.requireNonNull(toolCall, "toolCall");
        ToolCall existing = block(index, ToolCall.class);
        ToolCall resolved = toolCall.thoughtSignature() == null && existing.thoughtSignature() != null
                ? toolCall.withThoughtSignature(existing.thoughtSignature())
                : toolCall;
        content.set(index, resolved);
        emit(new AssistantMessageEvent.ToolCallEnd(index, resolved, snapshot(false)));
    }

    /**
     * Marks an interrupted call invalid so no consumer can mistake partial arguments for valid input.
     *
     * <p>P1-05C-R3: Content indices are NEVER shifted by invalidation. The slot is replaced
     * in-place with an invalid ToolCall; when both identity fields still carry internal pending
     * sentinels, {@link #snapshot(boolean)} filters the entry out of published messages. Removing
     * the entry here would shift every subsequent content index and break provider-side
     * invalidation loops that iterate tool assemblies by their original content index.
     */
    public synchronized void invalidateToolCall(int index, String error) {
        ToolCall call = block(index, ToolCall.class);
        // Always replace in-place — never remove — so content indices remain 100% stable.
        // snapshot() already drops any ToolCall still carrying a pending sentinel identity.
        content.set(index, new ToolCall(
                call.id(),
                call.name(),
                io.github.kongweiguang.ja.ai.json.JsonObject.empty(),
                error,
                call.thoughtSignature()));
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

    /**
     * Delivers the terminal {@link AssistantMessageEvent.Done} event to the internal sink and then
     * atomically completes the underlying event stream.
     *
     * <p>Notifying the sink first guarantees internal consumers observe the terminal event strictly
     * before {@link DefaultEventStream#result()} completes.
     */
    public synchronized boolean completeStream(
            AssistantMessageEvent.Done event, AssistantMessage message) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(message, "message");
        if (terminalDelivered) {
            return false;
        }
        terminalDelivered = true;
        sink.accept(event);
        return stream.complete(event, message);
    }

    /**
     * Delivers the terminal {@link AssistantMessageEvent.Error} event to the internal sink and then
     * atomically fails the underlying event stream.
     *
     * <p>Notifying the sink first guarantees internal consumers observe the terminal error event
     * strictly before {@link DefaultEventStream#result()} completes exceptionally.
     */
    public synchronized boolean failStream(
            AssistantMessageEvent.Error event, Throwable cause) {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(cause, "cause");
        if (terminalDelivered) {
            return false;
        }
        terminalDelivered = true;
        sink.accept(event);
        return stream.fail(event, cause);
    }

    /**
     * Dispatches one non-terminal event synchronously to the lossless internal sink before
     * publishing to the bounded external stream.
     */
    private void emit(AssistantMessageEvent event) {
        sink.accept(event);
        stream.emit(event);
    }

    /**
     * Creates an immutable snapshot; only terminal snapshots include elapsed duration and errors.
     *
     * <p>P1-05C: Any ToolCall still carrying internal pending placeholder identity strings is
     * filtered out before the snapshot is published. This is a defense-in-depth guarantee that
     * {@code __ja-pending-tool-call-id__} / {@code __ja-pending-tool-call-name__} can never
     * appear in ANY emitted {@link AssistantMessage}, regardless of which provider code path
     * produced the snapshot.
     */
    private AssistantMessage snapshot(boolean terminal) {
        List<ContentBlock> safeContent = new ArrayList<>(content.size());
        for (ContentBlock block : content) {
            if (block instanceof ToolCall call
                    && (PENDING_TOOL_CALL_ID.equals(call.id())
                            || PENDING_TOOL_CALL_NAME.equals(call.name()))) {
                // Drop any tool call whose identity was never authentically resolved.
                continue;
            }
            safeContent.add(block);
        }
        return new AssistantMessage(
                List.copyOf(safeContent),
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
