/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Immutable authorization scope with explicit allow-all, deny-all, and allowlist modes.
 *
 * <p>The mode is carried separately from the id set so an empty allowlist can never be
 * reinterpreted as allow-all during revocation, intersection, persistence, or recovery.
 *
 * @author kongweiguang
 * @param mode authorization mode
 * @param allowedIds immutable allowed identifiers; empty for {@link Mode#ALL} and {@link Mode#NONE}
 */
public record AccessScope(Mode mode, Set<String> allowedIds) {
    private static final AccessScope ALL = new AccessScope(Mode.ALL, Set.of());
    private static final AccessScope NONE = new AccessScope(Mode.NONE, Set.of());

    /**
     * Authorization modes, ordered from permissive to restrictive only for documentation.
     *
     * @author kongweiguang
     */
    public enum Mode {
        /** Permit every identifier. */
        ALL,
        /** Permit no identifier. */
        NONE,
        /** Permit only the explicitly listed identifiers. */
        ONLY
    }

    /**
     * Validates the mode/set invariant and freezes a deterministically ordered id set.
     *
     * <p>An empty {@link Mode#ONLY} set is normalized to {@link Mode#NONE}; non-empty sets on
     * the other modes are rejected rather than silently ignored.
     */
    public AccessScope {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(allowedIds, "allowedIds");
        TreeSet<String> sorted = new TreeSet<>();
        for (String id : allowedIds) {
            sorted.add(RunProfile.requireNonBlank(id, "allowedIds element"));
        }
        allowedIds = Collections.unmodifiableSet(new LinkedHashSet<>(sorted));
        if (mode == Mode.ONLY && allowedIds.isEmpty()) {
            mode = Mode.NONE;
        } else if (mode != Mode.ONLY && !allowedIds.isEmpty()) {
            throw JaException.invalidArgument("allowedIds must be empty for " + mode);
        }
    }

    /** Returns the shared allow-all scope. */
    public static AccessScope all() {
        return ALL;
    }

    /** Returns the shared deny-all scope. */
    public static AccessScope none() {
        return NONE;
    }

    /**
     * Creates an allowlist scope, normalizing an empty list to deny-all so revocation fails closed.
     *
     * @param ids non-null identifiers; null and blank entries are rejected
     */
    public static AccessScope only(Set<String> ids) {
        Objects.requireNonNull(ids, "ids");
        return ids.isEmpty() ? NONE : new AccessScope(Mode.ONLY, ids);
    }

    /**
     * Adapts the legacy empty-means-all allowlist convention without losing explicit non-empty
     * restrictions.
     */
    public static AccessScope fromLegacyAllowlist(Set<String> allowlist) {
        return allowlist == null || allowlist.isEmpty() ? ALL : only(allowlist);
    }

    /** Returns whether this scope permits {@code id}; null identities are never accepted. */
    public boolean permits(String id) {
        Objects.requireNonNull(id, "id");
        return switch (mode) {
            case ALL -> true;
            case NONE -> false;
            case ONLY -> allowedIds.contains(id);
        };
    }

    /**
     * Intersects two scopes, preserving deny-all when disjoint allowlists have no common id.
     * Allow-all is an identity element and never a result of revoking the last allowed id.
     */
    public AccessScope intersect(AccessScope other) {
        Objects.requireNonNull(other, "other");
        if (mode == Mode.ALL) {
            return other;
        }
        if (other.mode == Mode.ALL) {
            return this;
        }
        if (mode == Mode.NONE || other.mode == Mode.NONE) {
            return NONE;
        }
        TreeSet<String> intersection = new TreeSet<>(allowedIds);
        intersection.retainAll(other.allowedIds);
        return only(intersection);
    }

    /**
     * Returns whether every identifier permitted by this scope is also permitted by {@code other}.
     * The explicit mode checks avoid treating two different empty-set meanings as equivalent.
     */
    public boolean isSubsetOf(AccessScope other) {
        Objects.requireNonNull(other, "other");
        if (mode == Mode.NONE || other.mode == Mode.ALL) {
            return true;
        }
        if (mode == Mode.ALL) {
            return other.mode == Mode.ALL;
        }
        if (other.mode == Mode.NONE) {
            return false;
        }
        return other.allowedIds.containsAll(allowedIds);
    }

    /** Returns whether this scope permits every identifier. */
    public boolean isAll() {
        return mode == Mode.ALL;
    }

    /** Returns whether this scope permits no identifier. */
    public boolean isNone() {
        return mode == Mode.NONE;
    }

}
