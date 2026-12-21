/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.subrun.InitialContextSeed;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default sub-run coordinator which freezes parent context, validates depth and concurrency, and
 * owns the linked cancellation and terminal result lifecycle of each child run.
 *
 * @author kongweiguang
 */
final class DefaultSubRunExecutor implements SubRunExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultSubRunExecutor.class);
    private static final int MAX_TITLE_LENGTH = 80;

    private final AgentRuntime runtime;

    /** Creates the executor bound to one shared runtime; callers come from session facades. */
    DefaultSubRunExecutor(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    @Override
    public ChildRunHandle spawn(AgentSession parentSession, String parentRunId, ChildRunRequest request) {
        Objects.requireNonNull(parentSession, "parentSession");
        if (parentRunId == null || parentRunId.isBlank()) {
            throw JaException.invalidArgument("parentRunId cannot be blank");
        }
        Objects.requireNonNull(request, "request");
        // Serialize sibling spawns per parent session so concurrency validation and registration are atomic.
        synchronized (parentSession) {
            SubRunPolicy policy = Objects.requireNonNull(runtime.subRunPolicy(), "subRunPolicy");
            DefaultAgentRun liveParent = null;
            int parentDepth;
            Optional<DefaultAgentRun> liveOrSuspended = parentSession.findLiveOrSuspendedRun(parentRunId);
            if (liveOrSuspended.isPresent()) {
                liveParent = liveOrSuspended.get();
                if (liveParent.session() != parentSession
                        || !liveParent.session().key().equals(parentSession.key())) {
                    throw JaException.invalidArgument(
                            "Parent run " + parentRunId + " does not belong to session "
                                    + parentSession.sessionId());
                }
                RunState parentState = liveParent.state();
                if (parentState == RunState.CANCELLED
                        || parentState == RunState.CANCEL_REQUESTED
                        || liveParent.cancellation().isCancelled()) {
                    throw JaException.invalidArgument(
                            "Cannot spawn a child run from cancelled parent run: " + parentRunId);
                }
                parentDepth = liveParent.depth();
            } else {
                StoredRun stored = runtime.sessionStore()
                        .findRun(parentSession.key(), parentRunId)
                        .orElseThrow(() -> JaException.invalidArgument(
                                "Parent run not found: " + parentRunId));
                if (!stored.sessionKey().equals(parentSession.key())) {
                    throw JaException.invalidArgument(
                            "Parent run " + parentRunId + " does not belong to session "
                                    + parentSession.sessionId());
                }
                if (stored.state() == RunState.CANCELLED
                        || stored.state() == RunState.CANCEL_REQUESTED) {
                    throw JaException.invalidArgument(
                            "Cannot spawn a child run from cancelled parent run: " + parentRunId);
                }
                parentDepth = stored.depth();
            }

            int childDepth = parentDepth + 1;
            int activeChildren = parentSession.activeChildren(parentRunId).size();
            // Policy validation runs before any child session or seed write so rejected spawns leave no orphan.
            policy.validateSpawn(childDepth, activeChildren);

            SessionKey parentKey = parentSession.key();
            SessionTree parentTree = parentSession.tree();
            String stopBeforeEntryId = liveParent == null ? null : liveParent.currentAssistantEntryId();
            List<Message> frozenMessages = request.inheritContext()
                    ? new ContextProjection().projectBeforeEntry(
                            parentTree,
                            stopBeforeEntryId,
                            parentSession.attachmentResolver(),
                            policy.inheritAttachments())
                    : List.of();
            List<StoredAttachment> copiedAttachments = policy.inheritAttachments()
                    ? copyAttachments(frozenMessages)
                    : List.of();

            SessionKey childKey = new SessionKey(
                    parentKey.tenantId(), parentKey.userId(), "sub-" + UUID.randomUUID());
            InitialContextSeed seed = new InitialContextSeed(
                    parentKey,
                    parentRunId,
                    parentTree.snapshot().version(),
                    parentTree.snapshot().tipEntryId(),
                    frozenMessages,
                    request.backgroundSummary(),
                    childDepth,
                    runtime.clock().instant());
            Map<String, String> childMetadata = Map.of(
                    "parentSessionId", parentKey.sessionId(),
                    "parentRunId", parentRunId);
            runtime.sessionStore().createSeededSession(
                    childKey,
                    childTitle(request.task()),
                    childMetadata,
                    seed,
                    copiedAttachments);
            AgentSession childSession = runtime.getSession(childKey);

            CancellationTokenSource childCancellation = liveParent != null
                    ? liveParent.cancellation().createLinkedChild()
                    : new CancellationTokenSource();
            UserMessage taskMessage = composeTaskMessage(request);
            AgentRun childRun;
            try {
                childRun = childSession.startChildRun(
                        taskMessage, childCancellation, childDepth, parentKey, parentRunId);
            } catch (RuntimeException error) {
                closeCancellation(childCancellation);
                cleanupFailedSpawn(childSession, childKey);
                throw error;
            }
            AutoCloseable parentAbortRegistration = null;
            if (liveParent != null) {
                parentAbortRegistration = liveParent.cancellation().onCancel(
                        () -> abortChildSession(childSession));
            }
            DefaultChildRunHandle handle = new DefaultChildRunHandle(
                    parentSession,
                    parentKey,
                    parentRunId,
                    childKey,
                    childSession,
                    childRun,
                    childCancellation,
                    parentAbortRegistration);
            parentSession.registerChildHandle(parentRunId, handle);
            handle.attachResult(childRun.result());
            return handle;
        }
    }

    @Override
    public Optional<ChildRunResult> findChildResult(
            SessionKey parentKey, String parentRunId, String childSessionId, String childRunId) {
        if (parentKey == null
                || parentRunId == null
                || parentRunId.isBlank()
                || childSessionId == null
                || childSessionId.isBlank()
                || childRunId == null
                || childRunId.isBlank()) {
            return Optional.empty();
        }
        SessionKey childKey = new SessionKey(parentKey.tenantId(), parentKey.userId(), childSessionId);
        StoredRun stored = runtime.sessionStore().findRun(childKey, childRunId).orElse(null);
        if (stored == null
                || !stored.sessionKey().equals(childKey)
                || !Objects.equals(stored.parentSessionId(), parentKey.sessionId())
                || !Objects.equals(stored.parentRunId(), parentRunId)) {
            return Optional.empty();
        }
        AssistantMessage finalMessage = stored.state() == RunState.COMPLETED
                ? decodeFinalMessage(childKey, stored.finalEntryId())
                : null;
        return Optional.of(new ChildRunResult(
                childKey,
                parentRunId,
                stored.runId(),
                stored.state(),
                finalMessage,
                stored.totalUsage(),
                stored.turns(),
                stored.activeDuration(),
                stored.errorMessage()));
    }

    /** Decodes a completed child's final assistant entry with strict child-scoped attachment resolution. */
    private AssistantMessage decodeFinalMessage(SessionKey childKey, String finalEntryId) {
        if (finalEntryId == null) {
            return null;
        }
        AttachmentResolver resolver = reference -> resolveChildAttachment(childKey, reference);
        for (SessionEntry entry : runtime.sessionStore().loadEntries(childKey)) {
            if (!entry.id().equals(finalEntryId)) {
                continue;
            }
            Message message = MessageCodec.fromJson(entry.payload(), resolver);
            return message instanceof AssistantMessage assistant ? assistant : null;
        }
        return null;
    }

    /** Rehydrates an attachment reference owned by the child session without reading parent storage. */
    private AttachmentContent resolveChildAttachment(SessionKey childKey, AttachmentRef reference) {
        StoredAttachment stored = runtime.sessionStore()
                .findAttachment(childKey, reference.attachmentId())
                .orElseThrow(() -> JaException.invalidAttachment(
                        "Attachment not found for child session: " + reference.attachmentId()));
        String base64 = Base64.getEncoder().encodeToString(stored.content());
        if (reference.modality() == MediaModality.IMAGE) {
            return new ImageContent(base64, reference.mimeType());
        }
        String fileName = reference.fileName() == null || reference.fileName().isBlank()
                ? "attachment"
                : reference.fileName();
        return new DocumentContent(base64, reference.mimeType(), fileName);
    }

    /** Prepends an explicit background summary block while preserving all task content blocks. */
    private static UserMessage composeTaskMessage(ChildRunRequest request) {
        String background = request.backgroundSummary();
        if (background == null || background.isBlank()) {
            return request.task();
        }
        List<ContentBlock> blocks = new ArrayList<>(request.task().content().size() + 1);
        blocks.add(TextContent.of("Background summary:\n" + background));
        blocks.addAll(request.task().content());
        return new UserMessage(blocks, request.task().timestamp());
    }

    /** Derives a bounded display title from the first text block of a delegated task. */
    private static String childTitle(UserMessage task) {
        for (ContentBlock block : task.content()) {
            if (block instanceof TextContent text) {
                String normalized = text.text().strip().replaceAll("\\s+", " ");
                if (!normalized.isEmpty()) {
                    String prefix = "Subtask: ";
                    int available = MAX_TITLE_LENGTH - prefix.length();
                    if (normalized.length() <= available) {
                        return prefix + normalized;
                    }
                    return prefix + normalized.substring(0, available - 3) + "...";
                }
            }
        }
        return "Subtask";
    }

    /** Copies inline attachments from frozen messages into fresh child-scoped stored payloads. */
    private static List<StoredAttachment> copyAttachments(List<Message> messages) {
        List<StoredAttachment> copies = new ArrayList<>();
        for (Message message : messages) {
            for (ContentBlock block : contentBlocks(message)) {
                if (!(block instanceof AttachmentContent attachment)) {
                    continue;
                }
                byte[] content;
                try {
                    content = Base64.getDecoder().decode(attachment.base64Data());
                } catch (IllegalArgumentException error) {
                    throw JaException.invalidAttachment(
                            "Cannot inherit attachment with invalid base64 payload", error);
                }
                String fileName = attachment instanceof DocumentContent document
                        ? document.fileName()
                        : null;
                AttachmentRef reference = new AttachmentRef(
                        "sub-" + UUID.randomUUID(),
                        attachment.modality(),
                        attachment.mimeType(),
                        fileName,
                        content.length,
                        sha256Hex(content));
                copies.add(new StoredAttachment(reference, content));
            }
        }
        return List.copyOf(copies);
    }

    /** Extracts content blocks from each sealed message variant; system messages carry none. */
    private static List<ContentBlock> contentBlocks(Message message) {
        return switch (message) {
            case SystemMessage ignored -> List.of();
            case UserMessage user -> user.content();
            case AssistantMessage assistant -> assistant.content();
            case ToolResultMessage result -> result.content();
        };
    }

    /** Computes the lowercase SHA-256 digest required by durable attachment metadata. */
    private static String sha256Hex(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Aborts the child session from a linked parent cancellation callback without propagating failures. */
    private static void abortChildSession(AgentSession childSession) {
        try {
            childSession.abort("Parent run cancelled");
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to abort child session {} after parent cancellation: {}",
                    childSession.sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Best-effort cleanup for a seeded child session whose run could not be started. */
    private void cleanupFailedSpawn(AgentSession childSession, SessionKey childKey) {
        try {
            childSession.close(Duration.ZERO);
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to close partially started child session {}: {}",
                    childKey.sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
        try {
            runtime.deleteSession(childKey);
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to delete partially started child session {}: {}",
                    childKey.sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Closes a cancellation source while keeping cleanup failures non-fatal. */
    private static void closeCancellation(CancellationTokenSource cancellation) {
        try {
            cancellation.close();
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to close child cancellation source: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Closes a registration while keeping cleanup failures non-fatal. */
    private static void closeRegistration(AutoCloseable registration) {
        if (registration == null) {
            return;
        }
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.debug(
                    "Failed to close parent cancellation registration: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Extracts a concise diagnostic message without exposing stack internals. */
    private static String safeMessage(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    /** Live child handle whose result completion owns cleanup, linking release, and parent event emission. */
    private static final class DefaultChildRunHandle implements ChildRunHandle {
        private final AgentSession parentSession;
        private final SessionKey parentKey;
        private final String parentRunId;
        private final SessionKey childKey;
        private final AgentSession childSession;
        private final AgentRun childRun;
        private final CancellationTokenSource childCancellation;
        private final AutoCloseable parentAbortRegistration;
        private final AtomicBoolean finished = new AtomicBoolean();
        private volatile CompletionStage<ChildRunResult> resultStage;

        /** Captures the identity and cleanup registrations for one started child run. */
        private DefaultChildRunHandle(
                AgentSession parentSession,
                SessionKey parentKey,
                String parentRunId,
                SessionKey childKey,
                AgentSession childSession,
                AgentRun childRun,
                CancellationTokenSource childCancellation,
                AutoCloseable parentAbortRegistration) {
            this.parentSession = parentSession;
            this.parentKey = parentKey;
            this.parentRunId = parentRunId;
            this.childKey = childKey;
            this.childSession = childSession;
            this.childRun = childRun;
            this.childCancellation = childCancellation;
            this.parentAbortRegistration = parentAbortRegistration;
        }

        /** Wraps the raw child future so cleanup runs exactly once even when nobody observes result(). */
        void attachResult(CompletionStage<AgentResult> rawResult) {
            this.resultStage = Objects.requireNonNull(rawResult, "rawResult")
                    .handle((result, error) -> {
                        ChildRunResult mapped = result != null
                                ? mapResult(result)
                                : failedResult(error);
                        finish(mapped);
                        return mapped;
                    });
        }

        @Override
        public SessionKey sessionKey() {
            return childKey;
        }

        @Override
        public AgentRun run() {
            return childRun;
        }

        @Override
        public CompletionStage<ChildRunResult> result() {
            CompletionStage<ChildRunResult> stage = resultStage;
            if (stage == null) {
                throw new IllegalStateException("Child result was not attached");
            }
            return stage;
        }

        @Override
        public void abort(String reason) {
            childSession.abort(reason);
        }

        /** Maps a terminal agent result into the bounded public child result shape. */
        private ChildRunResult mapResult(AgentResult result) {
            return new ChildRunResult(
                    childKey,
                    parentRunId,
                    childRun.runId(),
                    result.state(),
                    result.finalMessage(),
                    result.totalUsage(),
                    result.turns(),
                    result.duration(),
                    result.errorMessage());
        }

        /** Produces an explicit failed result when the underlying run future completes abnormally. */
        private ChildRunResult failedResult(Throwable error) {
            String message = error == null
                    ? "Child run completed without a result"
                    : SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 1_024);
            return new ChildRunResult(
                    childKey,
                    parentRunId,
                    childRun.runId(),
                    RunState.FAILED,
                    null,
                    Usage.ZERO,
                    0,
                    Duration.ZERO,
                    message);
        }

        /** Releases parent linkage, cancellation callbacks, and emits SubRunEnded while parent is live. */
        private void finish(ChildRunResult childResult) {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            try {
                parentSession.unregisterChildHandle(parentRunId, this);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to unregister child handle {} from parent run {}: {}",
                        childKey.sessionId(),
                        parentRunId,
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            }
            closeRegistration(parentAbortRegistration);
            closeCancellation(childCancellation);
            try {
                Optional<DefaultAgentRun> liveParent = parentSession.findLiveOrSuspendedRun(parentRunId);
                if (liveParent.isPresent() && !liveParent.get().state().isTerminal()) {
                    liveParent.get().emit(new AgentEvent.SubRunEnded(
                            parentKey.sessionId(),
                            parentRunId,
                            childKey.sessionId(),
                            childRun.runId(),
                            childResult.state().name()));
                }
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to emit SubRunEnded for child run {} in parent run {}: {}",
                        childRun.runId(),
                        parentRunId,
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            }
        }
    }
}
