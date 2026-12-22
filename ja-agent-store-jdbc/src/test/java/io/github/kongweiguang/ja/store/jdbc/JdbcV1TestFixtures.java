/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.domain.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.domain.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.domain.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.JournalEventDraft;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StartRunCommand;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Shared Ja 1.0 domain record builders reused by both H2 contract tests and external database ITs.
 *
 * @author kongweiguang
 */
final class JdbcV1TestFixtures {
    static final Instant BASE_TIME = Instant.parse("2026-12-01T00:00:00Z");

    private JdbcV1TestFixtures() {
    }

    /** Creates a deterministic frozen run profile snapshot scoped to {@code sessionKey}. */
    static RunProfileSnapshot profile(SessionKey sessionKey) {
        ModelRef model = new ModelRef(
                "openai",
                "gpt-4o-mini",
                "openai-chat",
                URI.create("https://api.example.invalid/v1"),
                "cred-default",
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());
        return new RunProfileSnapshot(
                "default-profile",
                "1.0",
                "fp-profile-1",
                sessionKey,
                model,
                List.of(model),
                Set.of("refund_order", "ask_user"),
                Set.of(),
                RunBudget.unlimited(),
                ToolExecutionPolicy.defaults(),
                LoopGuardPolicy.defaults(),
                PromptCachePolicy.off(),
                ThinkingLevel.OFF,
                SubRunPolicy.defaults(),
                null);
    }

    /** Creates an initial {@link StoredRun} with optional parent linkage and fence. */
    static StoredRun run(
            RunKey runKey,
            RunState state,
            ExecutionPhase phase,
            long revision,
            ExecutionFence fence,
            String firstEntryId,
            RunKey parentRun,
            int depth,
            Instant createdAt) {
        return new StoredRun(
                runKey,
                state,
                phase,
                revision,
                fence,
                firstEntryId,
                null,
                profile(runKey.sessionKey()),
                RunAccounting.ZERO,
                null,
                null,
                parentRun == null ? null : parentRun.sessionId(),
                parentRun == null ? null : parentRun.runId(),
                depth,
                null,
                null,
                null,
                createdAt,
                createdAt,
                state.isTerminal() ? createdAt : null);
    }

    /** Creates a serializable {@link RunCheckpoint} aligned with {@code runKey}. */
    static RunCheckpoint checkpoint(
            RunKey runKey,
            long revision,
            ExecutionPhase phase,
            int turnIndex,
            String expectedTipEntryId,
            String assistantEntryId,
            String batchId) {
        return new RunCheckpoint(
                runKey,
                revision,
                phase,
                turnIndex,
                expectedTipEntryId,
                assistantEntryId,
                batchId,
                profile(runKey.sessionKey()),
                new TurnSnapshot(turnIndex, "att-" + turnIndex, null, null, false, 0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
    }

    /** Builds a {@link StartRunCommand} appending one initial user entry and one milestone draft. */
    static StartRunCommand startCommand(
            SessionKey sessionKey,
            long expectedVersion,
            String expectedTip,
            String runId,
            String operationKey,
            String fingerprint,
            ExecutionFence fence,
            Instant createdAt) {
        RunKey runKey = new RunKey(sessionKey, runId);
        String entryId = "entry-" + runId + "-init";
        SessionEntry initEntry = JdbcTestSupport.entry(
                sessionKey.sessionId(), entryId, expectedTip, expectedVersion + 1L);
        StoredRun initialRun = run(
                runKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence, entryId,
                null, 0, createdAt);
        RunCheckpoint initialCheckpoint = checkpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, entryId, null, null);
        JournalEventDraft startedEvent = new JournalEventDraft(
                "run.started",
                entryId,
                JsonObject.builder().put("runId", runId).build());
        return new StartRunCommand(
                sessionKey,
                expectedVersion,
                expectedTip,
                EntryBatch.single(initEntry),
                initialRun,
                initialCheckpoint,
                operationKey,
                fingerprint,
                fence,
                List.of(startedEvent));
    }

    /** Builds a frozen {@link ToolIntent} with deterministic identity and arguments. */
    static ToolIntent intent(
            RunKey runKey,
            String batchId,
            int callIndex,
            String toolCallId,
            String toolName,
            String executionKey,
            ToolIntentState state,
            int attempt,
            long generation,
            ToolResult result,
            Instant updatedAt) {
        return new ToolIntent(
                runKey,
                batchId,
                callIndex,
                toolCallId,
                toolName,
                JsonObject.builder().put("orderId", "ord-" + callIndex).build(),
                "fp-" + toolName,
                ReplayPolicy.NEVER,
                executionKey,
                state,
                attempt,
                generation,
                result,
                null,
                null,
                updatedAt);
    }

    /** Builds a {@link ToolResult} carrying a single text block. */
    static ToolResult toolResult(String text, boolean isError) {
        return new ToolResult(
                List.of(TextContent.of(text)),
                null,
                isError,
                false,
                Duration.ofMillis(12L));
    }

    /** Builds a persisted {@code tool-result} message entry matching {@link ToolIntent}. */
    static SessionEntry toolResultEntry(
            String sessionId,
            String entryId,
            String parentId,
            long revision,
            String toolCallId,
            String toolName,
            String text,
            boolean isError,
            Instant timestamp) {
        ToolResultMessage message = new ToolResultMessage(
                toolCallId,
                toolName,
                List.of(TextContent.of(text)),
                isError,
                timestamp,
                Duration.ofMillis(10L));
        return new SessionEntry(
                entryId,
                sessionId,
                parentId,
                revision,
                EntryType.MESSAGE,
                MessageCodec.toJson(message),
                timestamp);
    }

    /** Generates deterministic pseudo-random bytes for binary attachment round-trip tests. */
    static byte[] bytes(int length, int seed) {
        byte[] content = new byte[length];
        for (int index = 0; index < length; index++) {
            content[index] = (byte) ((index * 31 + seed) & 0xFF);
        }
        return content;
    }

    /** Creates a valid image {@link StoredAttachment} with exact size and SHA-256 digest. */
    static StoredAttachment imageAttachment(String attachmentId, byte[] content) {
        AttachmentRef ref = new AttachmentRef(
                attachmentId,
                MediaModality.IMAGE,
                "image/png",
                attachmentId + ".png",
                content.length,
                JdbcValues.sha256Hex(content));
        return new StoredAttachment(ref, content);
    }
}
