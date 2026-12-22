/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import java.util.List;
import java.util.Objects;

/**
 * Plugable token-estimation port used for compaction decisions rather than billing.
 *
 * @author kongweiguang
 */
public interface TokenEstimator {
    /** Estimates tokens in arbitrary text. */
    long estimateText(String text);

    /** Estimates one message including role and content-block overhead. */
    long estimate(Message message);

    /** Estimates an ordered message list. */
    default long estimateMessages(List<? extends Message> messages) {
        long tokens = 0L;
        for (Message message : messages) {
            tokens = Math.addExact(tokens, estimate(message));
        }
        return tokens;
    }

    /** Estimates a tool declaration including its schema. */
    default long estimateTool(ToolDefinition definition) {
        return Math.addExact(
                estimateText(definition.name() + definition.description() + definition.parameters()),
                4L);
    }

    /** Estimates a persisted attachment reference from metadata without loading binary payloads. */
    default long estimateAttachmentRef(AttachmentRef reference) {
        Objects.requireNonNull(reference, "reference");
        return 256L;
    }
}
