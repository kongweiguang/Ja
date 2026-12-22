/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.session.SessionKey;

import java.util.Objects;

/**
 * Persisted idempotent start-operation binding scoped to a single {@link SessionKey}.
 *
 * <p>Exposing this read model through {@link RunExecutionStore#findOperation} lets
 * {@code AgentSession.start} replay in-flight, suspended, or terminal retries without first
 * contending for the exclusive session execution permit.
 *
 * @author kongweiguang
 * @param operationKey caller-supplied idempotency key unique within the session partition
 * @param requestFingerprint deterministic SHA-256 fingerprint of the original start request
 * @param runId durable run identifier bound to {@code operationKey}
 */
public record StoredOperation(String operationKey, String requestFingerprint, String runId) {
    /** Rejects blank identifiers or fingerprints that would weaken idempotency verification. */
    public StoredOperation {
        operationKey = requireNonBlank(operationKey, "operationKey");
        requestFingerprint = requireNonBlank(requestFingerprint, "requestFingerprint");
        runId = requireNonBlank(runId, "runId");
    }

    /** Ensures every binding field carries meaningful non-whitespace content. */
    private static String requireNonBlank(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " cannot be blank");
        }
        return value;
    }
}
