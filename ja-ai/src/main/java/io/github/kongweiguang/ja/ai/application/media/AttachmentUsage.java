/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Aggregated attachment consumption for one validated model request.
 *
 * <p>The record deliberately tracks both decoded byte volume and the base64 encoded volume that will
 * be placed on the wire, because request budgets and transport sizing are constrained by different
 * numbers. Negative values are rejected so downstream accounting never has to defend against
 * impossible usage snapshots.
 *
 * @author kongweiguang
 * @param count total number of attachments accepted for the request
 * @param decodedBytes total raw decoded bytes across all accepted attachments
 * @param encodedBytes total base64 character/byte length across all accepted attachments
 */
public record AttachmentUsage(int count, long decodedBytes, long encodedBytes) {
    /** Enforces non-negative accounting invariants at construction time. */
    public AttachmentUsage {
        if (count < 0) {
            throw JaException.invalidArgument("attachment count must not be negative");
        }
        if (decodedBytes < 0) {
            throw JaException.invalidArgument("attachment decodedBytes must not be negative");
        }
        if (encodedBytes < 0) {
            throw JaException.invalidArgument("attachment encodedBytes must not be negative");
        }
    }
}
