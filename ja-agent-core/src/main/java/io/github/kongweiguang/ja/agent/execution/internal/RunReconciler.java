/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reconciles locally pinned non-terminal run handles against authoritative store state in batches.
 *
 * <p>Keeping {@code AgentSession.isIdle()} and LRU eviction purely local (zero DB IO) requires a
 * dedicated reconciler that periodically — and before starting new work on a session holding
 * stale suspended handles — queries {@link RunExecutionStore#findRunStatuses(Collection)} and
 * restores full terminal results via {@link StoredRunResultResolver} whenever another node has
 * already finished or cancelled the run.
 *
 * @author kongweiguang
 */
public final class RunReconciler {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunReconciler.class);
    /** Default number of run keys queried per {@code findRunStatuses} batch. */
    public static final int DEFAULT_BATCH_SIZE = 128;
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final RunExecutionStore runStore;
    private final StoredRunResultResolver resultResolver;
    private final int batchSize;

    /** Creates a reconciler using the default 128-key batch size. */
    public RunReconciler(RunExecutionStore runStore, StoredRunResultResolver resultResolver) {
        this(runStore, resultResolver, DEFAULT_BATCH_SIZE);
    }

    /** Creates a reconciler with an explicit positive batch size. */
    public RunReconciler(
            RunExecutionStore runStore, StoredRunResultResolver resultResolver, int batchSize) {
        this.runStore = Objects.requireNonNull(runStore, "runStore");
        this.resultResolver = Objects.requireNonNull(resultResolver, "resultResolver");
        if (batchSize <= 0) {
            throw JaException.invalidArgument("batchSize must be positive");
        }
        this.batchSize = batchSize;
    }

    /**
     * Reconciles a collection of locally held non-terminal run keys using batched lightweight
     * status queries, performing zero store IO when {@code runKeys} is empty.
     *
     * @param runKeys locally held non-terminal run keys to inspect
     * @param onTerminal invoked with the resolved durable result when the store reports a terminal
     *     state
     * @param onCancelRequested optional callback invoked when a non-terminal run has a persisted
     *     cancellation intent
     * @return number of runs reconciled to a terminal state
     */
    public int reconcile(
            Collection<RunKey> runKeys,
            Consumer<ReconciledTerminal> onTerminal,
            Consumer<RunStatus> onCancelRequested) {
        return reconcile(runKeys, onTerminal, onCancelRequested, null);
    }

    /**
     * Reconciles a collection of locally held non-terminal run keys using batched lightweight
     * status queries, performing zero store IO when {@code runKeys} is empty.
     *
     * @param runKeys locally held non-terminal run keys to inspect
     * @param onTerminal invoked with the resolved durable result when the store reports a terminal
     *     state
     * @param onCancelRequested optional callback invoked when a non-terminal run has a persisted
     *     cancellation intent
     * @param onSuspendedCheck optional callback invoked for non-terminal {@code SUSPENDED} runs so
     *     ready batches are resumed even when {@code autoRecovery=false}
     * @return number of runs reconciled to a terminal state
     */
    public int reconcile(
            Collection<RunKey> runKeys,
            Consumer<ReconciledTerminal> onTerminal,
            Consumer<RunStatus> onCancelRequested,
            Consumer<RunKey> onSuspendedCheck) {
        return reconcile(runKeys, onTerminal, onCancelRequested, onSuspendedCheck, null);
    }

    /**
     * Reconciles a collection of locally held non-terminal run keys using batched lightweight
     * status queries, performing zero store IO when {@code runKeys} is empty.
     *
     * @param runKeys locally held non-terminal run keys to inspect
     * @param onTerminal invoked with the resolved durable result when the store reports a terminal
     *     state
     * @param onCancelRequested optional callback invoked when a non-terminal run has a persisted
     *     cancellation intent
     * @param onSuspendedCheck optional callback invoked for non-terminal {@code SUSPENDED} runs so
     *     ready batches are resumed even when {@code autoRecovery=false}
     * @param onMissingRun optional callback invoked only after an authoritative {@code findRun}
     *     confirms a run omitted from batch status results is absent
     * @return number of runs reconciled to a terminal state
     */
    public int reconcile(
            Collection<RunKey> runKeys,
            Consumer<ReconciledTerminal> onTerminal,
            Consumer<RunStatus> onCancelRequested,
            Consumer<RunKey> onSuspendedCheck,
            Consumer<RunKey> onMissingRun) {
        Objects.requireNonNull(onTerminal, "onTerminal");
        if (runKeys == null || runKeys.isEmpty()) {
            return 0;
        }
        List<RunKey> snapshot = new ArrayList<>(runKeys);
        int reconciled = 0;
        for (int start = 0; start < snapshot.size(); start += batchSize) {
            int end = Math.min(snapshot.size(), start + batchSize);
            List<RunKey> chunk = snapshot.subList(start, end);
            Map<RunKey, RunStatus> statuses;
            try {
                statuses = runStore.findRunStatuses(chunk);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Batch run status reconciliation failed for {} keys: {}",
                        chunk.size(),
                        safeMessage(error));
                continue;
            }
            for (RunKey runKey : chunk) {
                RunStatus status = statuses.get(runKey);
                if (status == null) {
                    if (onMissingRun != null) {
                        confirmMissingAndNotify(runKey, onMissingRun);
                    }
                    continue;
                }
                if (status.isTerminal()) {
                    if (reconcileTerminal(runKey, onTerminal)) {
                        reconciled++;
                    }
                    continue;
                }
                if (status.isCancelRequested() && onCancelRequested != null) {
                    try {
                        onCancelRequested.accept(status);
                    } catch (RuntimeException error) {
                        LOGGER.debug(
                                "Cancel-intent reconciliation callback failed for {}: {}",
                                runKey,
                                safeMessage(error));
                    }
                    continue;
                }
                if (status.state() == RunState.SUSPENDED && onSuspendedCheck != null) {
                    try {
                        onSuspendedCheck.accept(runKey);
                    } catch (RuntimeException error) {
                        LOGGER.debug(
                                "Suspended-run reconciliation callback failed for {}: {}",
                                runKey,
                                safeMessage(error));
                    }
                }
            }
        }
        return reconciled;
    }

    /** Confirms absence authoritatively via {@code findRun} before notifying missing-run handlers. */
    private void confirmMissingAndNotify(RunKey runKey, Consumer<RunKey> onMissingRun) {
        try {
            if (runStore.findRun(runKey).isEmpty()) {
                onMissingRun.accept(runKey);
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Authoritative missing-run check failed for {}: {}",
                    runKey,
                    safeMessage(error));
        }
    }

    /** Loads the full durable record and decodes its terminal result before notifying the caller. */
    private boolean reconcileTerminal(RunKey runKey, Consumer<ReconciledTerminal> onTerminal) {
        try {
            Optional<StoredRun> storedOpt = runStore.findRun(runKey);
            if (storedOpt.isEmpty() || !storedOpt.get().state().isTerminal()) {
                return false;
            }
            StoredRun stored = storedOpt.get();
            AgentResult<?> result = resultResolver.resolveWithRegisteredContract(stored);
            onTerminal.accept(new ReconciledTerminal(stored, result));
            return true;
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed reconciling terminal run {}: {}",
                    runKey,
                    safeMessage(error));
            return false;
        }
    }

    /** Sanitizes throwable diagnostics before logging. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }

    /**
     * Reconciled terminal snapshot pairing the authoritative durable row with its restored result.
     *
     * @param storedRun durable terminal run record
     * @param result reconstructed terminal result including {@code finalMessage} and decoded value
     */
    public record ReconciledTerminal(StoredRun storedRun, AgentResult<?> result) {
        /** Validates required fields. */
        public ReconciledTerminal {
            Objects.requireNonNull(storedRun, "storedRun");
            Objects.requireNonNull(result, "result");
        }
    }
}
