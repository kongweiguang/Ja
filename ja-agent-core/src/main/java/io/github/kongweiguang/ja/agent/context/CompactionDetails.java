/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.context;

import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonNumber;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.Usage;

/**
 * Optional versioned telemetry and provenance metadata stored alongside a {@link CompactionPayload}.
 *
 * <p>All fields beyond basic counters are optional when decoding so future or partially populated
 * persisted rows remain readable without breaking session replay.
 *
 * @author kongweiguang
 * @param version schema version of this metadata object
 * @param trigger compaction trigger name (e.g. {@code MANUAL}, {@code THRESHOLD}, {@code OVERFLOW})
 * @param strategy summarization strategy identifier
 * @param previousCompactionId prior compaction entry id chained into this summary, if any
 * @param splitTurn whether this compaction split an oversized turn
 * @param removedMessages number of message entries replaced by the summary
 * @param retainedMessages number of message entries retained verbatim before the boundary
 * @param estimateSource provenance name for token accounting
 * @param durationMillis wall-clock duration of the compaction attempt in milliseconds
 * @param customInstructions optional custom instructions applied during summarization
 * @param summaryUsage optional token usage consumed by model-backed summarization
 */
public record CompactionDetails(
        int version,
        String trigger,
        String strategy,
        String previousCompactionId,
        boolean splitTurn,
        int removedMessages,
        int retainedMessages,
        String estimateSource,
        long durationMillis,
        String customInstructions,
        Usage summaryUsage) {
    /** Current serialized schema version for compaction details metadata. */
    public static final int CURRENT_VERSION = 2;

    /** Rejects impossible versions and negative counts or durations. */
    public CompactionDetails {
        if (version < 1) {
            throw new IllegalArgumentException("version must be at least 1");
        }
        if (removedMessages < 0) {
            throw new IllegalArgumentException("removedMessages cannot be negative");
        }
        if (retainedMessages < 0) {
            throw new IllegalArgumentException("retainedMessages cannot be negative");
        }
        if (durationMillis < 0L) {
            throw new IllegalArgumentException("durationMillis cannot be negative");
        }
    }

    /** Encodes populated metadata fields, omitting absent optional values for compact logs. */
    public JsonObject toJson() {
        JsonObject.Builder builder = JsonObject.builder()
                .put("version", version)
                .put("splitTurn", splitTurn)
                .put("removedMessages", removedMessages)
                .put("retainedMessages", retainedMessages)
                .put("durationMillis", durationMillis);
        putOptional(builder, "trigger", trigger);
        putOptional(builder, "strategy", strategy);
        putOptional(builder, "previousCompactionId", previousCompactionId);
        putOptional(builder, "estimateSource", estimateSource);
        putOptional(builder, "customInstructions", customInstructions);
        if (summaryUsage != null) {
            builder.put("summaryUsage", MessageCodec.usageToJson(summaryUsage));
        }
        return builder.build();
    }

    /** Decodes metadata tolerantly while rejecting malformed non-null field types. */
    public static CompactionDetails fromJson(JsonValue value) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("Compaction details must be a JSON object");
        }
        try {
            int version = optionalInt(object, "version", CURRENT_VERSION);
            String trigger = optionalString(object, "trigger");
            String strategy = optionalString(object, "strategy");
            String previousCompactionId = optionalString(object, "previousCompactionId");
            boolean splitTurn = optionalBoolean(object, "splitTurn", false);
            int removedMessages = optionalInt(object, "removedMessages", 0);
            int retainedMessages = optionalInt(object, "retainedMessages", 0);
            String estimateSource = optionalString(object, "estimateSource");
            long durationMillis = optionalLong(object, "durationMillis", 0L);
            String customInstructions = optionalString(object, "customInstructions");
            Usage summaryUsage = optionalUsage(object, "summaryUsage");
            return new CompactionDetails(
                    version,
                    trigger,
                    strategy,
                    previousCompactionId,
                    splitTurn,
                    removedMessages,
                    retainedMessages,
                    estimateSource,
                    durationMillis,
                    customInstructions,
                    summaryUsage);
        } catch (JaException error) {
            throw error;
        } catch (IllegalArgumentException | ArithmeticException error) {
            throw JaException.protocolError(
                    "Invalid compaction details: " + error.getMessage(), error);
        }
    }

    /** Writes an optional string field only when non-null. */
    private static void putOptional(JsonObject.Builder builder, String name, String value) {
        if (value != null) {
            builder.put(name, value);
        }
    }

    /** Reads an optional string, treating missing and JSON null values as null. */
    private static String optionalString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw new IllegalArgumentException(name + " must be a string");
    }

    /** Reads an optional boolean field with a fallback for absent or null values. */
    private static boolean optionalBoolean(JsonObject object, String name, boolean fallback) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return fallback;
        }
        if (value instanceof JsonBoolean bool) {
            return bool.value();
        }
        throw new IllegalArgumentException(name + " must be a boolean");
    }

    /** Reads an optional exact int field with a fallback for absent or null values. */
    private static int optionalInt(JsonObject object, String name, int fallback) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return fallback;
        }
        if (value instanceof JsonNumber number) {
            return number.value().intValueExact();
        }
        throw new IllegalArgumentException(name + " must be an integer");
    }

    /** Reads an optional exact long field with a fallback for absent or null values. */
    private static long optionalLong(JsonObject object, String name, long fallback) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return fallback;
        }
        if (value instanceof JsonNumber number) {
            return number.value().longValueExact();
        }
        throw new IllegalArgumentException(name + " must be an integer");
    }

    /** Reads an optional nested usage object when present. */
    private static Usage optionalUsage(JsonObject object, String name) {
        JsonValue value = object.get(name);
        if (value == null || value instanceof JsonNull) {
            return null;
        }
        if (value instanceof JsonObject usageObject) {
            return MessageCodec.usageFromJson(usageObject);
        }
        throw new IllegalArgumentException(name + " must be an object");
    }
}
