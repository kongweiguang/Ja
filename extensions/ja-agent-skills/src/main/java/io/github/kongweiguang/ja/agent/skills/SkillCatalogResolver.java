/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills;

import io.github.kongweiguang.ja.agent.session.SessionKey;

/**
 * Resolves the tenant-isolated {@link SkillCatalog} backing one session.
 *
 * <p>Implementations must return a non-null catalog for every accepted session key. Returning
 * {@code null} is treated as a fail-closed error so runtime callers never silently fall back to
 * another tenant's catalog.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface SkillCatalogResolver {
    /** Returns the non-null skill catalog visible to the supplied session key. */
    SkillCatalog resolve(SessionKey sessionKey);
}
