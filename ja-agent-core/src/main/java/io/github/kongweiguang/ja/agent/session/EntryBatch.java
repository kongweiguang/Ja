/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.session;

import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;

import java.util.List;
import java.util.Objects;

/**
 * Atomic append payload combining session entries with their stored attachment payloads.
 *
 * @author kongweiguang
 * @param entries ordered tree entries to append
 * @param attachments attachment payloads committed in the same store transaction
 */
public record EntryBatch(List<SessionEntry> entries, List<StoredAttachment> attachments) {
    /** Defensively copies both lists and rejects missing components or null elements. */
    public EntryBatch {
        entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
        attachments = List.copyOf(Objects.requireNonNull(attachments, "attachments"));
    }

    /** Creates a batch carrying entries without attachment payloads. */
    public static EntryBatch of(List<SessionEntry> entries) {
        return new EntryBatch(entries, List.of());
    }

    /** Creates a batch containing exactly one entry and no attachments. */
    public static EntryBatch single(SessionEntry entry) {
        return new EntryBatch(List.of(Objects.requireNonNull(entry, "entry")), List.of());
    }
}
