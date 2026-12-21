/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.FollowUpQueue;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.SteeringQueue;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final String COMPLETED_OPERATION_PREFIX = "\u0000ja:completed:";

    private final AgentRuntime runtime;
    private final SessionKey key;
    private final SessionStore store;
    private final Consumer<AgentSession> closeListener;
    private final Object lock = new Object();
    private final SteeringQueue steeringQueue = new SteeringQueue();
    private final FollowUpQueue followUpQueue = new FollowUpQueue();
    private final ConcurrentHashMap<String, AgentRun> runsById = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> operationKeysByRunId = new ConcurrentHashMap<>();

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
                        sessionId(), normalizedOperationKey);
                if (existingRunId.isPresent()) {
                    return runsById.computeIfAbsent(
                            existingRunId.get(),
                            runId -> restoredRun(runId, normalizedOperationKey));
                }
            }
            ensureNoActiveRunLocked();
            String runId = UUID.randomUUID().toString();
            SessionSnapshot snapshot = snapshot();
            SessionEntry initialEntry = SessionEntry.message(
                    UUID.randomUUID().toString(),
                    sessionId(),
                    snapshot.tipEntryId(),
                    snapshot.version() + 1,
                    message,
                    Instant.now());
            store.appendEntries(
                    sessionId(),
                    snapshot.version(),
                    snapshot.tipEntryId(),
                    List.of(initialEntry));
            if (normalizedOperationKey != null) {
                store.recordRunOperation(sessionId(), normalizedOperationKey, runId);
            }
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
            return store.switchTip(sessionId(), snapshot.version(), targetEntryId);
        }
    }

    /** Returns a fresh read-only tree projection from the store. */
    public SessionTree tree() {
        return new SessionTree(snapshot(), store.loadEntries(sessionId()));
    }

    /** Returns the latest durable session header. */
    public SessionSnapshot snapshot() {
        return store.findSession(sessionId()).orElseThrow(() -> new SessionNotFoundException(sessionId()));
    }

    /** Returns the active run when one currently owns this session. */
    public Optional<AgentRun> activeRun() {
        synchronized (lock) {
            return Optional.ofNullable(activeRun);
        }
    }

    /** Aborts active work, waits for closure, and removes this facade from the runtime cache. */
    @Override
    public void close() {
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
                run.abort("Session closed");
                run.result().toCompletableFuture().join();
            }
        } catch (RuntimeException error) {
            LOGGER.warn("Session {} close observed an abnormal run result", sessionId(), error);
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
            store.appendEntries(sessionId(), snapshot.version(), snapshot.tipEntryId(), entries);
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
                    sessionId(), snapshot.version(), snapshot.tipEntryId(), List.of(entry));
        }
        if (run != null) {
            run.emit(new io.github.kongweiguang.ja.agent.domain.event.AgentEvent.ContextCompacted(
                    sessionId(), run.runId(), payload.get()));
        }
        return payload;
    }

    /** Records a successful idempotent completion before releasing the active-run slot. */
    private void onRunTerminal(DefaultAgentRun run) {
        try {
            String operationKey = operationKeysByRunId.get(run.runId());
            AgentResult result = run.terminalResult();
            if (operationKey != null && result != null && result.state() == RunState.COMPLETED) {
                store.recordRunOperation(
                        sessionId(), completedOperationKey(operationKey), run.runId());
            }
        } catch (RuntimeException error) {
            LOGGER.warn("Failed to record completed operation for run {}", run.runId(), error);
        } finally {
            synchronized (lock) {
                if (activeRun == run) {
                    activeRun = null;
                }
            }
        }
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
                        sessionId(), completedOperationKey(operationKey))
                .map(runId::equals)
                .orElse(false);
        return new RestoredAgentRun(this, runId, completed);
    }

    /** Returns the internal completion-marker key for an operation key. */
    private static String completedOperationKey(String operationKey) {
        return COMPLETED_OPERATION_PREFIX + operationKey;
    }

    /** Rejects blank or reserved operation keys rather than accidentally sharing an idempotency identity. */
    private static String normalizeOperationKey(String operationKey) {
        if (operationKey == null) {
            return null;
        }
        if (operationKey.isBlank()) {
            throw JaException.invalidArgument("operationKey cannot be blank");
        }
        if (operationKey.startsWith(COMPLETED_OPERATION_PREFIX)) {
            throw JaException.invalidArgument("operationKey uses a reserved prefix");
        }
        return operationKey;
    }
}
