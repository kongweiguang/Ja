/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Domain contract tests for the HITL approval package, including projection secrecy, immutable
 * snapshots, millisecond timestamps, and frozen-batch invariants.
 *
 * @author kongweiguang
 */
class ApprovalDomainTest {
    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00.123456789Z");
    private static final Instant EXPIRES = Instant.parse("2026-01-02T00:00:00.987654321Z");
    private static final SessionKey SESSION = SessionKey.of("session-1");

    /** Verifies status terminal semantics, decision mapping, and stable enum ordering. */
    @Test
    void approvalStatusTerminalAndDecisionMapping() {
        assertFalse(ApprovalStatus.PENDING.isTerminal());
        assertTrue(ApprovalStatus.APPROVED.isTerminal());
        assertTrue(ApprovalStatus.DENIED.isTerminal());
        assertTrue(ApprovalStatus.EXPIRED.isTerminal());
        assertTrue(ApprovalStatus.CANCELLED.isTerminal());
        assertEquals(ApprovalStatus.APPROVED, ApprovalStatus.fromDecision(ApprovalDecision.APPROVE));
        assertEquals(ApprovalStatus.DENIED, ApprovalStatus.fromDecision(ApprovalDecision.DENY));
        assertEquals(ApprovalStatus.EXPIRED, ApprovalStatus.fromDecision(ApprovalDecision.EXPIRED));
        assertThrows(NullPointerException.class, () -> ApprovalStatus.fromDecision(null));
        assertEquals(
                List.of(ApprovalDecision.APPROVE, ApprovalDecision.DENY, ApprovalDecision.EXPIRED),
                List.of(ApprovalDecision.values()));
        assertEquals(
                List.of(
                        ApprovalBatchStatus.WAITING,
                        ApprovalBatchStatus.READY,
                        ApprovalBatchStatus.EXECUTING,
                        ApprovalBatchStatus.COMPLETED,
                        ApprovalBatchStatus.CANCELLED,
                        ApprovalBatchStatus.OUTCOME_UNKNOWN),
                List.of(ApprovalBatchStatus.values()));
    }

