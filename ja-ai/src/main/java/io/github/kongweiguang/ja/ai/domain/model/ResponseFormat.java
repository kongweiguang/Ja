/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.regex.Pattern;

/**
 * Structured-output response format contract using an inline JSON Schema object.
 *
 * <p>Phase 8 supports only named object-root schemas because providers map them to native JSON
 * Schema response formats or to a synthetic tool whose parameters must be an object. The name is
 * constrained to provider-safe identifiers to avoid request-specific escaping rules.
 *
 * @author kongweiguang
 * @param name provider-safe format name matching {@code [a-zA-Z0-9_-]{1,64}}
 * @param schema inline JSON Schema whose root type is {@code object}
 * @param strict whether providers should enforce strict schema adherence
 */
public record ResponseFormat(String name, JsonObject schema, boolean strict) {
    private static final Pattern VALID_NAME = Pattern.compile("[a-zA-Z0-9_-]{1,64}");

    /** Validates the format name and object-root schema at construction. */
    public ResponseFormat {
        if (name == null || !VALID_NAME.matcher(name).matches()) {
            throw JaException.invalidArgument(
                    "responseFormat name must match [a-zA-Z0-9_-]{1,64}");
        }
        if (schema == null) {
            throw JaException.invalidArgument("responseFormat schema is required");
        }
        String rootType = schema.getString("type");
        if (!"object".equals(rootType)) {
            throw JaException.invalidArgument("responseFormat schema root type must be object");
        }
    }
}
