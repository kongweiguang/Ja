/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.file;

import java.util.List;
import java.util.Objects;

/**
 * Result of a bounded workspace directory listing carrying explicit scan and truncation metadata.
 *
 * <p>Callers that need to know whether a large directory hit {@code maxScannedEntries} before
 * completing traversal inspect {@link #truncated()} and {@link #scannedEntries()} rather than
 * inferring completeness from {@link #entries()} size alone.
 *
 * @author kongweiguang
 * @param entries deterministically sorted entries retained within {@code maxListEntries}
 * @param scannedEntries total raw directory entries inspected before completion or early stop
 * @param truncated {@code true} when traversal stopped early because {@code maxScannedEntries} was reached
 */
public record DirectoryListing(List<FileInfo> entries, int scannedEntries, boolean truncated) {
    /** Defensively snapshots {@code entries} and rejects negative scan counts. */
    public DirectoryListing {
        Objects.requireNonNull(entries, "entries");
        entries = List.copyOf(entries);
        if (scannedEntries < 0) {
            throw new IllegalArgumentException("scannedEntries cannot be negative");
        }
    }
}
