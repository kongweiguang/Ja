/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Idempotent command submitting an answer for one {@link SuspensionItem} with optimistic-lock
 * revision checking and explicit operator identity.
 *
 * @author kongweiguang
 * @param itemId target suspension item identity
 * @param expectedRevision batch revision observed by the caller
 * @param operationKey caller-supplied idempotency key deduplicating retries
 * @param actor server-resolved operator identity or trusted runtime authority
 * @param answer typed answer matching the target item's request kind
 */
public record SuspensionSubmission(
        String itemId,
        long expectedRevision,
        String operationKey,
        String actor,
        SuspensionAnswer answer) {
    /** Validates non-blank identities, non-negative expected revision, and non-null answer. */
    public SuspensionSubmission {
        itemId = SuspensionValidation.requireId(itemId, "itemId");
        SuspensionValidation.requireNonNegative(expectedRevision, "expectedRevision");
        operationKey = SuspensionValidation.requireId(operationKey, "operationKey");
        actor = SuspensionValidation.requireId(actor, "actor");
        Objects.requireNonNull(answer, "answer");
    }

    /**
     * Rejects system-only {@link ChildWaitResult} answers submitted through external user paths so
     * callers cannot forge child-run completion.
     *
     * @throws JaException when the submission carries a {@link ChildWaitResult}
     */
    public void validateUserSubmission() {
        if (answer instanceof ChildWaitResult) {
            throw JaException.invalidArgument(
                    "External callers cannot submit ChildWaitResult answers");
        }
    }
}
