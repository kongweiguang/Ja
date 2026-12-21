/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;

/**
 * Persistence callback which stores an inline attachment payload and returns its durable reference.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface AttachmentWriter {
    /**
     * Persists one attachment or collects it into the pending transaction batch.
     *
     * @param content inline attachment payload
     * @return durable attachment reference encoded in message history
     */
    AttachmentRef write(AttachmentContent content);
}
