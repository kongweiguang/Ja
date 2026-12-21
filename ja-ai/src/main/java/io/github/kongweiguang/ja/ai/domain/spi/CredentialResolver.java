/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import java.util.Optional;

/**
 * Credential lookup port; only the resolved secret crosses this boundary and is never logged.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface CredentialResolver {
    /** Resolves a credential id, returning empty when no credential is configured. */
    Optional<String> resolve(String credentialId);
}
