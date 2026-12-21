/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Canonical domain codec for durable run continuations.
 *
 * <p>Both JSONL and JDBC checkpoint transactions call this codec with a session-scoped
 * {@link AttachmentWriter}. Pending steering/follow-up attachments therefore become durable
 * references in the same transaction instead of reintroducing inline Base64 into checkpoint JSON.
 *
 * @author kongweiguang
 */
public final class RunContinuationCodec {
    private RunContinuationCodec() {
    }

    /** Encodes one continuation, optionally externalizing queue attachments through a writer. */
    public static JsonObject toJson(RunContinuation continuation, AttachmentWriter writer) {
        Objects.requireNonNull(continuation, "continuation");
        List<JsonValue> steering = new ArrayList<>();
        continuation.pendingSteering()
                .forEach(message -> steering.add(MessageCodec.toJson(message, writer)));
        List<JsonValue> followUps = new ArrayList<>();
        continuation.pendingFollowUps()
                .forEach(message -> followUps.add(MessageCodec.toJson(message, writer)));
        return JsonObject.builder()
                .put("runId", continuation.runId())
                .put("operationKey", nullable(continuation.operationKey()))
                .put("firstEntryId", nullable(continuation.firstEntryId()))
                .put("turnIndex", continuation.turnIndex())
                .put("totalUsage", MessageCodec.usageToJson(continuation.totalUsage()))
                .put("activeDuration", continuation.activeDuration().toString())
                .put("routeFingerprint", continuation.routeFingerprint())
                .put("thinkingLevel", continuation.thinkingLevel().name())
                .put("outputContractId", nullable(continuation.outputContractId()))
                .put("outputContractFingerprint", nullable(continuation.outputContractFingerprint()))
                .put("correctionAttempts", continuation.correctionAttempts())
                .put("subRunDepth", continuation.subRunDepth())
                .put("effectiveStrategy", continuation.effectiveStrategy() == null
                        ? JsonNull.INSTANCE
                        : new JsonString(continuation.effectiveStrategy().name()))
                .put("nativeFallbackUsed", continuation.nativeFallbackUsed())
                .put("pendingSteering", JsonArray.of(steering))
                .put("pendingFollowUps", JsonArray.of(followUps))
                .build();
    }

    /** Encodes one continuation without an attachment writer for legacy inline-only callers. */
    public static JsonObject toJson(RunContinuation continuation) {
        return toJson(continuation, null);
    }

    /** Decodes one continuation and resolves externalized queue attachments when supplied. */
    public static RunContinuation fromJson(JsonValue value, AttachmentResolver resolver) {
        JsonObject object = requireObject(value, "runContinuation");
        try {
            String strategy = nullableString(object, "effectiveStrategy");
            OutputStrategyMode effectiveStrategy =
                    strategy == null ? null : OutputStrategyMode.valueOf(strategy);
            boolean nativeFallbackUsed = object.get("nativeFallbackUsed") instanceof JsonBoolean bool
                    ? bool.value()
                    : false;
            return new RunContinuation(
                    requiredString(object, "runId"),
                    nullableString(object, "operationKey"),
                    nullableString(object, "firstEntryId"),
                    requiredInt(object, "turnIndex"),
                    MessageCodec.usageFromJson(requireObject(object.get("totalUsage"), "totalUsage")),
                    Duration.parse(requiredString(object, "activeDuration")),
                    requiredString(object, "routeFingerprint"),
                    ThinkingLevel.valueOf(requiredString(object, "thinkingLevel")),
                    nullableString(object, "outputContractId"),
                    nullableString(object, "outputContractFingerprint"),
                    requiredInt(object, "correctionAttempts"),
                    requiredInt(object, "subRunDepth"),
                    userMessagesFromJson(
                            requireArray(object.get("pendingSteering"), "pendingSteering"), resolver),
                    userMessagesFromJson(
                            requireArray(object.get("pendingFollowUps"), "pendingFollowUps"), resolver),
                    effectiveStrategy,
                    nativeFallbackUsed);
        } catch (JaException error) {
            throw error;
        } catch (RuntimeException error) {
            throw JaException.protocolError("Invalid run continuation", error);
        }
    }

    /** Decodes one legacy continuation containing inline attachment payloads only. */
    public static RunContinuation fromJson(JsonValue value) {
        return fromJson(value, null);
    }

    /** Decodes a pending queue array and requires every entry to be a user message. */
    private static List<UserMessage> userMessagesFromJson(
            JsonArray array, AttachmentResolver resolver) {
        List<UserMessage> messages = new ArrayList<>();
        for (JsonValue value : array.values()) {
            Message message = MessageCodec.fromJson(value, resolver);
            if (!(message instanceof UserMessage user)) {
                throw JaException.protocolError("Pending queue entry is not a user message");
            }
            messages.add(user);
        }
        return List.copyOf(messages);
    }

    /** Reads a required object field. */
    private static JsonObject requireObject(JsonValue value, String name) {
        if (!(value instanceof JsonObject object)) {
            throw JaException.protocolError("Expected object field: " + name);
        }
        return object;
    }

    /** Reads a required array field. */
    private static JsonArray requireArray(JsonValue value, String name) {
        if (!(value instanceof JsonArray array)) {
            throw JaException.protocolError("Expected array field: " + name);
        }
        return array;
    }

    /** Reads a required string field. */
    private static String requiredString(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonString string)) {
            throw JaException.protocolError("Expected string field: " + name);
        }
        return string.value();
    }

    /** Reads a nullable string field. */
    private static String nullableString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value == null || value instanceof JsonNull ? null : requiredString(object, name);
    }

    /** Reads an exact integer field. */
    private static int requiredInt(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonNumber number)) {
            throw JaException.protocolError("Expected numeric field: " + name);
        }
        try {
            return number.value().intValueExact();
        } catch (ArithmeticException error) {
            throw JaException.protocolError("Integer field overflow: " + name, error);
        }
    }

    /** Converts a nullable string to its JSON representation. */
    private static JsonValue nullable(String value) {
        return value == null ? JsonNull.INSTANCE : new JsonString(value);
    }
}
