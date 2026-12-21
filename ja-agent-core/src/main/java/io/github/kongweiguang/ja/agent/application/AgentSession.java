/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.FollowUpQueue;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.SteeringQueue;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Session facade enforcing one active run, isolated queues, idempotent prompts, and tree operations.
 *
 * @author kongweiguang
 */
public final class AgentSession implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(AgentSession.class);
    private static final int MAX_CACHED_TERMINAL_RUNS = 64;

    private final AgentRuntime runtime;
    private final SessionKey key;
    private final SessionStore store;
    private final Consumer<AgentSession> closeListener;
    private final Object lock = new Object();
    private final SteeringQueue steeringQueue = new SteeringQueue();
    private final FollowUpQueue followUpQueue = new FollowUpQueue();
    /** Access-ordered run cache guarded by {@link #lock}; only terminal entries are evicted. */
    private final LinkedHashMap<String, AgentRun> runsById =
            new LinkedHashMap<>(MAX_CACHED_TERMINAL_RUNS + 1, 0.75f, true);
    /** Operation-key bindings of cached runs, kept in lockstep with {@link #runsById}. */
    private final Map<String, String> operationKeysByRunId = new HashMap<>();

    private DefaultAgentRun activeRun;
    private DefaultAgentRun lastRun;
    private boolean closing;
    private boolean closed;

    /** Creates a facade whose durable state remains owned by the configured store. */
    AgentSession(AgentRuntime runtime, SessionKey key, Consumer<AgentSession> closeListener) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.key = Objects.requireNonNull(key, "key");
        store = runtime.sessionStore();
        this.closeListener = Objects.requireNonNull(closeListener, "closeListener");
    }

    /** Returns the tenant-scoped session key. */
    public SessionKey key() {
        return key;
    }

    /** Returns the global session identity. */
    public String sessionId() {
        return key.sessionId();
    }

    /** Starts a text prompt without an idempotency key. */
    public AgentRun prompt(String text) {
        return prompt(UserMessage.text(text), null);
    }

    /** Starts a structured user prompt without an idempotency key. */
    public AgentRun prompt(UserMessage message) {
        return prompt(message, null);
    }

    /**
     * Starts one serial run or returns the existing run for an idempotency key.
     *
     * <p>The initial message is appended before the run becomes visible. A concurrent different prompt
     * fails fast with {@link SessionBusyException}; the same operation key remains safe to retry.
     */
    public AgentRun prompt(UserMessage message, String operationKey) {
        Objects.requireNonNull(message, "message");
        String normalizedOperationKey = normalizeOperationKey(operationKey);
        synchronized (lock) {
            ensureAvailableLocked();
            if (normalizedOperationKey != null) {
                Optional<String> existingRunId = store.findRunIdByOperationKey(
                        key, normalizedOperationKey);
                if (existingRunId.isPresent()) {
                    return cachedOrRestoredRunLocked(existingRunId.get(), normalizedOperationKey);
                }
            }
            ensureNoActiveRunLocked();
            String proposedRunId = UUID.randomUUID().toString();
            SessionSnapshot snapshot = snapshot();
            SessionEntry initialEntry = SessionEntry.message(
                    UUID.randomUUID().toString(),
                    sessionId(),
                    snapshot.tipEntryId(),
                    snapshot.version() + 1,
                    message,
                    Instant.now());
            SessionStore.OperationAppendResult appendResult;
            if (normalizedOperationKey != null) {
                // The initial user message and operation-key binding commit in one atomic store unit so a
                // crash between two writes can never append the prompt twice on idempotent retry.
                appendResult = store.appendEntriesWithOperation(
                        key,
                        snapshot.version(),
                        snapshot.tipEntryId(),
                        List.of(initialEntry),
                        normalizedOperationKey,
                        proposedRunId);
            } else {
                appendResult = new SessionStore.OperationAppendResult(
                        store.appendEntries(
                                key,
                                snapshot.version(),
                                snapshot.tipEntryId(),
                                List.of(initialEntry)),
                        proposedRunId,
                        false);
            }
            if (appendResult.existingOperation()) {
                return cachedOrRestoredRunLocked(appendResult.runId(), normalizedOperationKey);
            }
            String runId = appendResult.runId();
            DefaultAgentRun run = runtime.loop()
                    .createRun(this, runId, List.of(message), this::onRunTerminal);
            if (normalizedOperationKey != null) {
                runsById.put(runId, run);
                operationKeysByRunId.put(runId, normalizedOperationKey);
            }
            activeRun = run;
            lastRun = run;
            run.start();
            return run;
        }
    }

    /** Enqueues one inner-loop steering text message. */
    public void steer(String text) {
        steer(UserMessage.text(text));
    }

    /** Enqueues one inner-loop steering message without waking an idle session. */
    public void steer(UserMessage message) {
        synchronized (lock) {
            ensureAvailableLocked();
            steeringQueue.enqueue(message);
        }
    }

    /** Enqueues one outer-loop follow-up text message. */
    public void followUp(String text) {
        followUp(UserMessage.text(text));
    }

    /** Enqueues one outer-loop follow-up without mixing it into the steering queue. */
    public void followUp(UserMessage message) {
        synchronized (lock) {
            ensureAvailableLocked();
            followUpQueue.enqueue(message);
        }
    }

    /** Requests cancellation of the active run; an idle session remains idle. */
    public void abort(String reason) {
        DefaultAgentRun run;
        synchronized (lock) {
            run = activeRun;
        }
        if (run != null) {
            run.abort(reason);
        }
    }

    /** Waits until the run active at each observation point reaches a terminal result. */
    public void waitForIdle() {
        while (true) {
            DefaultAgentRun run;
            synchronized (lock) {
                run = activeRun != null ? activeRun : lastRun;
            }
            if (run == null) {
                return;
            }
            run.result().toCompletableFuture().join();
            synchronized (lock) {
                if (activeRun == null && lastRun == run) {
                    return;
                }
            }
        }
    }

    /** Manually compacts an idle session at a safe boundary, ignoring only the automatic threshold. */
    public Optional<CompactionPayload> compact() {
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNoActiveRunLocked();
            return compactInternal(null, true);
        }
    }

    /** Switches this session's tip to an existing entry without copying historical nodes. */
    public SessionSnapshot branch(String targetEntryId) {
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNoActiveRunLocked();
            SessionSnapshot snapshot = snapshot();
            return store.switchTip(key, snapshot.version(), targetEntryId);
        }
    }

    /** Returns a fresh read-only tree projection from the store. */
    public SessionTree tree() {
        return new SessionTree(snapshot(), store.loadEntries(key));
    }

    /** Returns the latest durable session header. */
    public SessionSnapshot snapshot() {
        return store.findSession(key).orElseThrow(() -> new SessionNotFoundException(sessionId()));
    }

    /** Returns the active run when one currently owns this session. */
    public Optional<AgentRun> activeRun() {
        synchronized (lock) {
            return Optional.ofNullable(activeRun);
        }
    }

    /** Aborts active work, waits up to the runtime shutdown timeout, and removes this facade from cache. */
    @Override
    public void close() {
        close(runtime.shutdownTimeout());
    }

    /** Aborts active work and waits only up to the explicit finite timeout before releasing session state. */
    public void close(Duration timeout) {
        closeForShutdown(timeout, "Session closed");
    }

    /** Shared bounded closure path allowing runtime shutdown to supply its own abort reason and deadline. */
    void closeForShutdown(Duration timeout, String abortReason) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        DefaultAgentRun run;
        synchronized (lock) {
            if (closed || closing) {
                return;
            }
            closing = true;
            run = activeRun != null ? activeRun : lastRun;
        }
        try {
            if (run != null) {
                run.abort(abortReason);
                awaitTerminalBounded(run, timeout);
            }
        } finally {
            synchronized (lock) {
                closed = true;
                closing = false;
                activeRun = null;
                lastRun = null;
            }
            closeListener.accept(this);
        }
    }

    /** Waits for a terminal run only until the given deadline, logging a structured warning on timeout. */
    private void awaitTerminalBounded(DefaultAgentRun run, Duration timeout) {
        long timeoutNanos;
        try {
            timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException error) {
            timeoutNanos = Long.MAX_VALUE;
        }
        try {
            run.result().toCompletableFuture().get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            LOGGER.warn(
                    "Session {} close timed out after {} ms while run {} was still active; releasing resources",
                    sessionId(),
                    timeout.toMillis(),
                    run.runId());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            LOGGER.warn(
                    "Session {} close was interrupted while waiting for run {}; releasing resources",
                    sessionId(),
                    run.runId());
        } catch (ExecutionException | CancellationException error) {
            LOGGER.warn(
                    "Session {} close observed an abnormal run result for run {}: {}",
                    sessionId(),
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
        }
    }

    /** Appends one atomic message batch for the active run, including abort-closure results. */
    void appendMessages(DefaultAgentRun run, List<Message> messages) {
        if (messages.isEmpty()) {
            return;
        }
        synchronized (lock) {
            ensureNotClosedLocked();
            SessionSnapshot snapshot = snapshot();
            List<SessionEntry> entries = new ArrayList<>(messages.size());
            String parentId = snapshot.tipEntryId();
            long revision = snapshot.version();
            for (Message message : messages) {
                revision++;
                SessionEntry entry = SessionEntry.message(
                        UUID.randomUUID().toString(),
                        sessionId(),
                        parentId,
                        revision,
                        message,
                        Instant.now());
                entries.add(entry);
                parentId = entry.id();
            }
            store.appendEntries(key, snapshot.version(), snapshot.tipEntryId(), entries);
        }
    }

    /** Executes automatic or manual compaction for the loop and emits its committed boundary. */
    Optional<CompactionPayload> compactForRun(DefaultAgentRun run, boolean force) {
        return compactInternal(run, force);
    }

    /** Returns the strictly inner-loop queue. */
    SteeringQueue steeringQueue() {
        return steeringQueue;
    }

    /** Returns the strictly outer-loop queue. */
    FollowUpQueue followUpQueue() {
        return followUpQueue;
    }

    /** Shares compaction implementation while keeping public idle-only and internal active-run entry points. */
    private Optional<CompactionPayload> compactInternal(DefaultAgentRun run, boolean force) {
        SessionTree tree = tree();
        CompactionStrategy strategy = runtime.compactionStrategy();
        CancellationToken cancellation = run == null ? CancellationToken.none() : run.cancellation();
        Optional<CompactionPayload> payload = force
                ? strategy.compactNow(tree, runtime.contextBudget(), cancellation)
                : strategy.compact(tree, runtime.contextBudget(), cancellation);
        if (payload.isEmpty()) {
            return payload;
        }
        synchronized (lock) {
            ensureNotClosedLocked();
            SessionSnapshot snapshot = snapshot();
            SessionEntry entry = SessionEntry.compaction(
                    UUID.randomUUID().toString(),
                    sessionId(),
                    snapshot.tipEntryId(),
                    snapshot.version() + 1,
                    payload.get(),
                    Instant.now());
            store.appendEntries(
                    key, snapshot.version(), snapshot.tipEntryId(), List.of(entry));
        }
        if (run != null) {
            run.emit(new io.github.kongweiguang.ja.agent.domain.event.AgentEvent.ContextCompacted(
                    sessionId(), run.runId(), payload.get()));
        }
        return payload;
    }

    /** Records a successful idempotent completion before releasing the active-run slot. */
    private void onRunTerminal(DefaultAgentRun run) {
        String operationKey;
        synchronized (lock) {
            operationKey = operationKeysByRunId.get(run.runId());
        }
        try {
            AgentResult result = run.terminalResult();
            if (operationKey != null && result != null && result.state() == RunState.COMPLETED) {
                store.recordCompletedOperation(key, operationKey, run.runId());
            }
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to record completed operation for run {}: {}",
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
        } finally {
            synchronized (lock) {
                if (activeRun == run) {
                    activeRun = null;
                }
                if (operationKeysByRunId.containsKey(run.runId())) {
                    // Re-touch the terminal run before eviction so the cache keeps the most recently
                    // completed/retried terminal runs and never evicts the still-active run.
                    runsById.get(run.runId());
                    evictOverflowTerminalRunsLocked();
                }
            }
        }
    }

    /** Returns the cached run or falls back to the same restored-handle path used after restart. */
    private AgentRun cachedOrRestoredRunLocked(String runId, String operationKey) {
        AgentRun cached = runsById.get(runId);
        if (cached != null) {
            return cached;
        }
        return restoredRun(runId, operationKey);
    }

    /** Evicts least-recently-used terminal runs beyond the fixed bound while preserving active runs. */
    private void evictOverflowTerminalRunsLocked() {
        int terminalCount = 0;
        for (AgentRun cached : runsById.values()) {
            if (isEvictableTerminalRunLocked(cached)) {
                terminalCount++;
            }
        }
        if (terminalCount <= MAX_CACHED_TERMINAL_RUNS) {
            return;
        }
        Iterator<Map.Entry<String, AgentRun>> iterator = runsById.entrySet().iterator();
        while (terminalCount > MAX_CACHED_TERMINAL_RUNS && iterator.hasNext()) {
            Map.Entry<String, AgentRun> entry = iterator.next();
            if (!isEvictableTerminalRunLocked(entry.getValue())) {
                continue;
            }
            iterator.remove();
            operationKeysByRunId.remove(entry.getKey());
            terminalCount--;
        }
    }

    /** Active and non-terminal runs stay pinned until their terminal callback releases them. */
    private boolean isEvictableTerminalRunLocked(AgentRun cached) {
        return cached != activeRun && cached.state().isTerminal();
    }

    /** Rejects new public work while closing or closed. */
    private void ensureAvailableLocked() {
        if (closing || closed) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
    }

    /** Allows an active run to close tool pairs while session closure is waiting for it. */
    private void ensureNotClosedLocked() {
        if (closed) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
    }

    /** Rejects overlapping work until terminal bookkeeping has released the active-run slot. */
    private void ensureNoActiveRunLocked() {
        if (activeRun != null) {
            throw new SessionBusyException(sessionId());
        }
    }

    /** Restores a recorded success or an explicit unknown outcome without re-executing user work. */
    private RestoredAgentRun restoredRun(String runId, String operationKey) {
        boolean completed = store.findRunIdByOperationKey(
                        key, OperationKeys.completedKey(operationKey))
                .map(runId::equals)
                .orElse(false);
        return new RestoredAgentRun(this, runId, completed);
    }

    /** Extracts a safe exception message for warning logs without dumping raw arguments. */
    private static String extractMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null
                && (current instanceof ExecutionException || current instanceof CancellationException)) {
            current = current.getCause();
        }
        return current.getMessage() == null || current.getMessage().isBlank()
                ? current.getClass().getSimpleName()
                : current.getMessage();
    }

    /** Rejects invalid operation keys while preserving null as "no idempotency key" for this facade. */
    private static String normalizeOperationKey(String operationKey) {
        if (operationKey == null) {
            return null;
        }
        return OperationKeys.requireValidOperationKey(operationKey);
    }
}
