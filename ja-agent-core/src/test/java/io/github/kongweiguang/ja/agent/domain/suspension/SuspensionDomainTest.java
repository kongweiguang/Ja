/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Ja 1.0 suspension states, batch invariants, request/answer symmetry,
 * user submission guards, argument redaction, and overdue projections.
 *
 * @author kongweiguang
 */
class SuspensionDomainTest {
    private static final SessionKey SESSION_KEY = SessionKey.of("session-1");
    private static final RunKey RUN_KEY = RunKey.of(SESSION_KEY, "run-1");
    private static final RunKey CHILD_KEY = RunKey.of(SessionKey.of("child-1"), "child-run-1");
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /** Verifies SuspensionState transition matrix including READY -> CANCELLED and terminal guards. */
    @Test
    void verifiesSuspensionStateTransitions() {
        Set<SuspensionState> terminal = EnumSet.of(SuspensionState.CONSUMED, SuspensionState.CANCELLED);
        Map<SuspensionState, Set<SuspensionState>> expected = new EnumMap<>(SuspensionState.class);
        expected.put(
                SuspensionState.OPEN,
                EnumSet.of(SuspensionState.OPEN, SuspensionState.READY, SuspensionState.CANCELLED));
        expected.put(
                SuspensionState.READY,
                EnumSet.of(SuspensionState.READY, SuspensionState.CONSUMED, SuspensionState.CANCELLED));
        expected.put(SuspensionState.CONSUMED, EnumSet.of(SuspensionState.CONSUMED));
        expected.put(SuspensionState.CANCELLED, EnumSet.of(SuspensionState.CANCELLED));

        for (SuspensionState from : SuspensionState.values()) {
            assertEquals(terminal.contains(from), from.isTerminal());
            for (SuspensionState to : SuspensionState.values()) {
                boolean allowed = expected.get(from).contains(to);
                assertEquals(allowed, from.canTransitionTo(to), from + " -> " + to);
                if (!allowed) {
                    assertEquals(
                            JaErrorCode.INTERNAL_ERROR,
                            assertThrows(JaException.class, () -> from.transitionTo(to)).errorCode());
                }
            }
        }
    }

    /** Verifies ItemState allows leaving PENDING once and rejects transitions out of resolved states. */
    @Test
    void verifiesItemStateTransitions() {
        for (ItemState from : ItemState.values()) {
            assertEquals(from != ItemState.PENDING, from.isResolved());
            for (ItemState to : ItemState.values()) {
                boolean allowed = from == to || from == ItemState.PENDING;
                assertEquals(allowed, from.canTransitionTo(to), from + " -> " + to);
                if (!allowed) {
                    assertEquals(
                            JaErrorCode.INTERNAL_ERROR,
                            assertThrows(JaException.class, () -> from.transitionTo(to)).errorCode());
                }
            }
        }
    }

