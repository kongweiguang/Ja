/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Shared validation and encoding policy for idempotent session operation keys and run identities.
 *
 * <p>Keeping this policy in the domain layer lets the session facade and every store adapter reject
 * the same illegal keys instead of letting direct {@code recordRunOperation} calls bypass checks.
 *
 * @author kongweiguang
 */
public final class OperationKeys {
    /** Reserved prefix for internal completion markers stored alongside public operation bindings. */
    public static final String COMPLETED_PREFIX = "\u0000ja:completed:";

    /** Base operation keys leave room inside the persisted 256-character column for the prefix. */
    public static final int MAX_OPERATION_KEY_LENGTH = 256 - COMPLETED_PREFIX.length();

    /** Run identities match the persisted VARCHAR(128) identity columns. */
    public static final int MAX_RUN_ID_LENGTH = 128;

    /** Prevents instantiation of this static policy. */
    private OperationKeys() {
    }

    /** Validates one caller-supplied operation key, rejecting blank, reserved, and overlong values. */
    public static String requireValidOperationKey(String operationKey) {
        if (operationKey == null) {
            throw JaException.invalidArgument("operationKey cannot be null");
        }
        if (operationKey.isBlank()) {
            throw JaException.invalidArgument("operationKey cannot be blank");
        }
        if (operationKey.startsWith(COMPLETED_PREFIX)) {
            throw JaException.invalidArgument("operationKey uses a reserved prefix");
        }
        if (operationKey.length() > MAX_OPERATION_KEY_LENGTH) {
            throw JaException.invalidArgument(
                    "operationKey exceeds maximum length of " + MAX_OPERATION_KEY_LENGTH);
        }
        return operationKey;
    }

    /** Validates one run identity using the same null, blank, and length boundaries as the store schema. */
    public static String requireValidRunId(String runId) {
        if (runId == null) {
            throw JaException.invalidArgument("runId cannot be null");
        }
        if (runId.isBlank()) {
            throw JaException.invalidArgument("runId cannot be blank");
        }
        if (runId.length() > MAX_RUN_ID_LENGTH) {
            throw JaException.invalidArgument(
                    "runId exceeds maximum length of " + MAX_RUN_ID_LENGTH);
        }
        return runId;
    }

    /** Builds the internal completion marker for an already validated public operation key. */
    public static String completedKey(String operationKey) {
        return COMPLETED_PREFIX + requireValidOperationKey(operationKey);
    }

    /** Validates a persisted binding that may be either a public key or an internal completion marker. */
    public static String requireStoredOperationKey(String operationKey) {
        if (operationKey == null) {
            throw JaException.invalidArgument("operationKey cannot be null");
        }
        if (operationKey.isBlank()) {
            throw JaException.invalidArgument("operationKey cannot be blank");
        }
        if (operationKey.startsWith(COMPLETED_PREFIX)) {
            String baseKey = operationKey.substring(COMPLETED_PREFIX.length());
            requireValidOperationKey(baseKey);
            return operationKey;
        }
        return requireValidOperationKey(operationKey);
    }
}
