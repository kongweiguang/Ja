/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Durable recovery verification helpers shared by approval coordination: safe route fingerprints,
 * contract re-binding, and orphaned-execution detection.
 *
 * @author kongweiguang
 */
final class ApprovalRecovery {
    /** Prevents instantiation of this stateless utility. */
    private ApprovalRecovery() {
    }

    /**
     * Computes a deterministic SHA-256 fingerprint over the non-secret model route identity.
     *
     * <p>Only provider, api, model, and endpoint scheme/host/port/path participate; credential ids,
     * URI userinfo, query strings, and compatibility extra headers are deliberately excluded so the
     * fingerprint can be persisted safely and compared across restarts.
     *
     * @param model resolved model route
     * @return lowercase hexadecimal SHA-256 digest
     */
    static String computeRouteFingerprint(ModelRef model) {
        Objects.requireNonNull(model, "model");
        URI endpoint = model.endpoint();
        String endpointText = endpoint == null
                ? ""
                : String.valueOf(endpoint.getScheme())
                        + "://"
                        + String.valueOf(endpoint.getHost())
                        + ":"
                        + endpoint.getPort()
                        + String.valueOf(endpoint.getPath());
        String material = model.provider()
                + "|"
                + model.api()
                + "|"
                + model.model()
                + "|"
                + endpointText;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /**
     * Verifies the frozen model route fingerprint still matches the current runtime route before
     * any approval claim is attempted, rejecting silent route substitution after restart.
     *
     * @param runtime owning runtime with current model route
     * @param continuation frozen continuation checkpoint
     * @throws JaException approval conflict when the route fingerprint changed
     */
    static void verifyRouteFingerprint(AgentRuntime runtime, RunContinuation continuation) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(continuation, "continuation");
        String current = computeRouteFingerprint(runtime.model());
        if (!current.equals(continuation.routeFingerprint())) {
            throw JaException.approvalConflict(
                    "Model route fingerprint changed since suspension; frozen route "
                            + continuation.routeFingerprint());
        }
    }

    /**
     * Resolves the frozen structured-output contract by registered identity and verifies its
     * fingerprint without ever loading classes from persisted strings.
     *
     * @param runtime owning runtime holding registered contracts
     * @param continuation frozen continuation checkpoint
     * @return verified contract when the continuation declares one, otherwise empty
     * @throws JaException approval conflict when the contract is missing or changed
     */
    static Optional<OutputContract<?>> resolveAndVerifyContract(
            AgentRuntime runtime, RunContinuation continuation) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(continuation, "continuation");
        String contractId = continuation.outputContractId();
        if (contractId == null) {
            return Optional.empty();
        }
        OutputContract<?> contract = runtime.findOutputContract(contractId)
                .orElseThrow(() -> JaException.approvalConflict(
                        "OutputContract '" + contractId + "' is not registered in this runtime"));
        if (!contract.fingerprint().equals(continuation.outputContractFingerprint())) {
            throw JaException.approvalConflict(
                    "OutputContract fingerprint mismatch for '" + contractId + "'");
        }
        return Optional.of(contract);
    }

    /**
     * Rejects batches with unknown side-effect outcome and converts orphaned executing batches into
     * the durable {@code OUTCOME_UNKNOWN} state so automatic replay can never occur.
     *
     * <p>For batches with a persisted renewable lease, uses the atomic
     * {@code markExpiredBatchOutcomeUnknown} which re-verifies the lease is STILL expired under
     * the store lock. If a concurrent heartbeat renewed the lease past {@code now}, the batch
     * stays {@code EXECUTING} and this method throws a busy/conflict instead of falsely marking
     * the live owner's work as unknown.
     *
     * <p>For legacy claims without a persisted lease, falls back to the explicit
     * {@code markBatchOutcomeUnknown} since there is no lease to re-verify atomically.
     *
     * @param store owning session store
     * @param key tenant-scoped session identity
     * @param stored open approval batch observed by the caller
     * @param now server evaluation time
     * @throws JaException {@code B0400} when the batch outcome is or becomes unknown, or
     *     {@code APPROVAL_CONFLICT} when the lease was concurrently renewed
     */
    static void verifyNotOrphanedExecuting(
            SessionStore store, SessionKey key, StoredApprovalBatch stored, Instant now) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(stored, "stored");
        Objects.requireNonNull(now, "now");
        if (stored.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN) {
            throw unknownOutcome(stored);
        }
        if (stored.state() == ApprovalBatchStatus.EXECUTING) {
            String claimId = stored.claimId();
            if (claimId == null) {
                throw JaException.approvalConflict(
                        "Executing approval batch '" + stored.batch().batchId()
                                + "' has no claim identity");
            }
            if (stored.leaseExpiresAt() == null) {
                // Legacy claim without a persisted renewable lease: no lease to re-verify
                // atomically, so use the explicit owner-loss transition directly.
                store.markBatchOutcomeUnknown(key, stored.batch().batchId(), claimId, now);
                throw unknownOutcome(stored);
            }
            // P1-02: Atomically re-verify the lease is STILL expired under the store lock before
            // transitioning to OUTCOME_UNKNOWN. If the owner's heartbeat renewed the lease past
            // now, markExpiredBatchOutcomeUnknown returns false and we treat the batch as actively
            // executing remotely (busy/conflict), NEVER OUTCOME_UNKNOWN.
            long expectedGeneration = resolveExpectedGeneration(store, key, stored);
            boolean transitioned = store.markExpiredBatchOutcomeUnknown(
                    key, stored.batch().batchId(), claimId, expectedGeneration, now);
            if (!transitioned) {
                throw JaException.approvalConflict(
                        "Approval batch '" + stored.batch().batchId()
                                + "' lease was renewed by its live owner; it is still executing remotely");
            }
            throw unknownOutcome(stored);
        }
    }

    /** Resolves the run's persisted execution generation for the expired-claim fence, or 0. */
    private static long resolveExpectedGeneration(
            SessionStore store, SessionKey key, StoredApprovalBatch stored) {
        String runId = stored.batch().continuation().runId();
        return store.findRun(key, runId)
                .map(StoredRun::executionOwnership)
                .map(RunOwnership::executionGeneration)
                .orElse(0L);
    }

    /** Builds the stable {@code B0400} failure for one batch with an unknown side-effect outcome. */
    private static JaException unknownOutcome(StoredApprovalBatch stored) {
        return JaException.runOutcomeUnknown(
                "Tool batch " + stored.batch().batchId()
                        + " has unknown side-effect outcome; automatic replay is blocked");
    }
}
