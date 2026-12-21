/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;

/**
 * Read-side callback which materializes an attachment reference back into model-ready content.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface AttachmentResolver {
    /**
     * Loads and validates the binary payload referenced by persisted message history.
     *
     * @param reference persisted attachment metadata reference
     * @return materialized inline attachment content
     */
    AttachmentContent resolve(AttachmentRef reference);
}
