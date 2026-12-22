/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Store-level projection pairing an overdue {@link SuspensionItem} with its owning run and batch.
 *
 * <p>Returning ownership identity directly from {@code SuspensionStore.findDue} eliminates external
 * locator maps and lets recovery scanners expire items atomically across arbitrary sessions.
 *
 * @author kongweiguang
 * @param runKey owning tenant-scoped run identity
 * @param batchId owning suspension batch identifier
 * @param item overdue pending suspension item
 */
public record DueSuspension(RunKey runKey, String batchId, SuspensionItem item) {
    /** Rejects missing ownership identity or a blank batch identifier. */
    public DueSuspension {
        Objects.requireNonNull(runKey, "runKey");
        if (batchId == null || batchId.isBlank()) {
            throw JaException.invalidArgument("batchId cannot be blank");
        }
        Objects.requireNonNull(item, "item");
    }

    /** Returns the overdue item identifier used as the keyset pagination cursor. */
    public String itemId() {
        return item.itemId();
    }
}
