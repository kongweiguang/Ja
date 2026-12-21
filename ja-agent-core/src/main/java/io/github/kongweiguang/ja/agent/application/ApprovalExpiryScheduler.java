/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.agent.domain.session.ExpiredApprovalRef;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single daemon scheduler that lazily expires due approval requests across cached sessions with
 * per-session fault isolation.
 *
 * @author kongweiguang
 */
final class ApprovalExpiryScheduler implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ApprovalExpiryScheduler.class);
    private static final Duration DEFAULT_SCAN_INTERVAL = Duration.ofSeconds(30);
    private static final String THREAD_NAME = "ja-approval-expiry";
    private static final int DURABLE_EXPIRY_SCAN_LIMIT = 512;
    private static final int PARTITION_DISCOVERY_PAGE_SIZE = 256;
    private static final int MAX_PARTITION_DISCOVERY_PAGES = 128;

    private final AgentRuntime runtime;
    private final long intervalMillis;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Creates the scheduler with one daemon thread; no thread is started until {@link #start()}.
     *
     * @param runtime owning runtime whose cached sessions are scanned
     * @param scanInterval positive scan period, or {@code null} for the 30-second default
     */
    ApprovalExpiryScheduler(AgentRuntime runtime, Duration scanInterval) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        Duration effective = scanInterval == null ? DEFAULT_SCAN_INTERVAL : scanInterval;
        if (effective.isZero() || effective.isNegative()) {
            throw JaException.invalidArgument("scanInterval must be positive");
        }
        this.intervalMillis = Math.max(1L, effective.toMillis());
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Starts periodic scanning once; repeated or post-close calls are no-ops. */
    void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        try {
            scheduler.scheduleWithFixedDelay(
                    this::scanQuietly, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        } catch (RuntimeException error) {
            started.set(false);
            LOGGER.warn(
                    "Failed to start approval expiry scheduler: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /**
     * Runs one deterministic expiry scan across all cached sessions, isolating per-session failures
     * so one broken session can never prevent other sessions from expiring.
     *
     * @return number of sessions whose expired batch was resumed or closed
     */
    int scanNow() {
        if (closed.get()) {
            return 0;
        }
        List<AgentSession> sessions;
        try {
            sessions = runtime.cachedSessions();
        } catch (RuntimeException error) {
            return 0;
        }
        Set<SessionKey> processed = new LinkedHashSet<>();
        int expired = 0;
        for (AgentSession session : sessions) {
            processed.add(session.key());
            try {
                if (session.expireApprovals(runtime.clock().instant()).isPresent()) {
                    expired++;
                }
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Approval expiry scan failed for session {}: {}",
                        session.sessionId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            }
        }
        expired += scanDurableExpiredApprovals(processed);
        return expired;
    }

    /**
     * Scans durable stores for expired pending approvals in every known or default tenant/user
     * partition so untouched sessions after restart still expire even when never opened.
     */
    private int scanDurableExpiredApprovals(Set<SessionKey> processed) {
        Set<String> partitions = new LinkedHashSet<>();
        partitions.add(SessionKey.DEFAULT_TENANT + "\u0000" + SessionKey.DEFAULT_USER);
        for (SessionKey key : processed) {
            partitions.add(key.tenantId() + "\u0000" + key.userId());
        }
        // P2: Discover every persisted tenant/user partition through bounded pagination so an
        // uncached non-default partition with expired approvals is found after restart.
        int offset = 0;
        for (int page = 0; page < MAX_PARTITION_DISCOVERY_PAGES; page++) {
            List<io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot> sessions;
            try {
                sessions = runtime.sessionStore()
                        .listAllSessions(PARTITION_DISCOVERY_PAGE_SIZE, offset);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Durable session partition discovery failed: {}",
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
                break;
            }
            if (sessions.isEmpty()) {
                break;
            }
            for (io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot snapshot : sessions) {
                SessionKey key = snapshot.key();
                partitions.add(key.tenantId() + "\u0000" + key.userId());
            }
            if (sessions.size() < PARTITION_DISCOVERY_PAGE_SIZE) {
                break;
            }
            offset += sessions.size();
        }
        int expired = 0;
        for (String partition : partitions) {
            String[] parts = partition.split("\u0000", 2);
            String tenantId = parts[0];
            String userId = parts.length > 1 ? parts[1] : SessionKey.DEFAULT_USER;
            List<ExpiredApprovalRef> refs;
            try {
                refs = runtime.sessionStore().findExpiredApprovals(
                        tenantId,
                        userId,
                        runtime.clock().instant(),
                        DURABLE_EXPIRY_SCAN_LIMIT);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Durable approval expiry lookup failed for partition {}/{}: {}",
                        tenantId,
                        userId,
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
                continue;
            }
            for (ExpiredApprovalRef ref : refs) {
                if (!processed.add(ref.sessionKey())) {
                    continue;
                }
                try {
                    var sessionOpt = runtime.findSession(ref.sessionKey());
                    if (sessionOpt.isEmpty()) {
                        continue;
                    }
                    if (sessionOpt.get()
                            .expireApprovals(runtime.clock().instant())
                            .isPresent()) {
                        expired++;
                    }
                } catch (RuntimeException error) {
                    LOGGER.warn(
                            "Durable approval expiry scan failed for session {}: {}",
                            ref.sessionKey().sessionId(),
                            SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
                }
            }
        }
        return expired;
    }

    /** Closes the scheduler idempotently and interrupts any pending scan task. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            scheduler.shutdownNow();
        }
    }

    /** Runs one scheduled scan without allowing failures to terminate the periodic task. */
    private void scanQuietly() {
        try {
            scanNow();
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Approval expiry scan failed: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Returns a concise exception message for sanitized warning logs. */
    private static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
    }
}
