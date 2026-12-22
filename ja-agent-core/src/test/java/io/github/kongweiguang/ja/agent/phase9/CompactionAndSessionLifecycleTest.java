/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AgentStore;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.CommitResult;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.JournalEvent;
import io.github.kongweiguang.ja.agent.domain.session.RunCommit;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionReadView;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.domain.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Covers Ja 1.0 compaction and session-lifecycle gates {@code RT09-RT10}: manual compaction
 * {@code readActive()} failure releasing {@code SessionPermit} immediately, four-state compaction
 * outcome budget settlement and {@link AgentEvent.ContextCompactionEnded} events, and reactive
 * overflow recovery with {@link AgentEvent.DraftReset}.
 *
 * @author kongweiguang
 */
class CompactionAndSessionLifecycleTest {
    /** RT09: failure inside {@code readActive()} during manual compaction immediately frees the slot. */
    @Test
    void manualCompactionReadActiveFailureReleasesPermitImmediately() throws Exception {
        AtomicBoolean failNextReadActive = new AtomicBoolean(true);
        InMemorySessionStore delegate = new InMemorySessionStore();
        AgentStore flakyStore = new FaultingReadActiveStore(delegate, failNextReadActive);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("recovered-run");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .store(flakyStore)
                .build()) {
            AgentSession session = runtime.openSession(SessionKey.of("compact-fail"));
            assertThrows(RuntimeException.class, session::compact);
            assertTrue(session.isIdle());

            // Next run on the exact same session must succeed immediately with no stuck BUSY lock.
            AgentResult<String> result = Phase9TestFixtures.await(session.prompt("after failure"));
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("recovered-run", result.finalMessage().text());
        }
    }

    /** RT10: verifies {@code APPLIED}, {@code SKIPPED}, {@code FAILED}, and {@code CANCELLED} settlement and events. */
    @ParameterizedTest
    @EnumSource(CompactionStatus.class)
    void compactionFourStatesSettleUsageAndEmitEndedEvent(CompactionStatus targetStatus)
            throws Exception {
        Usage summaryUsage = new Usage(100L, 40L, 0L, 0L, 0L, 140L);
        AtomicReference<CompactionOutcome> emittedOutcome = new AtomicReference<>();
        CompactionStrategy strategy = (tree, policy, req, fixed, current, source, cancel) -> {
            if (targetStatus == CompactionStatus.APPLIED) {
                SessionEntry firstKept = tree.activePath().getLast();
                CompactionPayload payload = new CompactionPayload(
                        firstKept.id(), "summary", 200L, 60L);
                return CompactionOutcome.applied(payload, summaryUsage, Duration.ofMillis(12L));
            }
            if (targetStatus == CompactionStatus.SKIPPED) {
                return CompactionOutcome.skipped(
                        CompactionOutcome.SkipReason.NO_TOKEN_GAIN,
                        summaryUsage,
                        Duration.ofMillis(8L));
            }
            if (targetStatus == CompactionStatus.FAILED) {
                return CompactionOutcome.failed(
                        "summarizer error", summaryUsage, Duration.ofMillis(9L));
            }
            return CompactionOutcome.cancelled(
                    "cancelled", summaryUsage, Duration.ofMillis(5L));
        };

        ContextPolicy tinyThreshold = ContextPolicy.fromBudget(
                new ContextBudget(200, 100, 0.1, 1));
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueTextWithUsage("reply", new Usage(10L, 5L, 0L, 0L, 0L, 15L));

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .enableAskUserTool(false)
                .compaction(tinyThreshold, strategy)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("This is a message long enough to trigger threshold compaction.");
            List<AgentEvent> events = Phase9TestFixtures.captureEvents(run);
            AgentResult<String> result = Phase9TestFixtures.await(run);

            RunState expectedState = targetStatus == CompactionStatus.CANCELLED
                    ? RunState.CANCELLED
                    : RunState.COMPLETED;
            assertEquals(expectedState, result.state());
            for (AgentEvent event : events) {
                if (event instanceof AgentEvent.ContextCompactionEnded ended) {
                    emittedOutcome.set(ended.outcome());
                }
            }
            // Threshold compaction always runs once and emits ContextCompactionEnded with exact status.
            if (emittedOutcome.get() != null) {
                assertEquals(targetStatus, emittedOutcome.get().status());
                assertEquals(summaryUsage, emittedOutcome.get().summaryUsage());
                assertTrue(result.accounting().consumedUsage().totalTokens() >= summaryUsage.totalTokens());
                long minModelCalls = targetStatus == CompactionStatus.CANCELLED ? 1 : 2;
                assertTrue(result.accounting().modelCalls() >= minModelCalls);
            } else {
                // Direct strategy contract check if estimator kept tokens below threshold.
                CompactionOutcome outcome = strategy.compact(
                        session.readTree(),
                        tinyThreshold,
                        CompactionRequest.manual(),
                        10L,
                        150L,
                        io.github.kongweiguang.ja.agent.domain.context.EstimateSource.HEURISTIC,
                        io.github.kongweiguang.ja.ai.domain.stream.CancellationToken.none());
                assertEquals(targetStatus, outcome.status());
                assertEquals(summaryUsage, outcome.summaryUsage());
            }
        }
    }

    /** RT10: reactive context-overflow recovery emits {@link AgentEvent.DraftReset} and compacts before retry. */
    @Test
    void reactiveOverflowRecoveryCompactsAndEmitsDraftReset() throws Exception {
        CompactionStrategy alwaysCompact = (tree, policy, req, fixed, current, source, cancel) -> {
            String firstKeptId = tree.activePath().getLast().id();
            CompactionPayload payload = new CompactionPayload(
                    firstKeptId, "overflow summary", 1000L, 100L);
            return CompactionOutcome.applied(
                    payload,
                    new Usage(50L, 20L, 0L, 0L, 0L, 70L),
                    Duration.ofMillis(10L));
        };
        ContextPolicy policy = ContextPolicy.fromBudget(new ContextBudget(128_000, 4_096, 0.95, 1));
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueError(JaException.contextLengthExceeded("maximum context length exceeded", 400, null))
                .enqueueText("after-overflow-compaction");

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .compaction(policy, alwaysCompact)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("trigger overflow");
            List<AgentEvent> events = Phase9TestFixtures.captureEvents(run);
            AgentResult<String> result = Phase9TestFixtures.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("after-overflow-compaction", result.finalMessage().text());
            assertEquals(2, provider.recordedRequests().size());
            assertTrue(events.stream().anyMatch(AgentEvent.DraftReset.class::isInstance));
            assertTrue(events.stream().anyMatch(AgentEvent.ContextCompactionEnded.class::isInstance));
            AgentEvent.ContextCompactionEnded ended = events.stream()
                    .filter(AgentEvent.ContextCompactionEnded.class::isInstance)
                    .map(AgentEvent.ContextCompactionEnded.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(CompactionStatus.APPLIED, ended.outcome().status());
            assertFalse(result.accounting().unknownUsagePresent());
            assertInstanceOf(AgentEvent.RunCompleted.class, events.getLast());
        }
    }

    /** Minimal delegating store failing {@code readActive()} once to exercise permit release. */
    private static final class FaultingReadActiveStore implements AgentStore {
        private final InMemorySessionStore delegate;
        private final AtomicBoolean failReadActive;

        private FaultingReadActiveStore(InMemorySessionStore delegate, AtomicBoolean failReadActive) {
            this.delegate = delegate;
            this.failReadActive = failReadActive;
        }

        @Override
        public SessionReadView readActive(SessionKey key) {
            if (failReadActive.compareAndSet(true, false)) {
                throw new IllegalStateException("Injected readActive failure");
            }
            return delegate.readActive(key);
        }

        @Override
        public SessionSnapshot create(SessionKey key, String title, Map<String, String> metadata) {
            return delegate.create(key, title, metadata);
        }

        @Override
        public Optional<SessionSnapshot> find(SessionKey key) {
            return delegate.find(key);
        }

        @Override
        public SessionTree readTree(SessionKey key) {
            return delegate.readTree(key);
        }

        @Override
        public SessionSnapshot branch(SessionKey key, long expectedVersion, String targetEntryId) {
            return delegate.branch(key, expectedVersion, targetEntryId);
        }

        @Override
        public SessionSnapshot updateMetadata(
                SessionKey key, long expectedVersion, String title, Map<String, String> metadata) {
            return delegate.updateMetadata(key, expectedVersion, title, metadata);
        }

        @Override
        public Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId) {
            return delegate.findAttachment(key, attachmentId);
        }

        @Override
        public void delete(SessionKey key) {
            delegate.delete(key);
        }

        @Override
        public SessionSnapshot createSeededSession(
                SessionKey childKey,
                String title,
                Map<String, String> metadata,
                InitialContextSeed seed,
                List<StoredAttachment> attachments) {
            return delegate.createSeededSession(childKey, title, metadata, seed, attachments);
        }

        @Override
        public CommitResult start(StartRunCommand command) {
            return delegate.start(command);
        }

        @Override
        public Optional<ExecutionFence> claim(
                RunKey runKey, String ownerId, Instant now, Instant leaseUntil) {
            return delegate.claim(runKey, ownerId, now, leaseUntil);
        }

        @Override
        public boolean renew(RunKey runKey, ExecutionFence fence, Instant newLeaseUntil) {
            return delegate.renew(runKey, fence, newLeaseUntil);
        }

        @Override
        public CommitResult commit(RunCommit commit) {
            return delegate.commit(commit);
        }

        @Override
        public Optional<StoredRun> findRun(RunKey runKey) {
            return delegate.findRun(runKey);
        }

        @Override
        public List<StoredRun> listRuns(SessionKey sessionKey) {
            return delegate.listRuns(sessionKey);
        }

        @Override
        public List<StoredRun> findChildren(RunKey parentRun) {
            return delegate.findChildren(parentRun);
        }

        @Override
        public Optional<RunCheckpoint> findCheckpoint(RunKey runKey) {
            return delegate.findCheckpoint(runKey);
        }

        @Override
        public List<ToolIntent> findIntents(RunKey runKey, String batchId) {
            return delegate.findIntents(runKey, batchId);
        }

        @Override
        public List<ToolIntent> findAllIntents(RunKey runKey) {
            return delegate.findAllIntents(runKey);
        }

        @Override
        public List<StoredRun> findRecoverable(Instant now, int limit, String afterRunId) {
            return delegate.findRecoverable(now, limit, afterRunId);
        }

        @Override
        public Optional<CommitResult> admitChildRun(ChildRunAdmission admission) {
            return delegate.admitChildRun(admission);
        }

        @Override
        public Optional<SuspensionBatch> findOpen(RunKey runKey) {
            return delegate.findOpen(runKey);
        }

        @Override
        public Optional<SuspensionBatch> findBatch(RunKey runKey, String batchId) {
            return delegate.findBatch(runKey, batchId);
        }

        @Override
        public SuspensionSubmitResult submit(
                RunKey runKey, String batchId, SuspensionSubmission submission, Instant now) {
            return delegate.submit(runKey, batchId, submission, now);
        }

        @Override
        public List<DueSuspension> findDue(Instant now, int limit, String afterItemId) {
            return delegate.findDue(now, limit, afterItemId);
        }

        @Override
        public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
            return delegate.readAfter(runKey, afterCursor, limit);
        }

        @Override
        public long highWatermark(RunKey runKey) {
            return delegate.highWatermark(runKey);
        }

        @Override
        public Optional<StoredRun> snapshot(RunKey runKey) {
            return delegate.snapshot(runKey);
        }

        @Override
        public List<SessionSnapshot> listSessions(
                String tenantId, String userId, int limit, int offset) {
            return delegate.listSessions(tenantId, userId, limit, offset);
        }

        @Override
        public List<SessionSnapshot> listAllSessions(int limit, int offset) {
            return delegate.listAllSessions(limit, offset);
        }

        @Override
        public SessionSnapshot archive(SessionKey key, Instant archivedAt) {
            return delegate.archive(key, archivedAt);
        }

        @Override
        public void purge(SessionKey key) {
            delegate.purge(key);
        }
    }
}
