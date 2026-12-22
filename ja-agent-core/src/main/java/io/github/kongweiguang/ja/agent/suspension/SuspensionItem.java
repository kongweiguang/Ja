/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.suspension;

import java.time.Instant;
import java.util.Objects;

/**
 * One item inside a {@link SuspensionBatch}, pairing a typed request with its optional resolved
 * answer and audit metadata.
 *
 * @author kongweiguang
 * @param itemId unique item identity within the batch
 * @param ordinal zero-based position preserving original batch ordering
 * @param intentId optional linked {@code ToolIntent} identity when the item gates a tool call
 * @param request typed suspension payload
 * @param expiresAt optional deadline after which the runtime closes the item as expired
 * @param state current item lifecycle state
 * @param answer typed answer once supplied, or {@code null} while pending/cancelled without an answer
 * @param actor authenticated operator identity or trusted runtime authority that resolved the item
 * @param operationKey idempotency key supplied with the resolution, if any
 * @param decidedAt timestamp when the item reached its resolved state, if any
 */
public record SuspensionItem(
        String itemId,
        int ordinal,
        String intentId,
        SuspensionRequest request,
        Instant expiresAt,
        ItemState state,
        SuspensionAnswer answer,
        String actor,
        String operationKey,
        Instant decidedAt) {
    /** Validates identity, ordinal, required fields, and kind symmetry between request and answer. */
    public SuspensionItem {
        itemId = SuspensionValidation.requireId(itemId, "itemId");
        if (ordinal < 0) {
            throw new IllegalArgumentException("ordinal cannot be negative");
        }
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(state, "state");
        if (answer != null && answer.kind() != request.kind()) {
            throw new IllegalArgumentException(
                    "answer kind " + answer.kind() + " does not match request kind " + request.kind());
        }
    }

    /**
     * Returns the effective expiry deadline for this item: explicit {@link #expiresAt()} when
     * present, otherwise {@link ChildWaitRequest#waitUntil()} for {@code CHILD_WAIT} items.
     *
     * <p>Centralizing this rule keeps deadline scheduling, due scans, and store-side expiry
     * validation consistent for recovered records that populate only {@code waitUntil()}.
     */
    public Instant effectiveExpiresAt() {
        if (expiresAt != null) {
            return expiresAt;
        }
        if (request instanceof ChildWaitRequest waitRequest) {
            return waitRequest.waitUntil();
        }
        return null;
    }

    /** Returns whether this item has reached a final resolved state. */
    public boolean isResolved() {
        return state.isResolved();
    }

    /** Returns the discriminator of this item's request. */
    public SuspensionKind kind() {
        return request.kind();
    }
}
