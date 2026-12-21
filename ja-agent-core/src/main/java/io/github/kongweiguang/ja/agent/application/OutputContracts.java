/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.infrastructure.tool.JavaTypeSchemaGenerator;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;

/**
 * Factory for validated structured-output contracts with stable default policy values.
 *
 * @author kongweiguang
 */
public final class OutputContracts {
    /** Default number of correction attempts after the initial invalid answer. */
    public static final int DEFAULT_MAX_CORRECTION_ATTEMPTS = 2;
    /** Default structured-output strategy selection mode. */
    public static final OutputStrategyMode DEFAULT_STRATEGY = OutputStrategyMode.AUTO;
    private static final JavaTypeSchemaGenerator SCHEMA_GENERATOR = new JavaTypeSchemaGenerator();

    /** Prevents instantiation of this utility class. */
    private OutputContracts() {
    }

    /** Builds a Record contract with generated strict schema and default policy values. */
    public static <T extends Record> OutputContract<T> forRecord(String id, Class<T> resultType) {
        return forRecord(id, resultType, DEFAULT_STRATEGY, DEFAULT_MAX_CORRECTION_ATTEMPTS);
    }

    /** Builds a Record contract with generated strict schema and explicit policy values. */
    public static <T extends Record> OutputContract<T> forRecord(
            String id,
            Class<T> resultType,
            OutputStrategyMode strategy,
            int maxCorrectionAttempts) {
        if (resultType == null) {
            throw JaException.invalidArgument("record resultType is required");
        }
        if (!resultType.isRecord()) {
            throw JaException.invalidArgument(
                    "forRecord requires a Record resultType: " + resultType.getName());
        }
        JsonObject schema = SCHEMA_GENERATOR.generateForStructuredOutput(resultType);
        return new OutputContract<>(id, resultType, schema, strategy, maxCorrectionAttempts);
    }

    /** Builds a contract from an explicit schema using default policy values. */
    public static <T> OutputContract<T> of(String id, Class<T> resultType, JsonObject schema) {
        return of(id, resultType, schema, DEFAULT_STRATEGY, DEFAULT_MAX_CORRECTION_ATTEMPTS);
    }

    /** Builds a contract from an explicit schema and explicit policy values. */
    public static <T> OutputContract<T> of(
            String id,
            Class<T> resultType,
            JsonObject schema,
            OutputStrategyMode strategy,
            int maxCorrectionAttempts) {
        return new OutputContract<>(id, resultType, schema, strategy, maxCorrectionAttempts);
    }

    /** Builds a JsonObject contract from an explicit schema using default policy values. */
    public static OutputContract<JsonObject> json(String id, JsonObject schema) {
        return json(id, schema, DEFAULT_STRATEGY, DEFAULT_MAX_CORRECTION_ATTEMPTS);
    }

    /** Builds a JsonObject contract from an explicit schema and explicit policy values. */
    public static OutputContract<JsonObject> json(
            String id,
            JsonObject schema,
            OutputStrategyMode strategy,
            int maxCorrectionAttempts) {
        return new OutputContract<>(id, JsonObject.class, schema, strategy, maxCorrectionAttempts);
    }
}
