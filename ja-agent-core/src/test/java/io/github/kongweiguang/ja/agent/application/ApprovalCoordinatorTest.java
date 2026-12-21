/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies safe route fingerprints, output-contract rebinding, and the full single-approval
 * suspend/submit/resume coordinator lifecycle.
 *
 * @author kongweiguang
 */
class ApprovalCoordinatorTest {
    private static final Instant NOW = Instant.parse("2026-05-01T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Route fingerprints ignore credentials, userinfo, query strings, and fragments. */
    @Test
    void routeFingerprintIsDeterministicAndExcludesCredentialsAndEndpointSecrets() {
        ModelRef base = ModelRef.openAi("gpt-4o");
        String fingerprint = ApprovalRecovery.computeRouteFingerprint(base);

        assertTrue(fingerprint.matches("[0-9a-f]{64}"));
        assertEquals(fingerprint, ApprovalRecovery.computeRouteFingerprint(ModelRef.openAi("gpt-4o")));

        ModelRef credentialAndUriChanged = new ModelRef(
                base.provider(),
                base.model(),
                base.api(),
                URI.create(
                        "https://alice:secret@api.openai.com/v1/chat/completions?api_key=sk-secret#frag"),
                "OTHER_CREDENTIAL",
                base.compatibility(),
                base.capabilities());
        assertEquals(fingerprint, ApprovalRecovery.computeRouteFingerprint(credentialAndUriChanged));

        assertNotEquals(
                fingerprint,
                ApprovalRecovery.computeRouteFingerprint(ModelRef.openAi("gpt-4o-mini")));
        assertNotEquals(
                fingerprint,
                ApprovalRecovery.computeRouteFingerprint(
                        base.withEndpoint(URI.create("https://api.openai.com/v2/chat/completions"))));
        assertNotEquals(
                fingerprint,
                ApprovalRecovery.computeRouteFingerprint(new ModelRef(
                        "other-provider",
                        base.model(),
                        ModelApi.OPENAI_COMPLETIONS,
                        base.endpoint(),
                        base.credentialId(),
                        base.compatibility(),
                        base.capabilities())));
    }

    /** Registered contracts resolve by id and fingerprint; missing or changed contracts conflict. */
    @Test
    void resolvesRegisteredContractAndRejectsMissingOrChangedContract() {
        OutputContract<Sample> contract = OutputContracts.forRecord("sample_v1", Sample.class);
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .outputContract(contract)
                .build()) {
            assertTrue(ApprovalRecovery.resolveAndVerifyContract(
                            runtime, continuation(null, null))
                    .isEmpty());
            assertEquals(
                    Optional.of(contract),
                    ApprovalRecovery.resolveAndVerifyContract(
                            runtime, continuation(contract.id(), contract.fingerprint())));

            JaException missing = assertThrows(
                    JaException.class,
                    () -> ApprovalRecovery.resolveAndVerifyContract(
                            runtime, continuation("missing_v1", contract.fingerprint())));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, missing.errorCode());
            assertEquals("A0409", missing.code());
            assertTrue(missing.getMessage().contains("not registered"));

            JaException mismatch = assertThrows(
                    JaException.class,
                    () -> ApprovalRecovery.resolveAndVerifyContract(
                            runtime, continuation(contract.id(), "0".repeat(64))));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, mismatch.errorCode());
            assertTrue(mismatch.getMessage().contains("fingerprint mismatch"));
        }
    }

    /** A real run suspends with zero executions, rejects EXPIRED/blank callers, then resumes once. */
    @Test
    void suspendsPersistsAndResumesApprovedBatchThroughSession() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool refund = Tools.define(
                "refund_order",
                "refund an order",
                permissiveSchema(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-1").build())
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(refund)
                .clock(CLOCK)
                .approvalPolicy(new ApprovalPolicy(
                        Duration.ofHours(1),
                        DefaultApprovalArgumentProjector.strictDefault(),
                        "rev-coordinator"))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("please refund");
            ApprovalBatchView view = awaitPending(session);
            awaitWaiting(run);

            assertEquals(RunState.WAITING_APPROVAL, run.state());
            assertTrue(session.activeRun().isEmpty());
            assertEquals(0, executions.get());
            assertEquals(view.runId(), run.runId());
            assertEquals(0L, view.batchVersion());
            assertEquals(1, view.approvals().size());
            ApprovalView approval = view.approvals().getFirst();
            assertEquals(ApprovalStatus.PENDING, approval.status());
            assertNull(approval.resolution());
            assertEquals("refund_order", approval.request().toolName());
            assertEquals(NOW, approval.request().createdAt());
            assertEquals(NOW.plus(Duration.ofHours(1)), approval.request().expiresAt());
            assertTrue(events(run).stream().anyMatch(AgentEvent.ApprovalRequested.class::isInstance));
            assertTrue(events(run).stream().anyMatch(AgentEvent.RunSuspended.class::isInstance));

            ApprovalRequest request = approval.request();
            JaException expired = assertThrows(
                    JaException.class,
                    () -> session.resume(
                            new ApprovalSubmission(
                                    request.approvalId(),
                                    view.expectedSessionVersion(),
                                    ApprovalDecision.EXPIRED,
                                    "not allowed"),
                            "alice"));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, expired.errorCode());
            JaException blank = assertThrows(
                    JaException.class,
                    () -> session.resume(
                            new ApprovalSubmission(
                                    request.approvalId(),
                                    view.expectedSessionVersion(),
                                    ApprovalDecision.APPROVE,
                                    "ok"),
                            " "));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, blank.errorCode());
            assertTrue(session.pendingApprovals().isPresent());
            assertEquals(0, executions.get());

            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            request.approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "looks good"),
                    "alice");
            assertEquals(run.runId(), resumed.runId());
            AgentResult result = AgentTestSupport.await(resumed);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(1, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertFalse(toolResults.getFirst().isError());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
            assertTrue(events(run).stream().anyMatch(event ->
                    event instanceof AgentEvent.ApprovalResolved resolved
                            && resolved.approval().status() == ApprovalStatus.APPROVED
                            && resolved.batchVersion() == 1L));
            assertTrue(events(run).stream().anyMatch(AgentEvent.RunResumed.class::isInstance));
        }
    }

    /** Builds a continuation carrying the supplied structured-output contract metadata. */
    private static RunContinuation continuation(String contractId, String contractFingerprint) {
        return new RunContinuation(
                "run-contract",
                null,
                "first-entry",
                1,
                Usage.ZERO,
                Duration.ZERO,
                ApprovalRecovery.computeRouteFingerprint(ModelRef.mock("test-model")),
                ThinkingLevel.OFF,
                contractId,
                contractFingerprint,
                0,
                0,
                List.of(),
                List.of());
    }

    /** Returns the replayable event history of one run. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream()
                .map(SequencedEvent::event)
                .toList();
    }

    /** Waits deterministically for a pending approval view to appear. */
    private static ApprovalBatchView awaitPending(AgentSession session) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Optional<ApprovalBatchView> pending = session.pendingApprovals();
            if (pending.isPresent()) {
                return pending.get();
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                fail("Interrupted while awaiting pending approval");
            }
        }
        fail("Timed out waiting for pending approval");
        return null;
    }


    /** Waits deterministically for the run to reach the expected waiting state. */
    private static void awaitWaiting(AgentRun run) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (run.state() == RunState.WAITING_APPROVAL) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                fail("Interrupted while awaiting WAITING_APPROVAL");
            }
        }
        fail("Timed out waiting for WAITING_APPROVAL, state=" + run.state());
    }

    /** Returns a permissive object schema accepting arbitrary arguments. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
    }

    /** Minimal record used to construct a registered structured-output contract. */
    record Sample(String value) {
    }
}
