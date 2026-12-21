/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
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
     * @param store owning session store
     * @param key tenant-scoped session identity
     * @param stored open approval batch observed by the caller
     * @param now server evaluation time
     * @throws JaException {@code B0400} when the batch outcome is or becomes unknown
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
            store.markBatchOutcomeUnknown(key, stored.batch().batchId(), claimId, now);
            throw unknownOutcome(stored);
        }
    }

    /** Builds the stable {@code B0400} failure for one batch with an unknown side-effect outcome. */
    private static JaException unknownOutcome(StoredApprovalBatch stored) {
        return JaException.runOutcomeUnknown(
                "Tool batch " + stored.batch().batchId()
                        + " has unknown side-effect outcome; automatic replay is blocked");
    }
}
