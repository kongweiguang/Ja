/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Deterministic approval, attachment, and run fixtures shared by JDBC adapter tests.
 *
 * @author kongweiguang
 */
final class JdbcApprovalTestFixtures {
    static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private JdbcApprovalTestFixtures() {
    }

    /** Computes a lowercase SHA-256 digest accepted by {@code AttachmentRef}. */
    static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    /** Builds one stored attachment with computed size and digest. */
    static StoredAttachment attachment(
            String id, byte[] content, MediaModality modality, String mimeType, String fileName) {
        return new StoredAttachment(
                new AttachmentRef(
                        id, modality, mimeType, fileName, content.length, sha256Hex(content)),
                content);
    }

    /** Builds one stored PNG image attachment. */
    static StoredAttachment imageAttachment(String id, byte[] content) {
        return attachment(id, content, MediaModality.IMAGE, "image/png", null);
    }

    /** Builds one stored PDF attachment. */
    static StoredAttachment pdfAttachment(String id, byte[] content, String fileName) {
        return attachment(id, content, MediaModality.PDF, "application/pdf", fileName);
    }

    /** Builds one message session entry with a fixed timestamp and revision. */
    static SessionEntry messageEntry(
            String id,
            SessionKey key,
            String parentId,
            long revision,
            String text,
            Instant createdAt) {
        return SessionEntry.message(
                id,
                key.sessionId(),
                parentId,
                revision,
                new UserMessage(List.of(TextContent.of(text)), createdAt),
                createdAt);
    }

    /** Builds one canonical tool-result message entry correlated to a frozen tool call. */
    static SessionEntry toolResultEntry(
            String id,
            SessionKey key,
            String parentId,
            long revision,
            String toolCallId,
            String toolName,
            boolean isError,
            Instant createdAt) {
        return SessionEntry.message(
                id,
                key.sessionId(),
                parentId,
                revision,
                new ToolResultMessage(
                        toolCallId,
                        toolName,
                        List.of(TextContent.of((isError ? "error:" : "result:") + id)),
                        isError,
                        createdAt,
                        Duration.ZERO),
                createdAt);
    }

    /** Builds one frozen approval batch with deterministic requests, calls, and continuation. */
    static SuspendedToolBatch suspendedBatch(
            SessionKey key,
            String batchId,
            String assistantEntryId,
            String runId,
            String firstEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            int approvalCount,
            Instant createdAt,
            Instant expiresAt) {
        return suspendedBatch(
                key,
                batchId,
                assistantEntryId,
                runId,
                firstEntryId,
                expectedSessionVersion,
                expectedTipEntryId,
                approvalCount,
                createdAt,
                expiresAt,
                "requires approval");
    }

    /** Builds one frozen approval batch with caller-supplied projection reason. */
    static SuspendedToolBatch suspendedBatch(
            SessionKey key,
            String batchId,
            String assistantEntryId,
            String runId,
            String firstEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            int approvalCount,
            Instant createdAt,
            Instant expiresAt,
            String reason) {
        List<ApprovalRequest> approvals = new ArrayList<>();
        List<FrozenToolCall> calls = new ArrayList<>();
        for (int index = 0; index < approvalCount; index++) {
            String approvalId = batchId + "-approval-" + (index + 1);
            String callId = "call-" + batchId + "-" + index;
            JsonObject arguments = JsonObject.builder()
                    .put("orderId", "O-" + (index + 1))
                    .build();
            approvals.add(new ApprovalRequest(
                    approvalId,
                    batchId,
                    key,
                    runId,
                    0,
                    index,
                    callId,
                    "refund_order",
                    arguments,
                    reason,
                    expectedSessionVersion,
                    expectedTipEntryId,
                    createdAt,
                    expiresAt));
            calls.add(new FrozenToolCall(
                    index,
                    ToolCall.of(callId, "refund_order", arguments),
                    arguments,
                    FrozenCallDisposition.REQUIRE_APPROVAL,
                    approvalId,
                    null,
                    "tool-fp",
                    "tool-rev"));
        }
        RunContinuation continuation = new RunContinuation(
                runId,
                "op-" + runId,
                firstEntryId,
                1,
                Usage.ZERO,
                Duration.ZERO,
                "route-fp",
                ThinkingLevel.OFF,
                null,
                null,
                0,
                0,
                List.of(),
                List.of());
        return new SuspendedToolBatch(
                batchId,
                key,
                assistantEntryId,
                expectedSessionVersion,
                expectedTipEntryId,
                "policy-v1",
                continuation,
                calls,
                approvals,
                createdAt);
    }

    /** Creates a session, appends one user entry, and suspends a batch in one helper call. */
    static Suspension suspend(
            JdbcSessionStore store,
            SessionKey key,
            String batchId,
            String runId,
            int approvalCount,
            Instant expiresAt) {
        store.createSession(key, "session-" + key.sessionId(), Map.of());
        String userEntryId = "user-" + key.sessionId() + "-" + batchId;
        SessionEntry userEntry = messageEntry(userEntryId, key, null, 1, "hello", T0);
        store.appendEntries(key, 0L, null, List.of(userEntry));
        String assistantId = "assistant-" + key.sessionId() + "-" + batchId;
        SessionEntry assistantEntry =
                messageEntry(assistantId, key, userEntryId, 2, "assistant", T0);
        SuspendedToolBatch batch = suspendedBatch(
                key,
                batchId,
                assistantId,
                runId,
                userEntryId,
                2L,
                assistantId,
                approvalCount,
                T0,
                expiresAt);
        SessionSnapshot snapshot =
                store.suspendBatch(key, 1L, userEntryId, assistantEntry, batch);
        return new Suspension(key, userEntry, assistantEntry, batch, snapshot);
    }

    /** Builds deterministic non-trivial binary content for large attachment tests. */
    static byte[] bytes(int length, int seed) {
        byte[] content = new byte[length];
        for (int index = 0; index < length; index++) {
            content[index] = (byte) ((index * 31 + seed) & 0xff);
        }
        return content;
    }

    /** Builds deterministic ASCII text of the requested length for large JSON tests. */
    static String text(int length, char value) {
        return String.valueOf(value).repeat(length);
    }

    /** Builds a UTF-8 byte array from text for simple seeded attachments. */
    static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** Immutable suspended-session fixture shared by JDBC approval tests. */
    record Suspension(
            SessionKey key,
            SessionEntry userEntry,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            SessionSnapshot snapshot) {
    }
}
