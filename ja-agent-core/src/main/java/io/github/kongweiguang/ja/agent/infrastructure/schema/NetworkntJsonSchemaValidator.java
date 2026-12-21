/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.domain.tool.JsonSchemaValidator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * NetworkNT 1.5.9 Draft 2020-12 adapter with Jackson nodes confined to infrastructure.
 *
 * @author kongweiguang
 */
public final class NetworkntJsonSchemaValidator implements JsonSchemaValidator {
    private final ObjectMapper objectMapper;
    private final JacksonJsonCodec codec;
    private final JsonSchemaFactory schemaFactory;

    /** Creates a thread-safe validator using a private Jackson 2 mapper. */
    public NetworkntJsonSchemaValidator() {
        objectMapper = new ObjectMapper();
        codec = new JacksonJsonCodec(objectMapper);
        schemaFactory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    }

    /** Returns sorted validation messages so model feedback and tests are deterministic. */
    @Override
    public List<String> validate(JsonObject schema, JsonObject arguments) {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(arguments, "arguments");
        try {
            JsonNode schemaNode = objectMapper.readTree(codec.toJson(schema));
            JsonNode argumentNode = objectMapper.readTree(codec.toJson(arguments));
            JsonSchema validationSchema = schemaFactory.getSchema(schemaNode);
            Set<ValidationMessage> messages = validationSchema.validate(argumentNode);
            return messages.stream().map(ValidationMessage::getMessage).sorted().toList();
        } catch (JaException error) {
            throw error;
        } catch (Exception error) {
            throw JaException.internalError("JSON Schema validation failed", error);
        }
    }
}
