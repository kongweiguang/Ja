/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuationCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Atomic post-tool recovery marker stored as a custom entry with batch completion.
 *
 * <p>The marker is created by the store inside the same transaction as tool results and the
 * {@code COMPLETED} batch transition. Queue attachments are encoded through the supplied scoped
 * writer, so the checkpoint never needs a second append or an inline-Base64 fallback.
 *
 * @author kongweiguang
 */
public final class PostToolCheckpoint {
    /** Durable payload discriminator used by recovery scans. */
    public static final String KIND = "ja.run_post_tool_checkpoint";

    private PostToolCheckpoint() {
    }

    /**
     * Creates the next custom entry for an atomic completion transaction.
     *
     * @param key full session identity
     * @param continuation advanced continuation captured after tool execution
     * @param parentId tip after the tool-result entries
     * @param revision session revision immediately after the tool-result entries
     * @param createdAt commit timestamp
     * @param writer session-scoped attachment externalization boundary
     */
    public static SessionEntry create(
            SessionKey key,
            RunContinuation continuation,
            String parentId,
            long revision,
            Instant createdAt,
            AttachmentWriter writer) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(continuation, "continuation");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(writer, "writer");
        JsonObject payload = JsonObject.builder()
                .put("kind", KIND)
                .put("runId", continuation.runId())
                .put("continuation", RunContinuationCodec.toJson(continuation, writer))
                .build();
        return new SessionEntry(
                UUID.randomUUID().toString(),
                key.sessionId(),
                parentId,
                revision,
                EntryType.CUSTOM,
                payload,
                createdAt);
    }

    /** Reads a matching checkpoint and resolves any externalized pending-queue attachments. */
    public static Optional<RunContinuation> read(
            SessionEntry entry, String runId, AttachmentResolver resolver) {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(runId, "runId");
        if (entry.type() != EntryType.CUSTOM
                || !(entry.payload() instanceof JsonObject object)
                || !KIND.equals(stringField(object, "kind"))
                || !runId.equals(stringField(object, "runId"))) {
            return Optional.empty();
        }
        JsonValue continuation = object.get("continuation");
        if (continuation == null) {
            return Optional.empty();
        }
        return Optional.of(RunContinuationCodec.fromJson(continuation, resolver));
    }

    /** Reads a nullable string discriminator without exposing arbitrary payload values. */
    private static String stringField(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value instanceof JsonString string ? string.value() : null;
    }
}
