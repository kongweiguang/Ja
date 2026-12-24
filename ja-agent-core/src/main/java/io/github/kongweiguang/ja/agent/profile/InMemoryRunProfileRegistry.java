/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe in-memory profile registry with immutable historical versions and tenant tombstones.
 *
 * <p>Every mutation replaces one immutable {@link RegistryState} through an atomic CAS update.
 * Readers therefore observe either the complete old state or the complete new state, never a
 * partially copied history/active pair. Registering a profile explicitly activates that
 * `(scope, profileId)` pointer, including when an older historical version is re-registered.
 * Re-registering the same `(scope, profileId, version)` with the same v3 fingerprint is
 * idempotent and retains the original history entry; a different fingerprint is rejected.
 *
 * @author kongweiguang
 */
public final class InMemoryRunProfileRegistry implements RunProfileResolver {
    private final AtomicReference<RegistryState> state =
            new AtomicReference<>(RegistryState.empty());

    /** Registers and activates a global profile while retaining all prior versions. */
    public void register(RunProfile profile) {
        registerInternal(null, profile);
    }

    /** Registers and activates a tenant profile, clearing any tombstone for that profile id. */
    public void registerForTenant(String tenantId, RunProfile profile) {
        RunProfile.requireNonBlank(tenantId, "tenantId");
        registerInternal(tenantId, profile);
    }

    /** Revokes the global active pointer but retains global history for pinned recovery lookups. */
    public void remove(String profileId) {
        RunProfile.requireNonBlank(profileId, "profileId");
        state.updateAndGet(current -> {
            if (!current.globalActive.containsKey(profileId)) {
                return current;
            }
            Map<String, RunProfile> active = new LinkedHashMap<>(current.globalActive);
            active.remove(profileId);
            return new RegistryState(current.globalHistory, active, current.tenants);
        });
    }

    /**
     * Revokes a tenant active pointer and records an explicit tombstone.
     *
     * <p>The tombstone prevents fallback to a global active profile. Tenant history is retained
     * for audit and fingerprint-pinned historical lookups.
     */
    public void removeForTenant(String tenantId, String profileId) {
        RunProfile.requireNonBlank(tenantId, "tenantId");
        RunProfile.requireNonBlank(profileId, "profileId");
        state.updateAndGet(current -> {
            TenantState previous = current.tenants.get(tenantId);
            TenantState tenant = previous == null ? TenantState.empty() : previous;
            if (tenant.tombstones.contains(profileId) && !tenant.active.containsKey(profileId)) {
                return current;
            }
            Map<String, RunProfile> active = new LinkedHashMap<>(tenant.active);
            active.remove(profileId);
            Set<String> tombstones = new LinkedHashSet<>(tenant.tombstones);
            tombstones.add(profileId);
            Map<String, TenantState> tenants = new LinkedHashMap<>(current.tenants);
            tenants.put(
                    tenantId,
                    new TenantState(tenant.history, active, tombstones));
            return new RegistryState(current.globalHistory, current.globalActive, tenants);
        });
    }

