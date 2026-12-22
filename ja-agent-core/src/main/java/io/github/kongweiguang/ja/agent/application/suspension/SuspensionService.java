/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.suspension;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionStore;
import io.github.kongweiguang.ja.agent.domain.session.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.domain.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.domain.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.domain.tool.JsonSchemaValidator;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates unified suspension submission, schema verification, expiry scanning, and run wake-up
 * callbacks across approvals, interactive user input, and child-run waits.
 *
 * <p>External submissions always pass {@link SuspensionSubmission#validateUserSubmission()} so
 * callers can never forge system-only {@link ChildWaitResult} completions. Resume callbacks fire
 * only after a durable transition to {@code READY} and are fault-isolated so callback failures
 * cannot undo committed store state.
 *
 * @author kongweiguang
 */
public final class SuspensionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(SuspensionService.class);
    /** Trusted authority label recorded when the runtime expires a due suspension item. */
    public static final String SYSTEM_EXPIRY_ACTOR = "system:expiry";
    private static final String EXPIRED_APPROVAL_REASON = "Approval expired";
    private static final String EXPIRY_OPERATION_PREFIX = "expire:";
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final SuspensionStore suspensionStore;
    private final JsonSchemaValidator schemaValidator;
    private final Clock clock;
    private final Consumer<RunKey> resumeCallback;

    /**
     * Creates a suspension service wired directly to {@link SuspensionStore#findDue} which returns
     * owning run and batch coordinates on every overdue item.
     *
     * @param suspensionStore durable suspension storage port
     * @param schemaValidator JSON Schema validator used for {@link InputSubmission} payloads
     * @param clock authoritative runtime clock
     * @param resumeCallback invoked when a batch transitions from {@code OPEN} to {@code READY}
     */
    public SuspensionService(
            SuspensionStore suspensionStore,
            JsonSchemaValidator schemaValidator,
            Clock clock,
            Consumer<RunKey> resumeCallback) {
        this.suspensionStore = Objects.requireNonNull(suspensionStore, "suspensionStore");
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.resumeCallback = Objects.requireNonNull(resumeCallback, "resumeCallback");
    }

    /**
     * Validates and commits an external user submission, triggering the resume callback only when
     * the submission transitions its batch to {@code READY}.
     *
     * @param runKey owning tenant-scoped run key
     * @param batchId target suspension batch identifier
     * @param submission idempotent submission carrying actor, revision, and typed answer
     * @return durable submission outcome
     */
    public SuspensionSubmitResult submit(
            RunKey runKey, String batchId, SuspensionSubmission submission) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(submission, "submission");
        submission.validateUserSubmission();
        SuspensionBatch batch = suspensionStore.findBatch(runKey, batchId)
                .orElseThrow(() -> JaException.invalidArgument(
                        "Suspension batch not found: " + batchId));
        SuspensionItem item = findItem(batch, submission.itemId());
        if (submission.answer().kind() != item.kind()) {
            throw JaException.invalidArgument(
                    "Answer kind " + submission.answer().kind()
                            + " does not match request kind " + item.kind());
        }
        if (item.request() instanceof InputRequest inputRequest
                && submission.answer() instanceof InputSubmission inputSubmission) {
            List<String> errors = AskUserTool.validateInputValues(
                    inputRequest.schema(), inputSubmission.values(), schemaValidator);
            if (!errors.isEmpty()) {
                throw JaException.invalidArgument(
                        "User input failed Schema validation: " + String.join("; ", errors));
            }
        }
        SuspensionSubmitResult result =
                suspensionStore.submit(runKey, batchId, submission, clock.instant());
        if (result.becameReady()) {
            notifyReady(runKey);
        }
        return result;
    }

    /**
     * Commits a trusted system-originated {@link ChildWaitResult} and wakes the parent run once
     * the batch becomes {@code READY}.
     *
     * @param runKey owning parent run key
     * @param batchId target suspension batch identifier
     * @param submission trusted submission carrying a {@link ChildWaitResult}
     * @return durable submission outcome
     */
    public SuspensionSubmitResult submitChildWaitResult(
            RunKey runKey, String batchId, SuspensionSubmission submission) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(submission, "submission");
        if (!(submission.answer() instanceof ChildWaitResult)) {
            throw JaException.invalidArgument(
                    "System child-wait completion requires a ChildWaitResult answer");
        }
        SuspensionSubmitResult result =
                suspensionStore.submit(runKey, batchId, submission, clock.instant());
        if (result.becameReady()) {
            notifyReady(runKey);
        }
        return result;
    }

    /**
     * Paginates overdue pending items across {@link SuspensionStore#findDue(Instant, int, String)}
     * and closes each item with a deterministic synthetic expiry answer.
     *
     * @param now evaluation instant from the authoritative clock
     * @param batchSize positive page size per keyset scan
     * @return number of pending items transitioned by this sweep
     */
    public int expireDue(Instant now, int batchSize) {
        Objects.requireNonNull(now, "now");
        if (batchSize <= 0) {
            throw JaException.invalidArgument("batchSize must be positive");
        }
        int expired = 0;
        String cursor = null;
        while (true) {
            List<DueSuspension> dueItems = suspensionStore.findDue(now, batchSize, cursor);
            if (dueItems.isEmpty()) {
                break;
            }
            for (DueSuspension due : dueItems) {
                try {
                    if (expireSingleItem(due, now)) {
                        expired++;
                    }
                } catch (RuntimeException error) {
                    LOGGER.warn(
                            "Failed to expire suspension item {}: {}",
                            due.itemId(),
                            safeMessage(error));
                }
            }
            String nextCursor = dueItems.getLast().itemId();
            if (nextCursor.equals(cursor) || dueItems.size() < batchSize) {
                break;
            }
            cursor = nextCursor;
        }
        return expired;
    }

    /**
     * Expires every overdue pending item in the open suspension batch for {@code runKey}.
     *
     * @param runKey owning tenant-scoped run key
     * @param now evaluation instant
     * @return number of pending items closed by this call
     */
    public int expireOpenForRun(RunKey runKey, Instant now) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(now, "now");
        Optional<SuspensionBatch> openOpt = suspensionStore.findOpen(runKey);
        if (openOpt.isEmpty()) {
            return 0;
        }
        SuspensionBatch current = openOpt.get();
        int expired = 0;
        for (SuspensionItem item : current.items()) {
            if (!isDue(item, now)) {
                continue;
            }
            SuspensionSubmission submission = new SuspensionSubmission(
                    item.itemId(),
                    current.revision(),
                    EXPIRY_OPERATION_PREFIX + item.itemId(),
                    SYSTEM_EXPIRY_ACTOR,
                    syntheticExpiredAnswer(item));
            SuspensionSubmitResult result =
                    suspensionStore.submit(runKey, current.batchId(), submission, now);
            current = result.batch();
            if (!result.idempotentReplay()) {
                expired++;
            }
            if (result.becameReady()) {
                notifyReady(runKey);
            }
        }
        return expired;
    }

    /** Expires one overdue item against its latest persisted batch revision. */
    private boolean expireSingleItem(DueSuspension due, Instant now) {
        if (!isDue(due.item(), now)) {
            return false;
        }
        Optional<SuspensionBatch> batchOpt =
                suspensionStore.findBatch(due.runKey(), due.batchId());
        if (batchOpt.isEmpty()) {
            return false;
        }
        SuspensionBatch batch = batchOpt.get();
        SuspensionItem latest = findItem(batch, due.itemId());
        if (!isDue(latest, now)) {
            return false;
        }
        SuspensionSubmission submission = new SuspensionSubmission(
                latest.itemId(),
                batch.revision(),
                EXPIRY_OPERATION_PREFIX + latest.itemId(),
                SYSTEM_EXPIRY_ACTOR,
                syntheticExpiredAnswer(latest));
        SuspensionSubmitResult result =
                suspensionStore.submit(due.runKey(), batch.batchId(), submission, now);
        if (result.becameReady()) {
            notifyReady(due.runKey());
        }
        return !result.idempotentReplay();
    }

    /** Returns whether an item is still pending and has reached its expiry deadline. */
    private static boolean isDue(SuspensionItem item, Instant now) {
        return item.state() == ItemState.PENDING
                && item.expiresAt() != null
                && !now.isBefore(item.expiresAt());
    }

    /** Produces a kind-matching synthetic answer used when closing an expired item. */
    private static SuspensionAnswer syntheticExpiredAnswer(SuspensionItem item) {
        return switch (item.request()) {
            case ApprovalRequest ignored -> new ApprovalAnswer(false, EXPIRED_APPROVAL_REASON);
            case InputRequest ignored -> new InputSubmission(JsonObject.empty());
            case ChildWaitRequest ignored -> new ChildWaitResult(List.of(), true);
            default -> throw JaException.internalError(
                    "Unsupported suspension request type: " + item.request().getClass().getName(),
                    null);
        };
    }

    /** Finds a required item inside a loaded batch snapshot. */
    private static SuspensionItem findItem(SuspensionBatch batch, String itemId) {
        for (SuspensionItem item : batch.items()) {
            if (item.itemId().equals(itemId)) {
                return item;
            }
        }
        throw JaException.invalidArgument(
                "Suspension item '" + itemId + "' not found in batch '" + batch.batchId() + "'");
    }

    /** Invokes the resume callback without allowing observer failures to mask durable commits. */
    private void notifyReady(RunKey runKey) {
        try {
            resumeCallback.accept(runKey);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Resume callback failed after batch became READY for run {}: {}",
                    runKey.runId(),
                    safeMessage(error));
        }
    }

    /** Returns a redacted diagnostic message suitable for warning logs. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }
}
