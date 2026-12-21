/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.domain;

import java.util.List;
import java.util.Optional;

/**
 * Open strategy port for skill discovery and on-demand document loading.
 *
 * @author kongweiguang
 */
public interface SkillSource {
    /** Returns the stable source identity used in descriptors and diagnostics. */
    String sourceId();

    /** Returns the source priority; larger values win name collisions. */
    default int priority() {
        return 0;
    }

    /** Lists directory metadata while reporting recoverable problems through diagnostics. */
    List<SkillDescriptor> list(List<SkillDiagnostic> diagnostics);

    /** Loads one complete document by validated skill name. */
    Optional<SkillDocument> load(String name);
}
