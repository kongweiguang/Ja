/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.util.Objects;

/**
 * Describes the summary and first retained entry at an append-only compaction boundary.
 *
 * @author kongweiguang
 * @param firstKeptEntryId first active-path entry retained after the summary
 * @param summary replacement background text
 * @param tokensBefore estimated tokens before compaction
 * @param tokensAfter estimated tokens after compaction
 */
public record CompactionPayload(
        String firstKeptEntryId, String summary, long tokensBefore, long tokensAfter) {
    /** Rejects incomplete boundaries and negative token accounting. */
    public CompactionPayload {
        Objects.requireNonNull(firstKeptEntryId, "firstKeptEntryId");
        Objects.requireNonNull(summary, "summary");
        if (tokensBefore < 0 || tokensAfter < 0) {
            throw new IllegalArgumentException("Token counts cannot be negative");
        }
    }

    /** Encodes this boundary without introducing a storage codec dependency. */
    public JsonObject toJson() {
        return JsonObject.builder()
                .put("firstKeptEntryId", firstKeptEntryId)
                .put("summary", summary)
                .put("tokensBefore", tokensBefore)
                .put("tokensAfter", tokensAfter)
                .build();
    }

    /** Decodes and validates a persisted compaction boundary. */
    public static CompactionPayload fromJson(JsonValue value) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("Compaction payload must be a JSON object");
        }
        try {
            return new CompactionPayload(
                    requiredString(object, "firstKeptEntryId"),
                    requiredString(object, "summary"),
                    requiredLong(object, "tokensBefore"),
                    requiredLong(object, "tokensAfter"));
        } catch (IllegalArgumentException error) {
            throw JaException.protocolError("Invalid compaction payload: " + error.getMessage(), error);
        }
    }

    /** Reads a required string field at the persistence trust boundary. */
    private static String requiredString(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonString string)) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        return string.value();
    }

    /** Reads an exact long field at the persistence trust boundary. */
    private static long requiredLong(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonNumber number)) {
            throw new IllegalArgumentException(name + " must be a number");
        }
        return number.value().longValueExact();
    }
}