    /** Verifies request/answer kind symmetry across APPROVAL, USER_INPUT, and CHILD_WAIT. */
    @Test
    void enforcesRequestAnswerKindSymmetryAndBatchResolution() {
        ApprovalRequest approvalReq = new ApprovalRequest("call-1", "refund", JsonObject.empty(), "risk");
        InputRequest inputReq = new InputRequest("Confirm", "details", JsonObject.empty());
        ChildWaitRequest waitReq = new ChildWaitRequest(List.of(CHILD_KEY), true, NOW.plusSeconds(60L));

        ApprovalAnswer approvalAns = new ApprovalAnswer(true, "ok");
        InputSubmission inputAns = new InputSubmission(JsonObject.builder().put("ok", true).build());
        ChildWaitResult waitAns = new ChildWaitResult(
                List.of(new ChildOutcomeSummary(CHILD_KEY, RunState.COMPLETED, "done", null, null)),
                false);

        assertEquals(SuspensionKind.APPROVAL, approvalReq.kind());
        assertEquals(SuspensionKind.APPROVAL, approvalAns.kind());
        assertEquals(SuspensionKind.USER_INPUT, inputReq.kind());
        assertEquals(SuspensionKind.USER_INPUT, inputAns.kind());
        assertEquals(SuspensionKind.CHILD_WAIT, waitReq.kind());
        assertEquals(SuspensionKind.CHILD_WAIT, waitAns.kind());

        SuspensionItem item1 = new SuspensionItem(
                "item-1", 0, "b1:0", approvalReq, null, ItemState.ANSWERED, approvalAns, "u1", "op-1", NOW);
        SuspensionItem item2 = new SuspensionItem(
                "item-2", 1, null, inputReq, null, ItemState.PENDING, null, null, null, null);
        SuspensionItem item3 = new SuspensionItem(
                "item-3", 2, null, waitReq, null, ItemState.ANSWERED, waitAns, "sys", "op-3", NOW);

        assertEquals(SuspensionKind.APPROVAL, item1.kind());
        assertTrue(item1.isResolved());
        assertFalse(item2.isResolved());
        assertEquals(SuspensionKind.CHILD_WAIT, item3.kind());

        assertThrows(
                IllegalArgumentException.class,
                () -> new SuspensionItem(
                        "bad-1", 0, null, approvalReq, null, ItemState.ANSWERED, inputAns, "u1", "op", NOW));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SuspensionItem(
                        "bad-2", 0, null, inputReq, null, ItemState.ANSWERED, waitAns, "u1", "op", NOW));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SuspensionItem(
                        "bad-3", 0, null, waitReq, null, ItemState.ANSWERED, approvalAns, "u1", "op", NOW));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ChildWaitRequest(List.of(), true, null));

        SuspensionBatch openBatch = new SuspensionBatch(
                "b1", RUN_KEY, 0L, SuspensionState.OPEN, List.of(item1, item2), NOW, null);
        assertFalse(openBatch.allResolved());
        SuspensionBatch readyBatch = new SuspensionBatch(
                "b1", RUN_KEY, 1L, SuspensionState.READY, List.of(item1, item3), NOW, NOW);
        assertTrue(readyBatch.allResolved());
        assertThrows(
                IllegalArgumentException.class,
                () -> new SuspensionBatch("b1", RUN_KEY, 0L, SuspensionState.OPEN, List.of(), NOW, null));
    }

    /** Verifies external submission validation rejects system-only ChildWaitResult answers. */
    @Test
    void validateUserSubmissionRejectsChildWaitResult() {
        SuspensionSubmission approval = new SuspensionSubmission(
                "item-1", 0L, "op-1", "user-1", new ApprovalAnswer(true, "approved"));
        SuspensionSubmission input = new SuspensionSubmission(
                "item-2", 0L, "op-2", "user-1", new InputSubmission(JsonObject.empty()));
        SuspensionSubmission forgedChild = new SuspensionSubmission(
                "item-3", 0L, "op-3", "user-1", new ChildWaitResult(List.of(), false));

        assertDoesNotThrow(approval::validateUserSubmission);
        assertDoesNotThrow(input::validateUserSubmission);
        JaException rejected = assertThrows(JaException.class, forgedChild::validateUserSubmission);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, rejected.errorCode());
    }

    /** Verifies DefaultApprovalArgumentProjector redacts sensitive keys and fails closed otherwise. */
    @Test
    void argumentProjectorRedactsSecretsAndAllowsOnlyExplicitScalars() {
        ToolCallContext ctx = new ToolCallContext(
                SESSION_KEY, RUN_KEY, "call-1", "exec-1", 0, null, null);
        AgentTool tool = Tools.define(
                "deploy",
                "deploy",
                JsonObject.builder().put("type", "object").build(),
                ToolFlags.defaults(),
                (c, args, cancel, sink) -> CompletableFuture.completedFuture(ToolResult.text("ok")));
        JsonObject arguments = JsonObject.builder()
                .put("apiKey", "sk-secret-123456")
                .put("authorizationHeader", "Bearer super-secret")
                .put("service", "billing-" + "x".repeat(300))
                .put("max_tokens", 128)
                .put("payload", JsonObject.builder().put("nested", "secret").build())
                .put("tags", JsonArray.of())
                .build();

        JsonObject strict = DefaultApprovalArgumentProjector.strictDefault().project(ctx, tool, arguments);
        assertEquals(DefaultApprovalArgumentProjector.REDACTED, strict.getString("apiKey"));
        assertEquals(DefaultApprovalArgumentProjector.REDACTED, strict.getString("authorizationHeader"));
        assertEquals("string", strict.getObject("service").getString("type"));
        assertEquals("number", strict.getObject("max_tokens").getString("type"));
        assertEquals("object", strict.getObject("payload").getString("type"));
        assertEquals("array", strict.getObject("tags").getString("type"));

        DefaultApprovalArgumentProjector allowlisted = DefaultApprovalArgumentProjector.withAllowedFields(
                Map.of("*", List.of("apiKey", "service", "payload")));
        JsonObject projected = allowlisted.project(ctx, tool, arguments);
        // Sensitive keys are always redacted even when allowlisted.
        assertEquals(DefaultApprovalArgumentProjector.REDACTED, projected.getString("apiKey"));
        assertEquals(
                DefaultApprovalArgumentProjector.MAX_ALLOWLISTED_STRING_LENGTH,
                projected.getString("service").length());
        // Nested objects remain metadata-only even when allowlisted.
        assertEquals("object", projected.getObject("payload").getString("type"));
    }

    /** Verifies DueSuspension exposes itemId and rejects missing or blank ownership fields. */
    @Test
    void dueSuspensionValidatesOwnershipAndExposesItemId() {
        SuspensionItem pending = new SuspensionItem(
                "item-due-1",
                0,
                null,
                new ApprovalRequest("call-1", "delete", JsonObject.empty(), "confirm"),
                NOW,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
        DueSuspension due = new DueSuspension(RUN_KEY, "batch-1", pending);
        assertEquals("item-due-1", due.itemId());
        assertThrows(NullPointerException.class, () -> new DueSuspension(null, "batch-1", pending));
        assertThrows(JaException.class, () -> new DueSuspension(RUN_KEY, " ", pending));
        assertThrows(NullPointerException.class, () -> new DueSuspension(RUN_KEY, "batch-1", null));
    }
}
