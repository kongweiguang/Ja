/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.file;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable metadata for one logical workspace file or directory entry.
 *
 * @author kongweiguang
 * @param path workspace-logical path using forward slashes
 * @param directory whether the entry is a directory
 * @param sizeBytes entry size in bytes (non-negative)
 * @param lastModified last modification timestamp reported by the provider
 */
public record FileInfo(String path, boolean directory, long sizeBytes, Instant lastModified) {
    /** Rejects null, empty, or NUL-containing logical paths, negative sizes, and missing timestamps. */
    public FileInfo {
        Objects.requireNonNull(path, "path");
        if (path.isEmpty() || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("path cannot be empty or contain NUL");
        }
        if (sizeBytes < 0L) {
            throw new IllegalArgumentException("sizeBytes cannot be negative");
        }
        Objects.requireNonNull(lastModified, "lastModified");
    }
}
