/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.agent.domain.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.domain.tool.JsonSchemaValidator;
import io.github.kongweiguang.ja.agent.infrastructure.output.JacksonStructuredOutputDecoder;
import io.github.kongweiguang.ja.agent.infrastructure.schema.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes the strict structured-output validation pipeline shared by both output strategies.
 *
 * <p>The fixed order is strict JSON parsing, root object verification, NetworkNT Draft 2020-12
 * schema validation, strict Java decoding, and canonical JSON generation. Every failure becomes a
 * bounded, redacted violation and raw model output, stack traces, and exception messages never cross
 * the model-facing boundary.
 *
 * @author kongweiguang
 */
public final class StructuredOutputValidator {
    private static final int MAX_MESSAGE_LENGTH = StructuredOutputDiagnostics.MAX_MESSAGE_LENGTH;
    private static final String DEFAULT_PARSE_FAILURE = "Structured output JSON is invalid.";
    private static final String DEFAULT_DECODE_FAILURE =
            "Value does not match the expected result type.";
    private static final Pattern QUOTED_PROPERTY =
            Pattern.compile("['\u2018\u201c\"]([^'\u2019\u201d\"]+)['\u2019\u201d\"]");

    private final StructuredOutputDecoder decoder;
    private final JsonSchemaValidator schemaValidator;

    /** Creates a validator using the hardened Jackson decoder and NetworkNT Draft 2020-12 adapter. */
    public StructuredOutputValidator() {
        this(new JacksonStructuredOutputDecoder(), new NetworkntJsonSchemaValidator());
    }

    /**
     * Creates a validator with explicit decoder and schema validator collaborators.
     *
     * @param decoder strict JSON decoder port
     * @param schemaValidator JSON Schema validator port
     */
    public StructuredOutputValidator(
            StructuredOutputDecoder decoder, JsonSchemaValidator schemaValidator) {
        this.decoder = java.util.Objects.requireNonNull(decoder, "decoder");
        this.schemaValidator = java.util.Objects.requireNonNull(schemaValidator, "schemaValidator");
    }

    /**
     * Validates an extracted candidate, preserving already-invalid candidate diagnostics.
     *
     * @param contract structured-output contract
     * @param candidate extracted model candidate
     * @param <T> decoded result type
     * @return valid decoded outcome or bounded invalid outcome
     */
    public <T> ValidationOutcome<T> validate(OutputContract<T> contract, OutputCandidate candidate) {
        if (contract == null) {
            throw JaException.invalidArgument("contract is required");
        }
        if (candidate == null) {
            throw JaException.invalidArgument("candidate is required");
        }
        if (candidate instanceof OutputCandidate.Json json) {
            return validate(contract, json.content());
        }
        if (candidate instanceof OutputCandidate.Invalid invalid) {
            return new ValidationOutcome.Invalid<>(
                    StructuredOutputDiagnostics.sanitizeViolations(invalid.violations()));
        }
        return new ValidationOutcome.Invalid<>(StructuredOutputDiagnostics.sanitizeViolations(
                List.of(new OutputViolation(
                        "/",
                        "business_tools",
                        "Assistant requested business tools instead of final structured output"))));
    }

