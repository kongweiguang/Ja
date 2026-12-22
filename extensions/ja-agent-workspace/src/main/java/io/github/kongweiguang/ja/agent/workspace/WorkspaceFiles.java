/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import io.github.kongweiguang.ja.agent.workspace.file.DirectoryListing;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.List;
import java.util.Optional;

/**
 * Logical filesystem port for a workspace.
 *
 * <p>All paths are workspace-logical strings (never {@link java.nio.file.Path}) so remote and
 * container-backed providers share the exact same contract without leaking host path layouts.
 *
 * @author kongweiguang
 */
public interface WorkspaceFiles {
    /** Lists direct entries inside {@code path} in deterministic order, capped by policy. */
    List<FileInfo> list(String path, CancellationToken cancellation);

    /**
     * Lists direct entries inside {@code path} along with explicit scan and truncation metadata.
     *
     * <p>Providers that cap raw directory traversal override this method to report when scanning
     * stopped early at {@link WorkspacePolicy#maxScannedEntries()}.
     */
    default DirectoryListing listWithMetadata(String path, CancellationToken cancellation) {
        List<FileInfo> entries = list(path, cancellation);
        return new DirectoryListing(entries, entries.size(), false);
    }

    /** Reads the complete payload of the regular file at {@code path}, enforcing policy limits. */
    FileContent read(String path, CancellationToken cancellation);

    /** Writes {@code content} to {@code path}, creating missing parent directories atomically. */
    FileInfo write(String path, FileContent content, CancellationToken cancellation);

    /**
     * Deletes a file or empty directory at {@code path}.
     *
     * @return {@code true} if an entry was removed, {@code false} if it did not exist
     */
    boolean delete(String path, CancellationToken cancellation);

    /** Returns metadata for {@code path}, or {@link Optional#empty()} when absent. */
    Optional<FileInfo> stat(String path, CancellationToken cancellation);
}
