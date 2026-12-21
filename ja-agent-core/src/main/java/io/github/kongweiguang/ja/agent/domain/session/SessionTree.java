/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only aggregate projection over an immutable session header and all append-only entries.
 *
 * @author kongweiguang
 */
public final class SessionTree {
    private final SessionSnapshot snapshot;
    private final List<SessionEntry> entries;
    private final Map<String, SessionEntry> entriesById;

    /** Builds a tree and rejects duplicate ids, foreign sessions, and broken parent links. */
    public SessionTree(SessionSnapshot snapshot, List<SessionEntry> entries) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(entries, "entries");
        LinkedHashMap<String, SessionEntry> index = new LinkedHashMap<>();
        for (SessionEntry entry : entries) {
            if (!snapshot.sessionId().equals(entry.sessionId())) {
                throw JaException.protocolError("Entry belongs to a different session: " + entry.id());
            }
            if (index.putIfAbsent(entry.id(), entry) != null) {
                throw JaException.protocolError("Duplicate session entry id: " + entry.id());
            }
        }
        for (SessionEntry entry : entries) {
            String parentId = entry.parentId();
            if (parentId != null && !index.containsKey(parentId)) {
                throw JaException.protocolError(
                        "Missing parent '" + parentId + "' for entry '" + entry.id() + "'");
            }
        }
        if (snapshot.tipEntryId() != null && !index.containsKey(snapshot.tipEntryId())) {
            throw JaException.protocolError("Missing tip entry: " + snapshot.tipEntryId());
        }
        this.entries = List.copyOf(entries);
        entriesById = Collections.unmodifiableMap(index);
    }

    /** Returns the session header associated with this projection. */
    public SessionSnapshot snapshot() {
        return snapshot;
    }

    /** Returns the linear root-to-tip path used for model context. */
    public List<SessionEntry> activePath() {
        return snapshot.tipEntryId() == null ? List.of() : pathTo(snapshot.tipEntryId());
    }

    /** Returns the root-to-requested-entry path and rejects an unknown identity. */
    public List<SessionEntry> pathTo(String entryId) {
        Objects.requireNonNull(entryId, "entryId");
        LinkedHashMap<String, SessionEntry> reversed = new LinkedHashMap<>();
        String currentId = entryId;
        while (currentId != null) {
            SessionEntry current = entriesById.get(currentId);
            if (current == null) {
                throw new IllegalArgumentException("Unknown session entry: " + entryId);
            }
            if (reversed.putIfAbsent(current.id(), current) != null) {
                throw JaException.protocolError("Cycle detected at session entry: " + currentId);
            }
            currentId = current.parentId();
        }
        List<SessionEntry> path = new ArrayList<>(reversed.values());
        Collections.reverse(path);
        return List.copyOf(path);
    }

    /** Returns direct children in append order; a {@code null} parent selects root nodes. */
    public List<SessionEntry> childrenOf(String parentId) {
        return entries.stream()
                .filter(entry -> Objects.equals(entry.parentId(), parentId))
                .toList();
    }

    /** Returns every entry in stable append order, including inactive branches. */
    public List<SessionEntry> allEntries() {
        return entries;
    }

    /** Returns every root-to-leaf branch without copying or rewriting history. */
    public List<List<SessionEntry>> branches() {
        List<List<SessionEntry>> branches = new ArrayList<>();
        for (SessionEntry candidate : entries) {
            boolean leaf = entries.stream()
                    .noneMatch(other -> candidate.id().equals(other.parentId()));
            if (leaf) {
                branches.add(pathTo(candidate.id()));
            }
        }
        return List.copyOf(branches);
    }

    /** Returns one entry by identity or empty when it is absent. */
    public java.util.Optional<SessionEntry> findEntry(String entryId) {
        return Optional.ofNullable(entriesById.get(entryId));
    }
}