    /** Verifies request identity, counter, expiry, and millisecond normalization invariants. */
    @Test
    void approvalRequestValidatesAndTruncates() {
        ApprovalRequest request = request("approval-1", "batch-1", SESSION, 1, 0, 13, CREATED, EXPIRES);

        assertEquals(Instant.parse("2026-01-01T00:00:00.123Z"), request.createdAt());
        assertEquals(Instant.parse("2026-01-02T00:00:00.987Z"), request.expiresAt());
        assertThrows(
                IllegalArgumentException.class,
                () -> request(" ", "batch-1", SESSION, 0, 0, 0, CREATED, EXPIRES));
        assertThrows(
                IllegalArgumentException.class,
                () -> request("a".repeat(129), "batch-1", SESSION, 0, 0, 0, CREATED, EXPIRES));
        assertThrows(
                IllegalArgumentException.class,
                () -> request("approval-1", " ", SESSION, 0, 0, 0, CREATED, EXPIRES));
        assertThrows(
                NullPointerException.class,
                () -> request("approval-1", "batch-1", null, 0, 0, 0, CREATED, EXPIRES));
        assertThrows(
                IllegalArgumentException.class,
                () -> request("approval-1", "batch-1", SESSION, -1, 0, 0, CREATED, EXPIRES));
        assertThrows(
                IllegalArgumentException.class,
                () -> request("approval-1", "batch-1", SESSION, 0, -1, 0, CREATED, EXPIRES));
        assertThrows(
                IllegalArgumentException.class,
                () -> request("approval-1", "batch-1", SESSION, 0, 0, -1, CREATED, EXPIRES));
        assertThrows(
                IllegalArgumentException.class,
                () -> request(
                        "approval-1", "batch-1", SESSION, 0, 0, 0, CREATED, CREATED.minusNanos(1)));
        assertThrows(
                NullPointerException.class,
                () -> request("approval-1", "batch-1", SESSION, 0, 0, 0, null, EXPIRES));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalRequest(
                        "approval-1",
                        "batch-1",
                        SESSION,
                        "run-1",
                        0,
                        0,
                        "call-1",
                        "refund_order",
                        null,
                        "requires approval",
                        0,
                        "tip-1",
                        CREATED,
                        EXPIRES));
    }

    /** Verifies submission normalization and rejection of human-supplied expiration decisions. */
    @Test
    void approvalSubmissionNormalizesReasonAndRejectsHumanExpiry() {
        ApprovalSubmission approved = new ApprovalSubmission("approval-1", 13, ApprovalDecision.APPROVE, null);
        ApprovalSubmission denied =
                new ApprovalSubmission("approval-1", 13, ApprovalDecision.DENY, "   ");

        assertEquals("", approved.reason());
        assertEquals("", denied.reason());
        assertEquals("safe reason", new ApprovalSubmission(
                        "approval-1", 13, ApprovalDecision.APPROVE, "safe reason")
                .reason());
        assertDoesNotThrow(approved::validateUserDecision);
        assertDoesNotThrow(denied::validateUserDecision);
        ApprovalSubmission expired =
                new ApprovalSubmission("approval-1", 13, ApprovalDecision.EXPIRED, "timeout");
        JaException error = assertThrows(JaException.class, expired::validateUserDecision);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalSubmission(" ", 13, ApprovalDecision.APPROVE, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalSubmission("approval-1", -1, ApprovalDecision.APPROVE, null));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalSubmission("approval-1", 0, null, null));
    }

    /** Verifies resolution precision and view status/resolution consistency rules. */
    @Test
    void approvalResolutionAndViewInvariants() {
        Instant decidedAt = Instant.parse("2026-01-01T01:02:03.999123456Z");
        ApprovalResolution approved = new ApprovalResolution(
                "approval-1", ApprovalDecision.APPROVE, "user-1", null, decidedAt);
        ApprovalResolution denied = new ApprovalResolution(
                "approval-1", ApprovalDecision.DENY, "user-1", "no", decidedAt);
        ApprovalResolution otherId = new ApprovalResolution(
                "approval-2", ApprovalDecision.APPROVE, "user-1", null, decidedAt);
        ApprovalRequest request = request("approval-1", "batch-1", SESSION, 0, 0, 1, CREATED, EXPIRES);

        assertEquals("", approved.reason());
        assertEquals(Instant.parse("2026-01-01T01:02:03.999Z"), approved.decidedAt());
        ApprovalView pending = new ApprovalView(request, ApprovalStatus.PENDING, null);
        ApprovalView cancelled = new ApprovalView(request, ApprovalStatus.CANCELLED, null);
        ApprovalView terminal = new ApprovalView(request, ApprovalStatus.APPROVED, approved);
        assertNull(pending.resolution());
        assertNull(cancelled.resolution());
        assertSame(approved, terminal.resolution());
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalView(request, ApprovalStatus.APPROVED, null));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalView(request, ApprovalStatus.DENIED, null));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalView(request, ApprovalStatus.EXPIRED, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalView(request, ApprovalStatus.APPROVED, denied));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalView(request, ApprovalStatus.APPROVED, otherId));
    }

    /** Verifies batch view defensive copying, version validation, and millisecond server time. */
    @Test
    void approvalBatchViewCopiesApprovalsAndTruncatesTime() {
        ApprovalRequest request = request("approval-1", "batch-1", SESSION, 0, 0, 1, CREATED, EXPIRES);
        ApprovalResolution resolution = new ApprovalResolution(
                "approval-1", ApprovalDecision.APPROVE, "user-1", "ok", CREATED);
        ApprovalView approval = new ApprovalView(request, ApprovalStatus.APPROVED, resolution);
        List<ApprovalView> mutable = new ArrayList<>();
        mutable.add(approval);
        Instant serverTime = Instant.parse("2026-01-01T02:00:00.777999999Z");

        ApprovalBatchView batch = new ApprovalBatchView("batch-1", "run-1", 2, 13, mutable, serverTime);
        mutable.clear();

        assertEquals(1, batch.approvals().size());
        assertEquals(approval, batch.approvals().get(0));
        assertThrows(UnsupportedOperationException.class, () -> batch.approvals().clear());
        assertEquals(Instant.parse("2026-01-01T02:00:00.777Z"), batch.serverTime());
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalBatchView("batch-1", "run-1", -1, 13, List.of(), serverTime));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalBatchView("batch-1", "run-1", 0, -1, List.of(), serverTime));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalBatchView("batch-1", "run-1", 0, 0, null, serverTime));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalBatchView("batch-1", "run-1", 0, 0, List.of(), null));
    }

    /** Verifies strict projection redacts sensitive keys and hides all unknown values. */
    @Test
    void defaultProjectorRedactsSensitiveAndHidesUnknownValues() {
        DefaultApprovalArgumentProjector projector = DefaultApprovalArgumentProjector.strictDefault();
        AgentTool tool = tool("refund_order");
        JsonObject arguments = JsonObject.builder()
                .put("orderId", "O-12345")
                .put("token", "sk-live-secret")
                .put("api_key", "raw-api-key")
                .put("authorizationHeader", "Bearer abc")
                .put("password", "pw")
                .put("max_tokens", 128)
                .put("payload", JsonObject.builder().put("password", "hidden").build())
                .put("items", JsonArray.of(JsonString.of("a"), JsonString.of("b")))
                .build();

        JsonObject projected = projector.project(context(), tool, arguments);

        assertEquals("[redacted]", projected.getString("token"));
        assertEquals("[redacted]", projected.getString("api_key"));
        assertEquals("[redacted]", projected.getString("authorizationHeader"));
        assertEquals("[redacted]", projected.getString("password"));
        JsonObject orderId = projected.getObject("orderId");
        assertNotNull(orderId);
        assertEquals("string", orderId.getString("type"));
        assertEquals(7, orderId.getInt("length"));
        JsonObject maxTokens = projected.getObject("max_tokens");
        assertEquals("number", maxTokens.getString("type"));
        assertEquals(3, maxTokens.getInt("length"));
        JsonObject payload = projected.getObject("payload");
        assertEquals("object", payload.getString("type"));
        assertEquals(1, payload.getInt("length"));
        JsonObject items = projected.getObject("items");
        assertEquals("array", items.getString("type"));
        assertEquals(2, items.getInt("length"));
        assertTrue(projected.get("orderId") instanceof JsonObject);
        assertFalse(projected.toString().contains("O-12345"));
        assertFalse(projected.toString().contains("sk-live-secret"));
        assertFalse(projected.toString().contains("hidden"));
    }

    /** Verifies allowlisted strings are sanitized and truncated while sensitive keys stay redacted. */
    @Test
    void defaultProjectorSanitizesAndTruncatesAllowlistedStrings() {
        DefaultApprovalArgumentProjector projector = new DefaultApprovalArgumentProjector(
                Map.of("refund_order", Set.of("reason", "amount", "metadata", "token")));
        String rawReason = "Bearer sk-abc123secret " + "x".repeat(300);
        JsonObject arguments = JsonObject.builder()
                .put("reason", rawReason)
                .put("amount", 42)
                .put("metadata", JsonObject.builder().put("k", "v").build())
                .put("token", "sk-allowlisted-secret")
                .build();

        JsonObject projected = projector.project(context(), tool("refund_order"), arguments);

        String reason = projected.getString("reason");
        assertEquals(DefaultApprovalArgumentProjector.MAX_ALLOWLISTED_STRING_LENGTH, reason.length());
        assertTrue(reason.contains("[redacted]"));
        assertFalse(reason.contains("sk-abc123secret"));
        assertEquals("[redacted]", projected.getString("token"));
        JsonNumber amount = assertInstanceOf(JsonNumber.class, projected.get("amount"));
        assertEquals(42, amount.intValueExact());
        JsonObject metadata = projected.getObject("metadata");
        assertEquals("object", metadata.getString("type"));
        assertEquals(1, metadata.getInt("length"));

        DefaultApprovalArgumentProjector wildcard = DefaultApprovalArgumentProjector.withAllowedFields(
                Map.of("*", Set.of("path")));
        JsonObject wildcardProjected = wildcard.project(
                context(),
                tool("read_file"),
                JsonObject.builder().put("path", "/tmp/safe").put("secret", "hidden").build());
        assertEquals("/tmp/safe", wildcardProjected.getString("path"));
        assertEquals("[redacted]", wildcardProjected.getString("secret"));
    }

    /** Verifies policy defaults and positive timeout, projector, and revision validation. */
    @Test
    void approvalPolicyDefaultsAndValidation() {
        ApprovalPolicy defaults = ApprovalPolicy.defaults();

        assertEquals(Duration.ofHours(24), defaults.timeout());
        assertSame(DefaultApprovalArgumentProjector.strictDefault(), defaults.argumentProjector());
        assertEquals("v1", defaults.policyRevision());
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalPolicy(
                        Duration.ZERO, DefaultApprovalArgumentProjector.strictDefault(), "v1"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalPolicy(
                        Duration.ofSeconds(-1), DefaultApprovalArgumentProjector.strictDefault(), "v1"));
        assertThrows(
                NullPointerException.class,
                () -> new ApprovalPolicy(Duration.ofHours(1), null, "v1"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ApprovalPolicy(
                        Duration.ofHours(1), DefaultApprovalArgumentProjector.strictDefault(), " "));
    }

    /** Verifies frozen call disposition-specific identity and immediate-result invariants. */
    @Test
    void frozenToolCallEnforcesDispositionInvariants() {
        ToolCall original = ToolCall.of("call-1", "refund_order", JsonObject.builder().build());
        JsonObject effective = JsonObject.builder().put("orderId", "O-1").build();

        FrozenToolCall allowed = new FrozenToolCall(
                0, original, effective, FrozenCallDisposition.ALLOW, null, null, "fp-1", "rev-1");
        FrozenToolCall approval = new FrozenToolCall(
                1, original, effective, FrozenCallDisposition.REQUIRE_APPROVAL, "approval-1", null, "fp", "rev");
        FrozenToolCall immediate = new FrozenToolCall(
                2,
                original,
                effective,
                FrozenCallDisposition.IMMEDIATE_ERROR,
                null,
                ToolResult.error("invalid arguments"),
                "fp",
                "rev");

        assertEquals(0, allowed.callIndex());
        assertEquals("approval-1", approval.approvalId());
        assertTrue(immediate.immediateResult().isError());
        assertThrows(
                IllegalArgumentException.class,
                () -> new FrozenToolCall(
                        -1, original, effective, FrozenCallDisposition.ALLOW, null, null, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new FrozenToolCall(
                        0, null, effective, FrozenCallDisposition.ALLOW, null, null, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new FrozenToolCall(
                        0, original, null, FrozenCallDisposition.ALLOW, null, null, null, null));
        assertThrows(
                NullPointerException.class,
                () -> new FrozenToolCall(0, original, effective, null, null, null, null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new FrozenToolCall(
                        0,
                        original,
                        effective,
                        FrozenCallDisposition.REQUIRE_APPROVAL,
                        " ",
                        null,
                        null,
                        null));
        assertThrows(
                NullPointerException.class,
                () -> new FrozenToolCall(
                        0,
                        original,
                        effective,
                        FrozenCallDisposition.IMMEDIATE_ERROR,
                        null,
                        null,
                        null,
                        null));
    }

    /** Verifies continuation queue snapshots and bounded counters/timing fields. */
    @Test
    void runContinuationCopiesQueuesAndValidatesBounds() {
        UserMessage steeringMessage = UserMessage.text("steer");
        UserMessage followUpMessage = UserMessage.text("follow");
        List<UserMessage> steering = new ArrayList<>(List.of(steeringMessage));
        List<UserMessage> followUps = new ArrayList<>(List.of(followUpMessage));

        RunContinuation continuation = new RunContinuation(
                "run-1",
                "op-1",
                "entry-1",
                2,
                Usage.ZERO,
                Duration.ofSeconds(3),
                "route-fp",
                ThinkingLevel.MEDIUM,
                null,
                null,
                1,
                0,
                steering,
                followUps);
        steering.clear();
        followUps.clear();

        assertEquals(List.of(steeringMessage), continuation.pendingSteering());
        assertEquals(List.of(followUpMessage), continuation.pendingFollowUps());
        assertThrows(UnsupportedOperationException.class, () -> continuation.pendingSteering().clear());
        assertThrows(UnsupportedOperationException.class, () -> continuation.pendingFollowUps().clear());
        assertNull(continuation.outputContractId());
        assertNull(continuation.outputContractFingerprint());
        assertThrows(
                IllegalArgumentException.class,
                () -> continuation(
                        "run-1", -1, Usage.ZERO, Duration.ZERO, "route", ThinkingLevel.OFF, 0, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> continuation(
                        "run-1", 0, Usage.ZERO, Duration.ZERO, "route", ThinkingLevel.OFF, -1, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> continuation(
                        "run-1", 0, Usage.ZERO, Duration.ZERO, "route", ThinkingLevel.OFF, 0, -1));
        assertThrows(
                IllegalArgumentException.class,
                () -> continuation(
                        "run-1", 0, Usage.ZERO, Duration.ofSeconds(-1), "route", ThinkingLevel.OFF, 0, 0));
        assertThrows(
                NullPointerException.class,
                () -> continuation(
                        null, 0, Usage.ZERO, Duration.ZERO, "route", ThinkingLevel.OFF, 0, 0));
        assertThrows(
                NullPointerException.class,
                () -> continuation(
                        "run-1", 0, null, Duration.ZERO, "route", ThinkingLevel.OFF, 0, 0));
        assertThrows(
                NullPointerException.class,
                () -> continuation(
                        "run-1", 0, Usage.ZERO, null, "route", ThinkingLevel.OFF, 0, 0));
        assertThrows(
                NullPointerException.class,
                () -> continuation(
                        "run-1", 0, Usage.ZERO, Duration.ZERO, null, ThinkingLevel.OFF, 0, 0));
        assertThrows(
                NullPointerException.class,
                () -> continuation(
                        "run-1", 0, Usage.ZERO, Duration.ZERO, "route", null, 0, 0));
        assertThrows(
                NullPointerException.class,
                () -> new RunContinuation(
                        "run-1", null, "entry-1", 0, Usage.ZERO, Duration.ZERO, "route",
                        ThinkingLevel.OFF, null, null, 0, 0, null, List.of()));
        List<UserMessage> nullElement = new ArrayList<>();
        nullElement.add(null);
        assertThrows(
                NullPointerException.class,
                () -> new RunContinuation(
                        "run-1", null, "entry-1", 0, Usage.ZERO, Duration.ZERO, "route",
                        ThinkingLevel.OFF, null, null, 0, 0, List.of(), nullElement));
    }

    /** Verifies suspended batch ownership checks, non-empty approvals, and defensive list copies. */
    @Test
    void suspendedToolBatchEnforcesOwnershipAndCopiesLists() {
        FrozenToolCall frozen = new FrozenToolCall(
                0,
                ToolCall.of("call-1", "refund_order", JsonObject.builder().build()),
                JsonObject.builder().put("orderId", "O-1").build(),
                FrozenCallDisposition.REQUIRE_APPROVAL,
                "approval-1",
                null,
                "fp",
                "rev");
        ApprovalRequest approval = request("approval-1", "batch-1", SESSION, 0, 0, 13, CREATED, EXPIRES);
        List<FrozenToolCall> calls = new ArrayList<>(List.of(frozen));
        List<ApprovalRequest> approvals = new ArrayList<>(List.of(approval));
        Instant createdAt = Instant.parse("2026-01-01T03:04:05.900111222Z");
        RunContinuation continuation = new RunContinuation(
                "run-1", "op-1", "entry-1", 1, Usage.ZERO, Duration.ofSeconds(2), "route",
                ThinkingLevel.OFF, null, null, 0, 0, List.of(), List.of());

        SuspendedToolBatch batch = new SuspendedToolBatch(
                "batch-1",
                SESSION,
                "assistant-1",
                13,
                "assistant-1",
                "v1",
                continuation,
                calls,
                approvals,
                createdAt);
        calls.clear();
        approvals.clear();

        assertEquals(1, batch.calls().size());
        assertEquals(1, batch.approvals().size());
        assertThrows(UnsupportedOperationException.class, () -> batch.calls().clear());
        assertThrows(UnsupportedOperationException.class, () -> batch.approvals().clear());
        assertEquals(Instant.parse("2026-01-01T03:04:05.900Z"), batch.createdAt());

        assertThrows(
                IllegalArgumentException.class,
                () -> batch("batch-1", SESSION, List.of(frozen), List.of(), createdAt));
        ApprovalRequest wrongBatch = request("approval-2", "batch-2", SESSION, 0, 0, 13, CREATED, EXPIRES);
        assertThrows(
                IllegalArgumentException.class,
                () -> batch("batch-1", SESSION, List.of(frozen), List.of(wrongBatch), createdAt));
        ApprovalRequest wrongSession =
                request("approval-2", "batch-1", SessionKey.of("session-2"), 0, 0, 13, CREATED, EXPIRES);
        assertThrows(
                IllegalArgumentException.class,
                () -> batch("batch-1", SESSION, List.of(frozen), List.of(wrongSession), createdAt));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SuspendedToolBatch(
                        "batch-1", SESSION, "assistant-1", -1, "assistant-1", "v1", continuation,
                        List.of(frozen), List.of(approval), createdAt));
        assertThrows(
                NullPointerException.class,
                () -> new SuspendedToolBatch(
                        "batch-1", SESSION, "assistant-1", 13, "assistant-1", "v1", null,
                        List.of(frozen), List.of(approval), createdAt));
        assertThrows(
                NullPointerException.class,
                () -> new SuspendedToolBatch(
                        "batch-1", SESSION, "assistant-1", 13, "assistant-1", "v1", continuation,
                        List.of(frozen), List.of(approval), null));
    }

    /** Creates a valid request with a fixed run, tool, summary, and reason. */
    private static ApprovalRequest request(
            String approvalId,
            String batchId,
            SessionKey sessionKey,
            int turnIndex,
            int callIndex,
            long expectedSessionVersion,
            Instant createdAt,
            Instant expiresAt) {
        return new ApprovalRequest(
                approvalId,
                batchId,
                sessionKey,
                "run-1",
                turnIndex,
                callIndex,
                "call-1",
                "refund_order",
                JsonObject.builder().put("orderId", "O-1").build(),
                "requires approval",
                expectedSessionVersion,
                "tip-1",
                createdAt,
                expiresAt);
    }

    /** Creates a continuation with fixed optional contract and queue fields for validation tests. */
    private static RunContinuation continuation(
            String runId,
            int turnIndex,
            Usage usage,
            Duration activeDuration,
            String routeFingerprint,
            ThinkingLevel thinkingLevel,
            int correctionAttempts,
            int subRunDepth) {
        return new RunContinuation(
                runId,
                "op-1",
                "entry-1",
                turnIndex,
                usage,
                activeDuration,
                routeFingerprint,
                thinkingLevel,
                null,
                null,
                correctionAttempts,
                subRunDepth,
                List.of(),
                List.of());
    }

    /** Creates a suspended batch with a valid continuation for invariant tests. */
    private static SuspendedToolBatch batch(
            String batchId,
            SessionKey sessionKey,
            List<FrozenToolCall> calls,
            List<ApprovalRequest> approvals,
            Instant createdAt) {
        RunContinuation continuation = new RunContinuation(
                "run-1", "op-1", "entry-1", 1, Usage.ZERO, Duration.ofSeconds(2), "route",
                ThinkingLevel.OFF, null, null, 0, 0, List.of(), List.of());
        return new SuspendedToolBatch(
                batchId,
                sessionKey,
                "assistant-1",
                13,
                "assistant-1",
                "v1",
                continuation,
                calls,
                approvals,
                createdAt);
    }

    /** Creates explicit call context for projector tests. */
    private static ToolCallContext context() {
        return new ToolCallContext("session-1", "run-1", "turn-1", "call-1", "refund_order");
    }

    /** Creates a minimal immutable tool for projector tests. */
    private static AgentTool tool(String name) {
        return Tools.define(
                name,
                "test tool",
                JsonObject.builder().put("type", "object").build(),
                (context, arguments, cancellation, updates) -> CompletableFuture.completedFuture(
                        ToolResult.text("unused")));
    }
}
