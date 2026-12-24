/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import java.util.Objects;
import java.util.Optional;

/**
 * Service-provider interface for resolving active and historically pinned run profiles.
 *
 * <p>{@link Optional#empty()} means the profile is definitively absent or revoked. Transient
 * backend failures must instead throw a retryable {@code JaException}; callers must be able to
 * distinguish a permanent revocation from a temporary registry outage and must never convert the
 * latter into an allow-all fallback.
 *
 * @author kongweiguang
 */
public interface RunProfileResolver {
    /** Resolves the currently active profile for a session and profile identifier. */
    Optional<RunProfile> resolve(SessionKey sessionKey, String profileId);

    /**
     * Resolves a profile only when its version and expected v2/v3 fingerprint still match.
     *
     * <p>Implementations with historical storage may override this method to inspect retained
     * versions; the default deliberately checks only the active resolution result.
     */
    default Optional<RunProfile> resolveForRecovery(
            SessionKey sessionKey,
            String profileId,
            String version,
            String expectedFingerprint) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        RunProfile.requireNonBlank(profileId, "profileId");
        RunProfile.requireNonBlank(version, "version");
        RunProfile.requireNonBlank(expectedFingerprint, "expectedFingerprint");
        return resolve(sessionKey, profileId)
                .filter(profile -> version.equals(profile.version())
                        && RunFingerprints.matches(profile, expectedFingerprint));
    }
}
