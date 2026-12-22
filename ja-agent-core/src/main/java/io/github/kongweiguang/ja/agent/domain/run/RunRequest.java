/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable admission request starting a plain-text or structured-output run.
 *
 * <p>The canonical constructor enforces a non-blank {@code operationKey} so idempotency bindings
 * are always explicit at the domain boundary; factory methods and {@link Builder#build()} generate
 * a random UUID only when no key is supplied.
 *
 * @author kongweiguang
 * @param message user message initiating the run
 * @param operationKey idempotency key scoping duplicate start protection
 * @param profileId optional registered run profile identifier; {@code null} uses the default profile
 * @param options per-run narrowing options; defaults to {@link RunOptions#empty()} when {@code null}
 * @param output optional structured output contract; {@code null} produces plain text
 * @param <T> decoded terminal output type
 */
public record RunRequest<T>(
        UserMessage message,
        String operationKey,
        String profileId,
        RunOptions options,
        OutputContract<T> output) {
    /** Validates required message and idempotency key and normalizes absent options. */
    public RunRequest {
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

    /** Creates a plain-text run request from raw text with a generated operation key. */
    public static RunRequest<String> of(String text) {
        return of(UserMessage.text(text));
    }

    /** Creates a plain-text run request from a user message with a generated operation key. */
    public static RunRequest<String> of(UserMessage message) {
        return new RunRequest<>(
                message, UUID.randomUUID().toString(), null, RunOptions.empty(), null);
    }

    /** Creates a structured-output run request with a generated operation key. */
    public static <T> RunRequest<T> of(UserMessage message, OutputContract<T> output) {
        return new RunRequest<>(
                message, UUID.randomUUID().toString(), null, RunOptions.empty(), output);
    }

    /** Returns a mutable builder for constructing immutable {@link RunRequest} instances. */
    public static <T> Builder<T> builder() {
        return new Builder<>();
    }

    /**
     * Fluent builder for {@link RunRequest}.
     *
     * @param <T> decoded terminal output type
     */
    public static final class Builder<T> {
        private UserMessage message;
        private String operationKey;
        private String profileId;
        private RunOptions options;
        private OutputContract<T> output;

        private Builder() {
        }

        /** Sets the initiating user message. */
        public Builder<T> message(UserMessage message) {
            this.message = message;
            return this;
        }

        /** Sets the initiating user message from plain text. */
        public Builder<T> text(String text) {
            this.message = UserMessage.text(text);
            return this;
        }

        /** Sets the explicit idempotency operation key. */
        public Builder<T> operationKey(String operationKey) {
            this.operationKey = operationKey;
            return this;
        }

        /** Sets the optional registered profile identifier. */
        public Builder<T> profileId(String profileId) {
            this.profileId = profileId;
            return this;
        }

        /** Sets the optional per-run narrowing options. */
        public Builder<T> options(RunOptions options) {
            this.options = options;
            return this;
        }

        /** Sets the optional structured output contract. */
        public Builder<T> output(OutputContract<T> output) {
            this.output = output;
            return this;
        }

        /** Builds an immutable request, generating a random operation key when omitted. */
        public RunRequest<T> build() {
            String resolvedKey = operationKey == null ? UUID.randomUUID().toString() : operationKey;
            return new RunRequest<>(message, resolvedKey, profileId, options, output);
        }
    }
}
