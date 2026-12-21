/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;

/**
 * Bounded, provider-safe description of one structured-output validation failure.
 *
 * @author kongweiguang
 * @param path JSON path of the offending value
 * @param code stable non-blank violation code
 * @param message sanitized human-readable message bounded to 512 characters
 */
public record OutputViolation(String path, String code, String message) {
    private static final int MAX_MESSAGE_LENGTH = 512;

    /** Validates violation fields and redacts/bounds the diagnostic message. */
    public OutputViolation {
        if (path == null) {
            throw JaException.invalidArgument("output violation path is required");
        }
        if (code == null || code.isBlank()) {
            throw JaException.invalidArgument("output violation code must not be blank");
        }
        if (message == null || message.isBlank()) {
            throw JaException.invalidArgument("output violation message must not be blank");
        }
        String cleaned = cleanControlCharacters(message).strip();
        if (cleaned.isBlank()) {
            throw JaException.invalidArgument("output violation message must not be blank");
        }
        message = SensitiveDataSanitizer.sanitizeDiagnostic(cleaned, MAX_MESSAGE_LENGTH);
    }

    /** Replaces control characters so diagnostics stay single-line and log-safe. */
    private static String cleanControlCharacters(String value) {
        StringBuilder cleaned = new StringBuilder(value.length());
        boolean previousSpace = false;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 0x20 || character == 0x7F) {
                if (!previousSpace) {
                    cleaned.append(' ');
                    previousSpace = true;
                }
            } else {
                cleaned.append(character);
                previousSpace = character == ' ';
            }
        }
        return cleaned.toString();
    }
}
