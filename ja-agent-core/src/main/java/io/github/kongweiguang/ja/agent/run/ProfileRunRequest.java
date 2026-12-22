/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.run;

import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable request starting a run that inherits its registered profile's default output contract.
 *
 * <p>Keeping profile-default contract resolution separate from {@link RunRequest} avoids unsafe
 * generic casts when the contract type is determined only by the server-registered profile.
 *
 * @author kongweiguang
 * @param message initiating user message
 * @param operationKey idempotency key scoping duplicate start protection
 * @param profileId optional registered run profile identifier; {@code null} uses the default profile
 * @param options per-run narrowing options; defaults to {@link RunOptions#empty()} when {@code null}
 */
public record ProfileRunRequest(
        UserMessage message,
        String operationKey,
        String profileId,
        RunOptions options) {
    /** Validates required message and idempotency key and normalizes absent options. */
    public ProfileRunRequest {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(operationKey, "operationKey");
        if (operationKey.isBlank()) {
            throw new IllegalArgumentException("operationKey cannot be blank");
        }
        if (profileId != null && profileId.isBlank()) {
            throw new IllegalArgumentException("profileId cannot be blank when provided");
        }
        options = options == null ? RunOptions.empty() : options;
    }

    /** Creates a profile-default run request from plain text with a generated operation key. */
    public static ProfileRunRequest of(String text) {
        return of(UserMessage.text(text));
    }

    /** Creates a profile-default run request from a user message with a generated operation key. */
    public static ProfileRunRequest of(UserMessage message) {
        return new ProfileRunRequest(
                message, UUID.randomUUID().toString(), null, RunOptions.empty());
    }

    /** Creates a profile-default run request targeting an explicit registered profile. */
    public static ProfileRunRequest of(String profileId, UserMessage message) {
        return new ProfileRunRequest(
                message, UUID.randomUUID().toString(), profileId, RunOptions.empty());
    }

    /** Returns a mutable builder for constructing immutable {@link ProfileRunRequest} instances. */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Fluent builder for {@link ProfileRunRequest}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private UserMessage message;
        private String operationKey;
        private String profileId;
        private RunOptions options;

        private Builder() {
        }

        /** Sets the initiating user message. */
        public Builder message(UserMessage message) {
            this.message = message;
            return this;
        }

        /** Sets the initiating user message from plain text. */
        public Builder text(String text) {
            this.message = UserMessage.text(text);
            return this;
        }

        /** Sets the explicit idempotency operation key. */
        public Builder operationKey(String operationKey) {
            this.operationKey = operationKey;
            return this;
        }

        /** Sets the optional registered profile identifier. */
        public Builder profileId(String profileId) {
            this.profileId = profileId;
            return this;
        }

        /** Sets the optional per-run narrowing options. */
        public Builder options(RunOptions options) {
            this.options = options;
            return this;
        }

        /** Builds an immutable request, generating a random operation key when omitted. */
        public ProfileRunRequest build() {
            String resolvedKey = operationKey == null ? UUID.randomUUID().toString() : operationKey;
            return new ProfileRunRequest(message, resolvedKey, profileId, options);
        }
    }
}
