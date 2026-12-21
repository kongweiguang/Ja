/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.tool;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.tool.JaParam;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Generates Draft 2020-12 object schemas from Java parameters, Records, enums, and POJO fields.
 *
 * @author kongweiguang
 */
public final class JavaTypeSchemaGenerator {
    /** Creates a stateless generator. */
    public JavaTypeSchemaGenerator() {
    }

    /** Generates a root object schema while omitting all runtime-injected parameter types. */
    public JsonObject generateForMethod(Method method) {
        Objects.requireNonNull(method, "method");
        JsonObject.Builder properties = JsonObject.builder();
        List<JsonValue> required = new ArrayList<>();
        for (Parameter parameter : method.getParameters()) {
            if (isRuntimeInjected(parameter.getType())) {
                continue;
            }
            JaParam annotation = parameter.getAnnotation(JaParam.class);
            String name = parameter.getName();
            properties.put(name, schemaForType(
                    parameter.getParameterizedType(), annotation == null ? "" : annotation.description()));
            if (annotation == null || annotation.required()) {
                required.add(new JsonString(name));
            }
        }
        return rootObject(properties.build(), required);
    }

    /** Generates a schema for an arbitrary supported Java type. */
    public JsonObject generateForType(Type type) {
        return schemaForType(type, "");
    }

    /** Returns whether a parameter is supplied by the runtime rather than model arguments. */
    public boolean isRuntimeInjected(Class<?> type) {
        return ToolCallContext.class.isAssignableFrom(type)
                || CancellationToken.class.isAssignableFrom(type)
                || ToolUpdateSink.class.isAssignableFrom(type);
    }

    /** Recursively maps Java types to JSON Schema while keeping unknown generics permissive. */
    private JsonObject schemaForType(Type type, String description) {
        if (type instanceof Class<?> clazz) {
            return schemaForClass(clazz, description);
        }
        if (type instanceof ParameterizedType parameterized) {
            return schemaForParameterizedType(parameterized, description);
        }
        if (type instanceof GenericArrayType array) {
            return described(JsonObject.builder()
                    .put("type", "array")
                    .put("items", schemaForType(array.getGenericComponentType(), ""))
                    .build(), description);
        }
        if (type instanceof WildcardType wildcard) {
            Type[] bounds = wildcard.getUpperBounds();
            return bounds.length == 0 ? described(JsonObject.builder().build(), description)
                    : schemaForType(bounds[0], description);
        }
        if (type instanceof TypeVariable<?>) {
            return described(JsonObject.builder().build(), description);
        }
        return described(JsonObject.builder().build(), description);
    }

    /** Maps raw classes, including nested Records and field-based POJOs. */
    private JsonObject schemaForClass(Class<?> clazz, String description) {
        if (clazz == String.class || clazz == Character.class || clazz == char.class
                || clazz == UUID.class || clazz == URI.class || clazz == URL.class
                || clazz == Instant.class || clazz == Duration.class) {
            return described(JsonObject.builder().put("type", "string").build(), description);
        }
        if (clazz == boolean.class || clazz == Boolean.class) {
            return described(JsonObject.builder().put("type", "boolean").build(), description);
        }
        if (clazz == byte.class || clazz == Byte.class || clazz == short.class || clazz == Short.class
                || clazz == int.class || clazz == Integer.class || clazz == long.class || clazz == Long.class
                || clazz == BigInteger.class) {
            return described(JsonObject.builder().put("type", "integer").build(), description);
        }
        if (clazz == float.class || clazz == Float.class || clazz == double.class || clazz == Double.class
                || clazz == BigDecimal.class) {
            return described(JsonObject.builder().put("type", "number").build(), description);
        }
        if (clazz.isEnum()) {
            List<JsonValue> values = new ArrayList<>();
            for (Object constant : clazz.getEnumConstants()) {
                values.add(new JsonString(((Enum<?>) constant).name()));
            }
            return described(JsonObject.builder()
                    .put("type", "string")
                    .put("enum", JsonArray.of(values))
                    .build(), description);
        }
        if (JsonValue.class.isAssignableFrom(clazz)) {
            if (clazz == JsonObject.class) {
                return described(JsonObject.builder().put("type", "object").build(), description);
            }
            if (clazz == JsonArray.class) {
                return described(JsonObject.builder().put("type", "array").build(), description);
            }
            return described(JsonObject.builder().build(), description);
        }
        if (clazz.isArray()) {
            return described(JsonObject.builder()
                    .put("type", "array")
                    .put("items", schemaForType(clazz.getComponentType(), ""))
                    .build(), description);
        }
        if (Collection.class.isAssignableFrom(clazz)) {
            return described(JsonObject.builder().put("type", "array").build(), description);
        }
        if (Map.class.isAssignableFrom(clazz)) {
            return described(JsonObject.builder().put("type", "object").build(), description);
        }
        if (clazz.isRecord()) {
            return schemaForRecord(clazz, description);
        }
        return schemaForPojo(clazz, description);
    }

