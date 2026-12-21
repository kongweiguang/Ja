/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Wave 1 lifecycle event records and the observable middleware extension.
 *
 * @author kongweiguang
 */
class AgentLifecycleEventTest {
    private static final String SESSION_ID = "session-1";
    private static final String RUN_ID = "run-1";
    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EXPIRES = Instant.parse("2026-01-01T00:05:00Z");

    /** Verifies the approval request and resolution events carry non-null views and version bounds. */
    @Test
    void validatesApprovalLifecycleEvents() {
        ApprovalBatchView batch = batchView();
        AgentEvent.ApprovalRequested requested =
                new AgentEvent.ApprovalRequested(SESSION_ID, RUN_ID, batch);
        assertInstanceOf(AgentEvent.class, requested);
        assertEquals(SESSION_ID, requested.sessionId());
        assertEquals(RUN_ID, requested.runId());
        assertSame(batch, requested.batch());
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ApprovalRequested(null, RUN_ID, batch));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ApprovalRequested(SESSION_ID, null, batch));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ApprovalRequested(SESSION_ID, RUN_ID, null));

        ApprovalView approval = resolvedView();
        AgentEvent.ApprovalResolved resolved =
                new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, approval, 3L);
        assertInstanceOf(AgentEvent.class, resolved);
        assertSame(approval, resolved.approval());
        assertEquals(3L, resolved.batchVersion());
        new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, approval, 0L);
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, approval, -1L));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, null, 1L));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ApprovalResolved(null, RUN_ID, approval, 1L));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ApprovalResolved(SESSION_ID, null, approval, 1L));
    }

    /** Verifies suspension and resume events require a batch identity and positive turn index. */
    @Test
    void validatesSuspendedAndResumedEvents() {
        AgentEvent.RunSuspended suspended =
                new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 2);
        AgentEvent.RunResumed resumed =
                new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 2);
        assertInstanceOf(AgentEvent.class, suspended);
        assertInstanceOf(AgentEvent.class, resumed);
        assertEquals("batch-1", suspended.batchId());
        assertEquals(2, suspended.turnIndex());
        assertEquals("batch-1", resumed.batchId());
        assertEquals(2, resumed.turnIndex());

        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, null, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "  ", 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", -1));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.RunSuspended(null, RUN_ID, "batch-1", 1));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.RunSuspended(SESSION_ID, null, "batch-1", 1));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.RunResumed(SESSION_ID, RUN_ID, null, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.RunResumed(SESSION_ID, RUN_ID, " ", 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 0));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.RunResumed(null, RUN_ID, "batch-1", 1));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.RunResumed(SESSION_ID, null, "batch-1", 1));
    }

    /** Verifies model call start events validate counters and route identity text. */
    @Test
    void validatesModelCallStartedEvent() {
        AgentEvent.ModelCallStarted started = new AgentEvent.ModelCallStarted(
                SESSION_ID, RUN_ID, 1, 2, "openai", "responses", "gpt-5");
        assertInstanceOf(AgentEvent.class, started);
        assertEquals(1, started.turnIndex());
        assertEquals(2, started.attempt());
        assertEquals("openai", started.provider());
        assertEquals("responses", started.api());
        assertEquals("gpt-5", started.model());

        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 0, 1, "openai", "responses", "gpt-5"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 0, "openai", "responses", "gpt-5"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 1, null, "responses", "gpt-5"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 1, " ", "responses", "gpt-5"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 1, "openai", "", "gpt-5"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, RUN_ID, 1, 1, "openai", "responses", " "));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallStarted(
                        null, RUN_ID, 1, 1, "openai", "responses", "gpt-5"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallStarted(
                        SESSION_ID, null, 1, 1, "openai", "responses", "gpt-5"));
    }

    /** Verifies model call end events require usage, duration, outcome, and positive counters. */
    @Test
    void validatesModelCallEndedEvent() {
        Usage usage = new Usage(10, 5, 2, 1, 3, 15);
        Duration duration = Duration.ofMillis(250);
        AgentEvent.ModelCallEnded ended = new AgentEvent.ModelCallEnded(
                SESSION_ID, RUN_ID, 1, 2, usage, duration, "completed");
        assertInstanceOf(AgentEvent.class, ended);
        assertSame(usage, ended.usage());
        assertSame(duration, ended.duration());
        assertEquals("completed", ended.outcome());

        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallEnded(
                        SESSION_ID, RUN_ID, 0, 1, usage, duration, "completed"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallEnded(
                        SESSION_ID, RUN_ID, 1, -1, usage, duration, "completed"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallEnded(
                        SESSION_ID, RUN_ID, 1, 1, null, duration, "completed"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallEnded(
                        SESSION_ID, RUN_ID, 1, 1, usage, null, "completed"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallEnded(
                        SESSION_ID, RUN_ID, 1, 1, usage, duration, " "));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallEnded(
                        null, RUN_ID, 1, 1, usage, duration, "completed"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallEnded(
                        SESSION_ID, null, 1, 1, usage, duration, "completed"));
    }

    /** Verifies output correction events expose metric-safe strategy and reason text. */
    @Test
    void validatesOutputCorrectionRequestedEvent() {
        AgentEvent.OutputCorrectionRequested correction = new AgentEvent.OutputCorrectionRequested(
                SESSION_ID, RUN_ID, 1, 2, "strict-schema", "missing required field");
        assertInstanceOf(AgentEvent.class, correction);
        assertEquals(1, correction.turnIndex());
        assertEquals(2, correction.attempt());
        assertEquals("strict-schema", correction.strategy());
        assertEquals("missing required field", correction.reason());

        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 0, 1, "strict-schema", "reason"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 1, 0, "strict-schema", "reason"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 1, 1, null, "reason"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 1, 1, " ", "reason"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 1, 1, "strict-schema", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        SESSION_ID, RUN_ID, 1, 1, "strict-schema", ""));
    }

    /** Verifies delegated sub-run completion events require child identities and an outcome. */
    @Test
    void validatesSubRunEndedEvent() {
        AgentEvent.SubRunEnded ended = new AgentEvent.SubRunEnded(
                SESSION_ID, RUN_ID, "child-session-1", "child-run-1", "completed");
        assertInstanceOf(AgentEvent.class, ended);
        assertEquals("child-session-1", ended.childSessionId());
        assertEquals("child-run-1", ended.childRunId());
        assertEquals("completed", ended.outcome());

        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, null, "child-run-1", "completed"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, " ", "child-run-1", "completed"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, "child-session-1", null, "completed"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, "child-session-1", "", "completed"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, "child-session-1", "child-run-1", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, RUN_ID, "child-session-1", "child-run-1", " "));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SubRunEnded(
                        null, RUN_ID, "child-session-1", "child-run-1", "completed"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SubRunEnded(
                        SESSION_ID, null, "child-session-1", "child-run-1", "completed"));
    }

    /** Verifies the default middleware observeRun hook is empty and can be overridden. */
    @Test
    void defaultObserveRunReturnsEmptyOptional() {
        AgentMiddleware defaults = new AgentMiddleware() {};

        assertEquals(0, defaults.order());
        Optional<EventSubscriber<AgentEvent>> observed =
                defaults.observeRun(SessionKey.of(SESSION_ID), RUN_ID);
        assertTrue(observed.isEmpty());

        EventSubscriber<AgentEvent> observer = event -> {};
        AgentMiddleware custom = new AgentMiddleware() {
            @Override
            public Optional<EventSubscriber<AgentEvent>> observeRun(SessionKey key, String runId) {
                return Optional.of(observer);
            }
        };
        assertEquals(Optional.of(observer), custom.observeRun(SessionKey.of(SESSION_ID), RUN_ID));
    }

    /** Creates one pending approval view for the sample frozen batch. */
    private static ApprovalView pendingView() {
        return new ApprovalView(request(), ApprovalStatus.PENDING, null);
    }

    /** Creates one resolved approval view with a matching approval resolution. */
    private static ApprovalView resolvedView() {
        ApprovalResolution resolution = new ApprovalResolution(
                "approval-1", ApprovalDecision.APPROVE, "user-1", "approved", CREATED);
        return new ApprovalView(request(), ApprovalStatus.APPROVED, resolution);
    }

    /** Creates one immutable sample approval batch view. */
    private static ApprovalBatchView batchView() {
        return new ApprovalBatchView(
                "batch-1", RUN_ID, 2L, 7L, List.of(pendingView()), CREATED);
    }

    /** Creates one valid sample approval request owned by the test run. */
    private static ApprovalRequest request() {
        return new ApprovalRequest(
                "approval-1",
                "batch-1",
                SessionKey.of(SESSION_ID),
                RUN_ID,
                0,
                0,
                "call-1",
                "refund_order",
                JsonObject.empty(),
                "requires approval",
                7L,
                "tip-1",
                CREATED,
                EXPIRES);
    }
}
