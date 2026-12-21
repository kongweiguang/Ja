/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.store;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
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

/**
 * Deterministic store test fixtures shared across JSONL recovery and concurrency tests.
 *
 * @author kongweiguang
 */
final class StoreTestFixtures {
    /** Fixed base instant used for deterministic entry and approval timestamps. */
    static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    /** Prevents instantiation of this fixture holder. */
    private StoreTestFixtures() {
    }

    /** Builds one user message with a single text block. */
    static UserMessage textMessage(String text, Instant timestamp) {
        return new UserMessage(List.of(TextContent.of(text)), timestamp);
    }

    /** Builds one canonical session message entry. */
    static SessionEntry messageEntry(
            String id, SessionKey key, String parentId, long revision, String text, Instant createdAt) {
        return SessionEntry.message(
                id, key.sessionId(), parentId, revision, textMessage(text, createdAt), createdAt);
    }

    /** Builds one frozen batch with deterministic approval requests and calls. */
    static SuspendedToolBatch suspendedBatch(
            SessionKey key,
            String batchId,
            String assistantEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            String runId,
            int approvalCount,
            Instant expiresAt) {
        return suspendedBatch(
                key,
                batchId,
                assistantEntryId,
                expectedSessionVersion,
                expectedTipEntryId,
                runId,
                approvalCount,
                expiresAt,
                new RunContinuation(
                        runId,
                        "op-" + runId,
                        "first-" + runId,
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
                        List.of()));
    }

    /** Builds one frozen batch with a caller-supplied continuation checkpoint. */
    static SuspendedToolBatch suspendedBatch(
            SessionKey key,
            String batchId,
            String assistantEntryId,
            long expectedSessionVersion,
            String expectedTipEntryId,
            String runId,
            int approvalCount,
            Instant expiresAt,
            RunContinuation continuation) {
        List<ApprovalRequest> approvals = new ArrayList<>();
        List<FrozenToolCall> calls = new ArrayList<>();
        for (int index = 0; index < approvalCount; index++) {
            String approvalId = approvalId(batchId, index);
            String callId = "call-" + batchId + "-" + (index + 1);
            JsonObject arguments = JsonObject.builder().put("orderId", "O-" + (index + 1)).build();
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
                    "requires approval",
                    expectedSessionVersion,
                    expectedTipEntryId,
                    T0,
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
                T0);
    }

    /** Builds one deterministic approval identity for a batch and zero-based index. */
    static String approvalId(String batchId, int index) {
        return batchId + "-approval-" + (index + 1);
    }

    /** Builds one stored attachment with computed digest and metadata. */
    static StoredAttachment attachment(
            String id, MediaModality modality, String mimeType, String fileName, byte[] content) {
        return new StoredAttachment(
                new AttachmentRef(
                        id, modality, mimeType, fileName, content.length, sha256Hex(content)),
                content);
    }

    /** Builds a deterministic text attachment/content pair with a computed digest. */
    static StoredAttachment textAttachment(String id, String text) {
        return attachment(
                id,
                MediaModality.TEXT_DOCUMENT,
                "text/plain",
                id + ".txt",
                text.getBytes(StandardCharsets.UTF_8));
    }

    /** Computes a lowercase hexadecimal SHA-256 digest accepted by the attachment domain. */
    static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    /** Resolves approval submission decision constants for compact test imports. */
    static ApprovalDecision approve() {
        return ApprovalDecision.APPROVE;
    }
}
