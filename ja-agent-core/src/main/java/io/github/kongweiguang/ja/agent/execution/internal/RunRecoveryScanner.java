/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.SuspensionStore;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional background scheduler that sweeps both due suspension expirations and recoverable runs
 * using keyset pagination, pre-claim {@link RecoveryValidator} checks, and a finite shutdown
 * deadline.
 *
 * <p>Validating before {@link RunExecutionStore#claim(RunKey, String, Instant, Instant)} prevents
 * invalid, terminal, or unready runs from consuming ownership leases and advancing fencing
 * generations unnecessarily.
 *
 * @author kongweiguang
 */
public final class RunRecoveryScanner implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunRecoveryScanner.class);
    private static final Duration DEFAULT_SCAN_INTERVAL = Duration.ofSeconds(30L);
    private static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(60L);
    private static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(5L);
    private static final int DEFAULT_PAGE_SIZE = 128;
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final RunExecutionStore runExecutionStore;
    private final SessionStore sessionStore;
    private final SuspensionStore suspensionStore;
    private final SuspensionService suspensionService;
    private final RecoveryValidator recoveryValidator;
    private final String ownerId;
    private final Duration leaseDuration;
    private final Duration scanInterval;
    private final Duration shutdownTimeout;
    private final int pageSize;
    private final Clock clock;
    private final BiConsumer<RunKey, ExecutionFence> claimHandler;
    private final BiConsumer<RunKey, RecoveryValidationResult.Rejected> rejectionListener;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Creates a scanner with default 30-second interval, 60-second lease, 128-row pages, and
     * 5-second shutdown deadline.
     */
    public RunRecoveryScanner(
            RunExecutionStore runExecutionStore,
            SessionStore sessionStore,
            SuspensionStore suspensionStore,
            SuspensionService suspensionService,
            RecoveryValidator recoveryValidator,
            String ownerId,
            Clock clock,
            BiConsumer<RunKey, ExecutionFence> claimHandler) {
        this(
                runExecutionStore,
                sessionStore,
                suspensionStore,
                suspensionService,
                recoveryValidator,
                ownerId,
                DEFAULT_LEASE_DURATION,
                DEFAULT_SCAN_INTERVAL,
                DEFAULT_SHUTDOWN_TIMEOUT,
                DEFAULT_PAGE_SIZE,
                clock,
                claimHandler,
                null);
    }

    /** Creates a scanner with explicit interval, leasing, pagination, and rejection settings. */
    public RunRecoveryScanner(
            RunExecutionStore runExecutionStore,
            SessionStore sessionStore,
            SuspensionStore suspensionStore,
            SuspensionService suspensionService,
            RecoveryValidator recoveryValidator,
            String ownerId,
            Duration leaseDuration,
            Duration scanInterval,
            Duration shutdownTimeout,
            int pageSize,
            Clock clock,
            BiConsumer<RunKey, ExecutionFence> claimHandler,
            BiConsumer<RunKey, RecoveryValidationResult.Rejected> rejectionListener) {
        this.runExecutionStore = Objects.requireNonNull(runExecutionStore, "runExecutionStore");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
        this.suspensionStore = Objects.requireNonNull(suspensionStore, "suspensionStore");
        this.suspensionService = Objects.requireNonNull(suspensionService, "suspensionService");
        this.recoveryValidator = Objects.requireNonNull(recoveryValidator, "recoveryValidator");
        this.ownerId = requireNonBlank(ownerId, "ownerId");
        this.leaseDuration = requirePositive(leaseDuration, "leaseDuration");
        this.scanInterval = requirePositive(scanInterval, "scanInterval");
        this.shutdownTimeout = requirePositive(shutdownTimeout, "shutdownTimeout");
        if (pageSize <= 0) {
            throw JaException.invalidArgument("pageSize must be positive");
        }
        this.pageSize = pageSize;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.claimHandler = Objects.requireNonNull(claimHandler, "claimHandler");
        this.rejectionListener = rejectionListener == null ? (key, rejected) -> {
            // Optional observer not registered.
        } : rejectionListener;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("ja-recovery-scanner-", 0L).factory());
    }

    /** Starts periodic background scanning once; repeated or post-close calls are no-ops. */
    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        long periodMillis = Math.max(1L, scanInterval.toMillis());
        try {
            scheduler.scheduleWithFixedDelay(
                    this::scanQuietly, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
        } catch (RuntimeException error) {
            started.set(false);
            LOGGER.warn("Failed to start run recovery scanner: {}", safeMessage(error));
        }
    }

    /**
     * Executes one fault-isolated sweep over overdue suspensions and recoverable runs.
     *
     * @return counts of expired suspension items, claimed runs, and pre-claim rejections
     */
    public ScanResult scanOnce() {
        if (closed.get()) {
            return new ScanResult(0, 0, 0);
        }
        Instant now = clock.instant();
        int expired = expireSuspensionsQuietly(now);
        int claimed = 0;
        int rejected = 0;
        String cursor = null;
        while (!closed.get()) {
            List<StoredRun> page;
            try {
                page = runExecutionStore.findRecoverable(now, pageSize, cursor);
            } catch (RuntimeException error) {
                LOGGER.warn("Recoverable run scan failed: {}", safeMessage(error));
                break;
            }
            if (page.isEmpty()) {
                break;
            }
            for (StoredRun run : page) {
                if (closed.get()) {
                    break;
                }
                Outcome outcome = processRun(run, now);
                if (outcome == Outcome.CLAIMED) {
                    claimed++;
                } else if (outcome == Outcome.REJECTED) {
                    rejected++;
                }
            }
            String nextCursor = page.getLast().runId();
            if (nextCursor.equals(cursor) || page.size() < pageSize) {
                break;
            }
            cursor = nextCursor;
        }
        return new ScanResult(expired, claimed, rejected);
    }

    /** Stops scheduling and awaits active scan termination up to the configured deadline. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(
                    Math.max(1L, shutdownTimeout.toMillis()), TimeUnit.MILLISECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException error) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** Validates one run before claiming its lease and dispatching it to {@link #claimHandler}. */
    private Outcome processRun(StoredRun run, Instant now) {
        try {
            Optional<SessionSnapshot> sessionOpt = sessionStore.find(run.sessionKey());
            if (sessionOpt.isEmpty()) {
                notifyRejected(
                        run.key(),
                        new RecoveryValidationResult.Rejected(
                                "SESSION_MISSING",
                                "Owning session snapshot does not exist",
                                true));
                return Outcome.REJECTED;
            }
            RunCheckpoint checkpoint = runExecutionStore.findCheckpoint(run.key()).orElse(null);
            SuspensionBatch openSuspension = run.state() == RunState.SUSPENDED
                    ? (checkpoint != null && checkpoint.batchId() != null
                            ? suspensionStore.findBatch(run.key(), checkpoint.batchId()).orElse(null)
                            : suspensionStore.findOpen(run.key()).orElse(null))
                    : null;
            RecoveryValidationResult validation =
                    recoveryValidator.validate(run, checkpoint, sessionOpt.get(), openSuspension);
            if (validation instanceof RecoveryValidationResult.Rejected rejected) {
                notifyRejected(run.key(), rejected);
                return Outcome.REJECTED;
            }
            Optional<ExecutionFence> claimed =
                    runExecutionStore.claim(run.key(), ownerId, now, now.plus(leaseDuration));
            if (claimed.isEmpty()) {
                return Outcome.SKIPPED;
            }
            claimHandler.accept(run.key(), claimed.get());
            return Outcome.CLAIMED;
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Recovery scan failed for run {}: {}",
                    run.runId(),
                    safeMessage(error));
            return Outcome.SKIPPED;
        }
    }

    /** Isolates suspension expiry failures so run recovery continues on the same tick. */
    private int expireSuspensionsQuietly(Instant now) {
        try {
            return suspensionService.expireDue(now, pageSize);
        } catch (RuntimeException error) {
            LOGGER.warn("Due suspension expiry sweep failed: {}", safeMessage(error));
            return 0;
        }
    }

    /** Notifies the optional rejection observer without aborting the surrounding scan loop. */
    private void notifyRejected(RunKey runKey, RecoveryValidationResult.Rejected rejected) {
        try {
            rejectionListener.accept(runKey, rejected);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Recovery rejection listener failed for run {}: {}",
                    runKey.runId(),
                    safeMessage(error));
        }
    }

    /** Runs one scheduled sweep without allowing failures to cancel future ticks. */
    private void scanQuietly() {
        try {
            scanOnce();
        } catch (RuntimeException error) {
            LOGGER.warn("Scheduled recovery scan failed: {}", safeMessage(error));
        }
    }

    /** Validates required non-blank identifiers. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw JaException.invalidArgument(name + " cannot be blank");
        }
        return value;
    }

    /** Validates strictly positive durations. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
        return value;
    }

    /** Returns a redacted diagnostic string for warning logs. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }

    /** Internal per-run disposition recorded during a scan pass. */
    private enum Outcome {
        CLAIMED,
        REJECTED,
        SKIPPED
    }

    /**
     * Summary returned by {@link #scanOnce()}.
     *
     * @param expiredItems number of suspension items expired during this pass
     * @param claimedRuns number of validated runs successfully claimed and dispatched
     * @param rejectedRuns number of runs blocked by pre-claim {@link RecoveryValidator}
     */
    public record ScanResult(int expiredItems, int claimedRuns, int rejectedRuns) {
    }
}