    /** Maps generic containers before falling back to their raw class. */
    private JsonObject schemaForParameterizedType(ParameterizedType type, String description) {
        Type raw = type.getRawType();
        if (!(raw instanceof Class<?> clazz)) {
            return described(JsonObject.builder().build(), description);
        }
        Type[] arguments = type.getActualTypeArguments();
        if (Optional.class.isAssignableFrom(clazz) && arguments.length == 1) {
            return schemaForType(arguments[0], description);
        }
        if (Collection.class.isAssignableFrom(clazz) && arguments.length == 1) {
            return described(JsonObject.builder()
                    .put("type", "array")
                    .put("items", schemaForType(arguments[0], ""))
                    .build(), description);
        }
        if (Map.class.isAssignableFrom(clazz) && arguments.length == 2) {
            return described(JsonObject.builder()
                    .put("type", "object")
                    .put("additionalProperties", schemaForType(arguments[1], ""))
                    .build(), description);
        }
        return schemaForClass(clazz, description);
    }

    /** Generates nested object properties directly from Record component metadata. */
    private JsonObject schemaForRecord(Class<?> recordType, String description) {
        JsonObject.Builder properties = JsonObject.builder();
        List<JsonValue> required = new ArrayList<>();
        for (RecordComponent component : recordType.getRecordComponents()) {
            JaParam annotation = component.getAnnotation(JaParam.class);
            properties.put(component.getName(), schemaForType(
                    component.getGenericType(), annotation == null ? "" : annotation.description()));
            if (annotation == null || annotation.required()) {
                required.add(new JsonString(component.getName()));
            }
        }
        return described(rootObject(properties.build(), required), description);
    }

    /** Generates properties from non-static POJO fields, including private fields used by Jackson. */
    private JsonObject schemaForPojo(Class<?> pojoType, String description) {
        JsonObject.Builder properties = JsonObject.builder();
        List<JsonValue> required = new ArrayList<>();
        for (Class<?> current = pojoType; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                JaParam annotation = field.getAnnotation(JaParam.class);
                properties.put(field.getName(), schemaForType(
                        field.getGenericType(), annotation == null ? "" : annotation.description()));
                if (annotation == null || annotation.required()) {
                    required.add(new JsonString(field.getName()));
                }
            }
        }
        JsonObject propertiesObject = properties.build();
        if (propertiesObject.size() == 0) {
            return described(JsonObject.builder()
                    .put("type", "object")
                    .put("additionalProperties", true)
                    .build(), description);
        }
        return described(rootObject(propertiesObject, required), description);
    }

    /** Builds a closed object root with an optional required array. */
    private static JsonObject rootObject(JsonObject properties, List<JsonValue> required) {
        JsonObject.Builder root = JsonObject.builder()
                .put("$schema", "https://json-schema.org/draft/2020-12/schema")
                .put("type", "object")
                .put("properties", properties)
                .put("additionalProperties", false);
        if (!required.isEmpty()) {
            root.put("required", JsonArray.of(required));
        }
        return root.build();
    }

    /** Adds a non-blank description without changing the underlying schema. */
    private static JsonObject described(JsonObject schema, String description) {
        if (description == null || description.isBlank()) {
            return schema;
        }
        JsonObject.Builder builder = JsonObject.builder();
        schema.fields().forEach(builder::put);
        return builder.put("description", description).build();
    }
}