    /**
     * Runs the five-step strict pipeline on raw candidate JSON.
     *
     * @param contract structured-output contract
     * @param rawJson raw candidate JSON text
     * @param <T> decoded result type
     * @return valid decoded outcome with canonical JSON, or bounded violations
     */
    public <T> ValidationOutcome<T> validate(OutputContract<T> contract, String rawJson) {
        if (contract == null) {
            throw JaException.invalidArgument("contract is required");
        }
        JsonObject jsonObject;
        try {
            jsonObject = decoder.parseStrictObject(rawJson);
        } catch (StructuredOutputParseException error) {
            return invalid(error.path(), error.violationCode(), error.getMessage());
        } catch (JaException error) {
            return invalid("/", "invalid_json", safeMessage(error.getMessage(), DEFAULT_PARSE_FAILURE));
        } catch (RuntimeException error) {
            return invalid("/", "invalid_json", DEFAULT_PARSE_FAILURE);
        }
        if (jsonObject == null) {
            return invalid("/", "invalid_json", "Structured output JSON root must be an object");
        }
        List<String> schemaMessages = schemaValidator.validate(contract.schema(), jsonObject);
        if (!schemaMessages.isEmpty()) {
            List<OutputViolation> violations = new ArrayList<>(
                    Math.min(schemaMessages.size(), StructuredOutputDiagnostics.MAX_VIOLATIONS));
            for (String message : schemaMessages) {
                if (violations.size() >= StructuredOutputDiagnostics.MAX_VIOLATIONS) {
                    break;
                }
                violations.add(mapSchemaMessage(message));
            }
            return new ValidationOutcome.Invalid<>(
                    StructuredOutputDiagnostics.sanitizeViolations(violations));
        }
        T decoded;
        try {
            decoded = decoder.decode(jsonObject, contract.resultType());
        } catch (StructuredOutputParseException error) {
            return invalid(error.path(), error.violationCode(), error.getMessage());
        } catch (JaException error) {
            return invalid("/", "decode_error", safeMessage(error.getMessage(), DEFAULT_DECODE_FAILURE));
        } catch (RuntimeException error) {
            return invalid("/", "decode_error", DEFAULT_DECODE_FAILURE);
        }
        if (decoded == null) {
            return invalid("/", "null_result", "Decoded structured output must not be null");
        }
        String canonicalJson;
        try {
            canonicalJson = decoder.toCanonicalJson(jsonObject);
        } catch (RuntimeException error) {
            return invalid(
                    "/", "canonicalization_failed", "Structured output could not be canonicalized");
        }
        if (canonicalJson == null || canonicalJson.isBlank()) {
            return invalid(
                    "/", "canonicalization_failed", "Structured output could not be canonicalized");
        }
        return new ValidationOutcome.Valid<>(decoded, jsonObject, canonicalJson);
    }

    /** Builds a sanitized single-violation invalid outcome. */
    private static <T> ValidationOutcome<T> invalid(String path, String code, String message) {
        return new ValidationOutcome.Invalid<>(StructuredOutputDiagnostics.sanitizeViolations(
                List.of(new OutputViolation(
                        path == null ? "/" : path,
                        code == null || code.isBlank() ? "schema" : code,
                        safeMessage(message, "Value does not satisfy the output contract.")))));
    }

