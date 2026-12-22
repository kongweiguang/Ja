/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;

import io.github.kongweiguang.ja.agent.subrun.InitialContextSeed;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Session header, tree, active-path read, and attachment storage port.
 *
 * <p>Every operation is strictly scoped by the full tenant-scoped {@link SessionKey}. Runtime state
 * mutations flow through {@link RunExecutionStore#commit(RunCommit)} so cross-port atomicity stays
 * inside one transaction boundary.
 *
 * @author kongweiguang
 */
public interface SessionStore {
    /** Creates an empty session tree or rejects a duplicate identity. */
    SessionSnapshot create(SessionKey key, String title, Map<String, String> metadata);

    /** Finds a session header by its full tenant-scoped identity. */
    Optional<SessionSnapshot> find(SessionKey key);

    /**
     * Reads the session header and active path back to its effective compaction boundary in one
     * consistent snapshot so hot turns never load inactive branches or pre-compaction history.
     */
    SessionReadView readActive(SessionKey key);

    /** Loads the complete session tree including inactive branches for inspection or maintenance. */
    SessionTree readTree(SessionKey key);

    /** Moves only the active tip pointer to an existing entry without copying history. */
    SessionSnapshot branch(SessionKey key, long expectedVersion, String targetEntryId);

    /** Updates session title and metadata using optimistic-lock compare-and-set. */
    SessionSnapshot updateMetadata(
            SessionKey key, long expectedVersion, String title, Map<String, String> metadata);

    /** Finds one stored attachment payload scoped by session and attachment identity. */
    Optional<StoredAttachment> findAttachment(SessionKey key, String attachmentId);

    /** Deletes an idle session and its entries; rejects active, suspended, or unknown-outcome sessions. */
    void delete(SessionKey key);

    /** Atomically creates a child session populated with a frozen context seed and attachments. */
    SessionSnapshot createSeededSession(
            SessionKey childKey,
            String title,
            Map<String, String> metadata,
            InitialContextSeed seed,
            List<StoredAttachment> attachments);
}
