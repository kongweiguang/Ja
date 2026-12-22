/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import java.util.List;

/**
 * Strategy for ordering primary and fallback model routes before dispatch.
 *
 * <p>Implementations stay pure and stateless with respect to stream emission; callers enforce the
 * zero-visible-output boundary before advancing to the next returned candidate.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ModelRouter {
    /**
     * Selects an ordered list of candidate models starting from the primary route.
     *
     * @param primary primary model route
     * @param fallbacks optional fallback routes
     * @return immutable ordered candidate list
     */
    List<ModelRef> selectCandidates(ModelRef primary, List<ModelRef> fallbacks);
}