    /** Bounds and redacts decoder or fallback messages before constructing a violation. */
    private static String safeMessage(String message, String fallback) {
        if (message == null || message.isBlank()) {
            return fallback;
        }
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_MESSAGE_LENGTH);
        return sanitized == null || sanitized.isBlank() ? fallback : sanitized;
    }

    /**
     * Converts a NetworkNT validation message into a path, stable code, and fixed safe message.
     *
     * <p>The upstream message can contain model-derived values, so only the structural path is
     * extracted and the model-facing description is chosen from a fixed whitelist by keyword class.
     */
    private static OutputViolation mapSchemaMessage(String message) {
        String rawMessage = message == null ? "" : message;
        String path = extractSchemaPath(rawMessage);
        String code = classifySchemaCode(rawMessage);
        if ("required".equals(code) || "additional_properties".equals(code)) {
            String property = extractQuotedProperty(rawMessage);
            if (property != null) {
                path = "/".equals(path) ? "/" + property : path + "/" + property;
            }
        }
        return new OutputViolation(path, code, safeMessageForCode(code));
    }

    /** Extracts a quoted property name from localized NetworkNT required/additional-property messages. */
    private static String extractQuotedProperty(String message) {
        Matcher matcher = QUOTED_PROPERTY.matcher(message);
        if (!matcher.find()) {
            return null;
        }
        String property = matcher.group(1);
        return property == null || property.isBlank() ? null : property;
    }

    /** Extracts and normalizes the JSON instance path prefix reported by NetworkNT, defaulting to root. */
    private static String extractSchemaPath(String message) {
        int separator = message.indexOf(": ");
        if (separator <= 0) {
            return "/";
        }
        String rawPath = message.substring(0, separator).strip();
        if (rawPath.isEmpty()
                || !(rawPath.startsWith("$") || rawPath.startsWith("/") || rawPath.startsWith("["))) {
            return "/";
        }
        String body = rawPath.startsWith("$") ? rawPath.substring(1) : rawPath;
        StringBuilder path = new StringBuilder();
        for (int index = 0; index < body.length(); index++) {
            char character = body.charAt(index);
            if (character == '.') {
                if (path.length() == 0 || path.charAt(path.length() - 1) != '/') {
                    path.append('/');
                }
            } else if (character == '[') {
                if (path.length() == 0 || path.charAt(path.length() - 1) != '/') {
                    path.append('/');
                }
            } else if (character == ']') {
                continue;
            } else {
                path.append(character);
            }
        }
        if (path.length() == 0) {
            return "/";
        }
        String normalized = path.toString();
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.startsWith("/") ? normalized : "/" + normalized;
    }

    /**
     * Classifies a NetworkNT validation message into a stable violation code using English and
     * Simplified Chinese resource wording so diagnostics remain meaningful under either JVM locale.
     */
    private static String classifySchemaCode(String message) {
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("required") || message.contains("\u6240\u9700\u5c5e\u6027")) {
            return "required";
        }
        if (lower.contains("enumeration") || lower.contains("enum")
                || message.contains("\u679a\u4e3e")) {
            return "enum";
        }
        if (lower.contains("not defined in the schema")
                || lower.contains("additional properties")
                || lower.contains("additionalproperties")
                || message.contains("\u672a\u5b9a\u4e49\u5c5e\u6027")
                || message.contains("\u9644\u52a0\u5c5e\u6027")) {
            return "additional_properties";
        }
        if (lower.contains("expected") || lower.contains("found")
                || message.contains("\u5df2\u627e\u5230")) {
            return "type";
        }
        if (lower.contains("constant") || message.contains("\u5e38\u91cf")) {
            return "const";
        }
        if (lower.contains("multiple of") || lower.contains("multipleof")
                || message.contains("\u500d\u6570")) {
            return "multiple_of";
        }
        if (lower.contains("minimum") || message.contains("\u6700\u5c0f\u503c")) {
            return "minimum";
        }
        if (lower.contains("maximum") || message.contains("\u6700\u5927\u503c")) {
            return "maximum";
        }
        if (lower.contains("pattern") || message.contains("\u6b63\u5219")) {
            return "pattern";
        }
        if (lower.contains("min length") || lower.contains("minlength")
                || message.contains("\u957f\u5ea6\u5fc5\u987b\u81f3\u5c11")) {
            return "min_length";
        }
        if (lower.contains("max length") || lower.contains("maxlength")
                || message.contains("\u957f\u5ea6\u4e0d\u5f97\u8d85\u8fc7")) {
            return "max_length";
        }
        if (lower.contains("min items") || lower.contains("minimum number of items")
                || message.contains("\u6700\u5c11")) {
            return "min_items";
        }
        if (lower.contains("max items") || lower.contains("maximum number of items")
                || message.contains("\u6700\u591a")) {
            return "max_items";
        }
        if (lower.contains("unique") || message.contains("\u552f\u4e00")) {
            return "unique_items";
        }
        if (lower.contains("format") || message.contains("\u683c\u5f0f")) {
            return "format";
        }
        return "schema";
    }

    /** Maps a stable violation code to a fixed, value-free model-facing explanation. */
    private static String safeMessageForCode(String code) {
        return switch (code) {
            case "required" -> "Required property is missing.";
            case "enum" -> "Value must match the allowed enum.";
            case "additional_properties" -> "Additional property is not allowed.";
            case "type" -> "Value must match the expected JSON type.";
            case "const" -> "Value must match the required constant.";
            case "multiple_of" -> "Value must be a multiple of the allowed divisor.";
            case "minimum" -> "Value is below the allowed minimum.";
            case "maximum" -> "Value exceeds the allowed maximum.";
            case "pattern" -> "Value does not match the required pattern.";
            case "min_length" -> "Value is shorter than the allowed minimum length.";
            case "max_length" -> "Value exceeds the allowed maximum length.";
            case "min_items" -> "Array has fewer items than allowed.";
            case "max_items" -> "Array has more items than allowed.";
            case "unique_items" -> "Array items must be unique.";
            case "format" -> "Value does not match the required format.";
            default -> "Value does not satisfy the JSON Schema constraint.";
        };
    }
}