    /**
     * Finds the active profile using tenant-first resolution.
     *
     * <p>A tenant active entry wins, a tenant tombstone returns empty without consulting global
     * state, and only an unrestricted tenant miss falls back to the global active pointer.
     */
    public Optional<RunProfile> findActive(SessionKey sessionKey, String profileId) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        RunProfile.requireNonBlank(profileId, "profileId");
        RegistryState snapshot = state.get();
        TenantState tenant = snapshot.tenants.get(sessionKey.tenantId());
        if (tenant != null) {
            RunProfile active = tenant.active.get(profileId);
            if (active != null) {
                return Optional.of(active);
            }
            if (tenant.tombstones.contains(profileId)) {
                return Optional.empty();
            }
        }
        return Optional.ofNullable(snapshot.globalActive.get(profileId));
    }

    /** Delegates active SPI resolution to the same tenant-first lookup as {@link #findActive}. */
    @Override
    public Optional<RunProfile> resolve(SessionKey sessionKey, String profileId) {
        return findActive(sessionKey, profileId);
    }

    /**
     * Finds an exact historical version by v2 or v3 fingerprint, independently of active revocation.
     *
     * <p>Tenant history is checked first. If it has no match and no tenant active entry overrides
     * the id, global history is checked as well; this preserves the pinned global version for
     * audit/recovery diagnostics even when a tenant tombstone makes ordinary {@link #resolve}
     * fail closed. A tenant active override never falls through to global history.
     */
    @Override
    public Optional<RunProfile> resolveForRecovery(
            SessionKey sessionKey,
            String profileId,
            String version,
            String expectedFingerprint) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        RunProfile.requireNonBlank(profileId, "profileId");
        RunProfile.requireNonBlank(version, "version");
        RunProfile.requireNonBlank(expectedFingerprint, "expectedFingerprint");
        RegistryState snapshot = state.get();
        VersionKey key = new VersionKey(profileId, version);
        TenantState tenant = snapshot.tenants.get(sessionKey.tenantId());
        if (tenant != null) {
            Optional<RunProfile> tenantMatch = matching(tenant.history, key, expectedFingerprint);
            if (tenantMatch.isPresent()) {
                return tenantMatch;
            }
            if (tenant.active.containsKey(profileId)) {
                return Optional.empty();
            }
        }
        return matching(snapshot.globalHistory, key, expectedFingerprint);
    }

    /** Registers one global or tenant entry inside a single atomic state transformation. */
    private void registerInternal(String tenantId, RunProfile profile) {
        Objects.requireNonNull(profile, "profile");
        String fingerprint = RunFingerprints.profile(profile);
        state.updateAndGet(current -> {
            VersionKey key = new VersionKey(profile.id(), profile.version());
            if (tenantId == null) {
                Map<VersionKey, VersionEntry> history =
                        new LinkedHashMap<>(current.globalHistory);
                VersionEntry entry = registeredEntry(history, key, profile, fingerprint);
                history.put(key, entry);
                Map<String, RunProfile> active = new LinkedHashMap<>(current.globalActive);
                active.put(profile.id(), entry.profile());
                return new RegistryState(history, active, current.tenants);
            }

            TenantState previous = current.tenants.get(tenantId);
            TenantState tenant = previous == null ? TenantState.empty() : previous;
            Map<VersionKey, VersionEntry> history = new LinkedHashMap<>(tenant.history);
            VersionEntry entry = registeredEntry(history, key, profile, fingerprint);
            history.put(key, entry);
            Map<String, RunProfile> active = new LinkedHashMap<>(tenant.active);
            active.put(profile.id(), entry.profile());
            Set<String> tombstones = new LinkedHashSet<>(tenant.tombstones);
            tombstones.remove(profile.id());
            Map<String, TenantState> tenants = new LinkedHashMap<>(current.tenants);
            tenants.put(tenantId, new TenantState(history, active, tombstones));
            return new RegistryState(current.globalHistory, current.globalActive, tenants);
        });
    }

    /** Returns the existing identical entry or inserts a new one, rejecting fingerprint reuse. */
    private static VersionEntry registeredEntry(
            Map<VersionKey, VersionEntry> history,
            VersionKey key,
            RunProfile profile,
            String fingerprint) {
        VersionEntry existing = history.get(key);
        if (existing == null) {
            return new VersionEntry(profile, fingerprint);
        }
        if (!existing.fingerprint().equals(fingerprint)) {
            throw JaException.invalidArgument(
                    "Profile '" + key.profileId() + "' version '" + key.version()
                            + "' is already registered with a different fingerprint");
        }
        return existing;
    }

    /** Returns a history entry only when its profile matches either supported fingerprint version. */
    private static Optional<RunProfile> matching(
            Map<VersionKey, VersionEntry> history,
            VersionKey key,
            String expectedFingerprint) {
        VersionEntry entry = history.get(key);
        if (entry == null || !RunFingerprints.matches(entry.profile(), expectedFingerprint)) {
            return Optional.empty();
        }
        return Optional.of(entry.profile());
    }

    /**
     * Immutable root snapshot containing global and tenant state.
     *
     * @author kongweiguang
     */
    private record RegistryState(
            Map<VersionKey, VersionEntry> globalHistory,
            Map<String, RunProfile> globalActive,
            Map<String, TenantState> tenants) {
        private RegistryState {
            globalHistory = Map.copyOf(globalHistory);
            globalActive = Map.copyOf(globalActive);
            tenants = Map.copyOf(tenants);
        }

        private static RegistryState empty() {
            return new RegistryState(Map.of(), Map.of(), Map.of());
        }
    }

    /**
     * Immutable tenant history, active pointers, and explicit revocation tombstones.
     *
     * @author kongweiguang
     */
    private record TenantState(
            Map<VersionKey, VersionEntry> history,
            Map<String, RunProfile> active,
            Set<String> tombstones) {
        private TenantState {
            history = Map.copyOf(history);
            active = Map.copyOf(active);
            tombstones = Set.copyOf(tombstones);
        }

        private static TenantState empty() {
            return new TenantState(Map.of(), Map.of(), Set.of());
        }
    }

    /**
     * Immutable historical version identity within one scope.
     *
     * @author kongweiguang
     */
    private record VersionKey(String profileId, String version) {
        private VersionKey {
            Objects.requireNonNull(profileId, "profileId");
            Objects.requireNonNull(version, "version");
        }
    }

    /**
     * Immutable profile/fingerprint pair retained for historical resolution.
     *
     * @author kongweiguang
     */
    private record VersionEntry(RunProfile profile, String fingerprint) {
        private VersionEntry {
            Objects.requireNonNull(profile, "profile");
            RunProfile.requireNonBlank(fingerprint, "fingerprint");
        }
    }
}
