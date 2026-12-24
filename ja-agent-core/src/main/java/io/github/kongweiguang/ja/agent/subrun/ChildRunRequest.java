/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;

import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.Objects;

/**
 * Caller request describing one child run's profile, task, context inheritance, output contract,
 * and optional idempotency identity.
 *
 * @author kongweiguang
 * @param profileId optional pre-registered profile id; blank values normalize to null
 * @param task required initial user task for the child run
 * @param backgroundSummary optional trimmed background summary; blank values normalize to null
 * @param inheritContext whether the child starts from a frozen snapshot of parent context
 * @param output optional structured output contract governing the child's terminal value
 * @param operationKey optional caller idempotency key; null retains one-shot spawn behavior
 * @param <T> decoded terminal output type
 */
public record ChildRunRequest<T>(
        String profileId,
        UserMessage task,
        String backgroundSummary,
        boolean inheritContext,
        OutputContract<T> output,
        String operationKey) {
    /** Requires a task and normalizes blank optional strings so empty hints never persist. */
    public ChildRunRequest {
        profileId = normalizeOptional(profileId);
        Objects.requireNonNull(task, "task");
        backgroundSummary = normalizeOptional(backgroundSummary);
        operationKey = normalizeOptional(operationKey);
    }

    /** Retains the original five-argument constructor for one-shot child spawns. */
    public ChildRunRequest(
            String profileId,
            UserMessage task,
            String backgroundSummary,
            boolean inheritContext,
            OutputContract<T> output) {
        this(profileId, task, backgroundSummary, inheritContext, output, null);
    }

    /** Creates an inheriting child request from plain task text. */
    public static ChildRunRequest<String> of(String task) {
        return new ChildRunRequest<>(
                null, UserMessage.text(Objects.requireNonNull(task, "task")), null, true, null);
    }

    /** Creates an inheriting child request from a prepared user message. */
    public static ChildRunRequest<String> of(UserMessage task) {
        return new ChildRunRequest<>(null, task, null, true, null);
    }

    /** Creates a context-isolated child request from plain task text. */
    public static ChildRunRequest<String> isolated(String task) {
        return new ChildRunRequest<>(
                null, UserMessage.text(Objects.requireNonNull(task, "task")), null, false, null);
    }

    /** Creates an inheriting child request targeting an explicit pre-registered profile. */
    public static ChildRunRequest<String> withProfile(String profileId, String task) {
        if (profileId == null || profileId.isBlank()) {
            throw JaException.invalidArgument("profileId cannot be blank");
        }
        return new ChildRunRequest<>(
                profileId,
                UserMessage.text(Objects.requireNonNull(task, "task")),
                null,
                true,
                null);
    }

    /** Creates a mutable builder defaulting to parent context inheritance. */
    public static <T> Builder<T> builder() {
        return new Builder<>();
    }

    /** Trims optional text fields and converts blank values to null. */
    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Fluent builder for {@link ChildRunRequest}.
     *
     * @author kongweiguang
     * @param <T> decoded terminal output type
     */
    public static final class Builder<T> {
        private String profileId;
        private UserMessage task;
        private String backgroundSummary;
        private boolean inheritContext = true;
        private OutputContract<T> output;
        private String operationKey;

        /** Sets the optional pre-registered profile id. */
        public Builder<T> profileId(String value) {
            profileId = value;
            return this;
        }

        /** Sets the initial user message task. */
        public Builder<T> task(UserMessage value) {
            task = value;
            return this;
        }

        /** Sets the initial task from plain text. */
        public Builder<T> task(String value) {
            task = UserMessage.text(Objects.requireNonNull(value, "task"));
            return this;
        }

        /** Sets an optional background summary passed to the child run. */
        public Builder<T> backgroundSummary(String value) {
            backgroundSummary = value;
            return this;
        }

        /** Controls whether the child inherits a frozen snapshot of parent context. */
        public Builder<T> inheritContext(boolean value) {
            inheritContext = value;
            return this;
        }

        /** Sets the optional structured output contract governing the child's terminal value. */
        public Builder<T> output(OutputContract<T> value) {
            output = value;
            return this;
        }

        /** Sets an optional stable idempotency key for retries of this child request. */
        public Builder<T> operationKey(String value) {
            this.operationKey = value;
            return this;
        }

        /** Builds an immutable validated {@link ChildRunRequest}. */
        public ChildRunRequest<T> build() {
            return new ChildRunRequest<>(
                    profileId, task, backgroundSummary, inheritContext, output, operationKey);
        }
    }
}
