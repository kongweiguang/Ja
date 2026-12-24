/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.RecoveryCursor;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.SuspensionStore;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional background scheduler that sweeps both due suspension expirations and recoverable runs
 * using composite keyset pagination ({@link RecoveryCursor}), pre-claim {@link RecoveryValidator}
 * checks, non-blocking admission gating, and fresh per-claim lease timestamps.
 *
 * <p>Each sweep captures one stable {@code scanNow} cutoff for consistent pagination, then refreshes
 * {@code clock.instant()} immediately before each {@link RunExecutionStore#claim} so long scans
 * never issue already-expired leases.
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

    /** Receives a claimed run along with the optional non-blocking permit acquired before claim. */
    @FunctionalInterface
    public interface ClaimedRunHandler {
        /** Accepts ownership of {@code runPermit} when non-null. */
        void accept(
                RunKey runKey,
                ExecutionFence fence,
                ExecutionAdmissionController.AdmissionPermit runPermit);
    }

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
    private final ExecutionAdmissionController admissionController;
    private final ClaimedRunHandler claimHandler;
    private final BiConsumer<RunKey, RecoveryValidationResult.Rejected> rejectionListener;
    private final OperationalMetrics operationalMetrics;
    private final Runnable beginAdmission;
    private final Runnable endAdmission;
    private final AtomicInteger lastBacklogCount = new AtomicInteger();
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean paused = new AtomicBoolean();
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
        this(
                runExecutionStore,
                sessionStore,
                suspensionStore,
                suspensionService,
                recoveryValidator,
                ownerId,
                leaseDuration,
                scanInterval,
                shutdownTimeout,
                pageSize,
                clock,
                null,
                (runKey, fence, permit) -> Objects.requireNonNull(claimHandler, "claimHandler")
                        .accept(runKey, fence),
                rejectionListener);
    }

    /**
     * Creates a scanner enforcing non-blocking admission before claiming leases so saturated nodes
     * never waste ownership generations.
     */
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
            ExecutionAdmissionController admissionController,
            ClaimedRunHandler claimHandler,
            BiConsumer<RunKey, RecoveryValidationResult.Rejected> rejectionListener) {
        this(
                runExecutionStore,
                sessionStore,
                suspensionStore,
                suspensionService,
                recoveryValidator,
                ownerId,
                leaseDuration,
                scanInterval,
                shutdownTimeout,
                pageSize,
                clock,
                admissionController,
                claimHandler,
                rejectionListener,
                OperationalMetrics.noop());
    }

    /**
     * Creates a scanner enforcing non-blocking admission before claiming leases and reporting live
     * sweep outcomes and backlog counts through {@link OperationalMetrics}.
     */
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
            ExecutionAdmissionController admissionController,
            ClaimedRunHandler claimHandler,
            BiConsumer<RunKey, RecoveryValidationResult.Rejected> rejectionListener,
            OperationalMetrics operationalMetrics) {
        this(
                runExecutionStore,
                sessionStore,
                suspensionStore,
                suspensionService,
                recoveryValidator,
                ownerId,
                leaseDuration,
                scanInterval,
                shutdownTimeout,
                pageSize,
                clock,
                admissionController,
                claimHandler,
                rejectionListener,
                operationalMetrics,
                null,
                null);
    }

    /**
     * Creates a scanner with an optional admission barrier. The {@code beginAdmission} and
     * {@code endAdmission} hooks coordinate scanner validation-to-claim work with
     * {@code AgentRuntime.drain(...)}; null hooks default to no-ops.
     */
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
            ExecutionAdmissionController admissionController,
            ClaimedRunHandler claimHandler,
            BiConsumer<RunKey, RecoveryValidationResult.Rejected> rejectionListener,
            OperationalMetrics operationalMetrics,
            Runnable beginAdmission,
            Runnable endAdmission) {
        this.runExecutionStore = Objects.requireNonNull(runExecutionStore, "runExecutionStore");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
        this.suspensionStore = Objects.requireNonNull(suspensionStore, "suspensionStore");
        this.suspensionService = Objects.requireNonNull(suspensionService, "suspensionService");
        this.recoveryValidator = Objects.requireNonNull(recoveryValidator, "recoveryValidator");
        this.ownerId = requireNonBlank(ownerId, "ownerId");
        this.leaseDuration = requirePositive(leaseDuration, "leaseDuration");
        this.scanInterval = requirePositive(scanInterval, "scanInterval");
        this.shutdownTimeout = requireNonNegative(shutdownTimeout, "shutdownTimeout");
        if (pageSize <= 0) {
            throw JaException.invalidArgument("pageSize must be positive");
        }
        this.pageSize = pageSize;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.admissionController = admissionController;
        this.claimHandler = Objects.requireNonNull(claimHandler, "claimHandler");
        this.rejectionListener = rejectionListener == null ? (key, rejected) -> {
            // Optional observer not registered.
        } : rejectionListener;
        this.operationalMetrics = operationalMetrics == null
                ? OperationalMetrics.noop()
                : operationalMetrics;
        this.beginAdmission = beginAdmission == null ? () -> {
            // Optional drain barrier omitted.
        } : beginAdmission;
        this.endAdmission = endAdmission == null ? () -> {
            // Optional drain barrier omitted.
        } : endAdmission;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("ja-recovery-scanner-", 0L).factory());
    }

    /** Returns the number of recovery candidates skipped during the most recent scan. */
    public int lastBacklogCount() {
        return lastBacklogCount.get();
    }

    /** Starts periodic background scanning once; repeated or post-close calls are no-ops. */
    public void start() {
        if (closed.get() || paused.get() || !started.compareAndSet(false, true)) {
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

    /** Stops accepting new recovery claims during graceful drain without shutting down abruptly. */
    public void pause() {
        paused.set(true);
    }

    /**
     * Executes one fault-isolated sweep over overdue suspensions and recoverable runs using a
     * stable scan cutoff and composite {@link RecoveryCursor} pagination.
     *
     * @return counts of expired suspension items, claimed runs, and pre-claim rejections
     */
    public ScanResult scanOnce() {
        if (closed.get() || paused.get()) {
            return new ScanResult(0, 0, 0);
        }
        long startNanos = System.nanoTime();
        Instant scanNow = clock.instant();
        int expired = expireSuspensionsQuietly(scanNow);
        int scanned = 0;
        int claimed = 0;
        int rejected = 0;
        int skipped = 0;
        RecoveryCursor cursor = null;
        while (!closed.get() && !paused.get()) {
            List<StoredRun> page;
            try {
                page = runExecutionStore.findRecoverable(scanNow, pageSize, cursor);
            } catch (RuntimeException error) {
                LOGGER.warn("Recoverable run scan failed: {}", safeMessage(error));
                break;
            }
            if (page.isEmpty()) {
                break;
            }
            for (StoredRun run : page) {
                if (closed.get() || paused.get()) {
                    break;
                }
                scanned++;
                Outcome outcome = processRun(run);
                if (outcome == Outcome.CLAIMED) {
                    claimed++;
                } else if (outcome == Outcome.REJECTED) {
                    rejected++;
                } else {
                    skipped++;
                }
            }
            RecoveryCursor nextCursor = RecoveryCursor.of(page.getLast());
            if (nextCursor.equals(cursor) || page.size() < pageSize) {
                break;
            }
            cursor = nextCursor;
        }
        lastBacklogCount.set(skipped);
        Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
        try {
            operationalMetrics.recordRecoveryScan(scanned, claimed, skipped, elapsed);
        } catch (RuntimeException error) {
            LOGGER.debug("Operational metrics recovery scan hook failed: {}", safeMessage(error));
        }
        return new ScanResult(expired, claimed, rejected);
    }

    /** Stops scheduling and awaits active scan termination up to the configured deadline. */
    @Override
    public void close() {
        close(shutdownTimeout);
    }

    /**
     * Stops scheduling and awaits active scan termination within {@code remainingTimeout}.
     *
     * <p>When {@code remainingTimeout} is zero, interrupts and releases immediately without
     * blocking so callers enforcing a shared monotonic shutdown budget never overshoot.
     *
     * @param remainingTimeout non-negative remaining shutdown budget
     */
    public void close(Duration remainingTimeout) {
        requireNonNegative(remainingTimeout, "remainingTimeout");
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        paused.set(true);
        if (remainingTimeout.isZero()) {
            scheduler.shutdownNow();
            return;
        }
        scheduler.shutdown();
        try {
            long waitNanos = toNanosSaturating(remainingTimeout);
            if (!scheduler.awaitTermination(waitNanos, TimeUnit.NANOSECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException error) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Validates one run, acquires a non-blocking run permit when configured, refreshes
     * {@code clock.instant()} right before claiming the lease, and transfers permit ownership to
     * {@link #claimHandler}.
     */
    private Outcome processRun(StoredRun run) {
        beginAdmission.run();
        try {
            if (closed.get() || paused.get()) {
                return Outcome.SKIPPED;
            }
            ExecutionAdmissionController.AdmissionPermit permit = null;
            boolean permitTransferred = false;
            try {
                RunCheckpoint checkpoint = runExecutionStore.findCheckpoint(run.key()).orElse(null);
                Optional<SessionSnapshot> sessionOpt = sessionStore.find(run.sessionKey());
                if (sessionOpt.isEmpty()) {
                    if (isSupersededByActiveOrAdvancedRun(run)) {
                        return Outcome.SKIPPED;
                    }
                    notifyRejected(
                            run.key(),
                            new RecoveryValidationResult.Rejected(
                                    "SESSION_MISSING",
                                    "Owning session snapshot does not exist",
                                    true));
                    return Outcome.REJECTED;
                }
                SuspensionBatch openSuspension = run.state() == RunState.SUSPENDED
                        ? (checkpoint != null && checkpoint.batchId() != null
                                ? suspensionStore.findBatch(run.key(), checkpoint.batchId()).orElse(null)
                                : suspensionStore.findOpen(run.key()).orElse(null))
                        : null;
                RecoveryValidationResult validation =
                        recoveryValidator.validate(run, checkpoint, sessionOpt.get(), openSuspension);
                if (validation instanceof RecoveryValidationResult.Rejected rejected) {
                    if (rejected.terminal() && isSupersededByActiveOrAdvancedRun(run)) {
                        return Outcome.SKIPPED;
                    }
                    notifyRejected(run.key(), rejected);
                    return Outcome.REJECTED;
                }
                if (closed.get() || paused.get()) {
                    return Outcome.SKIPPED;
                }
                if (admissionController != null) {
                    Optional<ExecutionAdmissionController.AdmissionPermit> acquired =
                            admissionController.tryAcquireRun(run.sessionKey().tenantId());
                    if (acquired.isEmpty()) {
                        return Outcome.SKIPPED;
                    }
                    permit = acquired.get();
                }
                if (closed.get() || paused.get()) {
                    return Outcome.SKIPPED;
                }
                // Refresh wall-clock right before claim so slow scans never issue already-expired leases.
                Instant claimNow = clock.instant();
                Optional<ExecutionFence> claimed = runExecutionStore.claim(
                        run.key(), ownerId, claimNow, claimNow.plus(leaseDuration));
                if (claimed.isEmpty()) {
                    return Outcome.SKIPPED;
                }
                claimHandler.accept(run.key(), claimed.get(), permit);
                permitTransferred = true;
                return Outcome.CLAIMED;
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Recovery scan failed for run {}: {}",
                        run.runId(),
                        safeMessage(error));
                return Outcome.SKIPPED;
            } finally {
                if (!permitTransferred && permit != null) {
                    permit.close();
                }
            }
        } finally {
            endAdmission.run();
        }
    }

    /**
     * Checks whether a scan-page row has already advanced, terminated, or been claimed under an
     * unexpired fence so concurrent worker progress never triggers false terminal rejections.
     */
    private boolean isSupersededByActiveOrAdvancedRun(StoredRun scannedRun) {
        Optional<StoredRun> freshOpt = runExecutionStore.findRun(scannedRun.key());
        if (freshOpt.isEmpty()) {
            return true;
        }
        StoredRun fresh = freshOpt.get();
        if (fresh.state().isTerminal() || fresh.revision() != scannedRun.revision()) {
            return true;
        }
        return fresh.fence() != null && !fresh.fence().isExpiredAt(clock.instant());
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

    /** Validates non-negative durations, allowing {@link Duration#ZERO} for immediate shutdown. */
    private static Duration requireNonNegative(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isNegative()) {
            throw JaException.invalidArgument(name + " cannot be negative");
        }
        return value;
    }

    /** Converts a duration to nanoseconds without overflowing {@code long}. */
    private static long toNanosSaturating(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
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
