/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.JaParam;
import io.github.kongweiguang.ja.agent.tool.JaTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.json.JsonNull;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies reflective tool schemas, Ja 1.0 {@link ToolCallContext} injection, invocation, and
 * NetworkNT Draft 2020-12 argument validation.
 *
 * @author kongweiguang
 */
class ReflectiveToolAndSchemaTest {
    /** Verifies Record schema generation, excluded runtime parameters, flags, updates, and 1.0 context binding. */
    @Test
    void recordToolGeneratesSchemaAndBindsV1ContextArguments() throws Exception {
        CalculatorTools bean = new CalculatorTools();
        ToolCatalog catalog = new ToolCatalog().registerObject(bean);
        AgentTool tool = catalog.get("sum");
        JsonObject rootProperties = tool.definition().parameters().getObject("properties");

        assertEquals(1, rootProperties.size());
        assertTrue(rootProperties.containsKey("request"));
        JsonObject requestSchema = rootProperties.getObject("request");
        assertEquals("object", requestSchema.getString("type"));
        assertTrue(requestSchema.getObject("properties").containsKey("left"));
        assertTrue(requestSchema.getObject("properties").containsKey("right"));
        assertTrue(requestSchema.getObject("properties").containsKey("note"));
        List<String> required = requestSchema.getArray("required").values().stream()
                .map(JsonString.class::cast)
                .map(JsonString::value)
                .toList();
        assertEquals(List.of("left", "right"), required);
        assertTrue(tool.flags().readOnly());
        assertFalse(tool.flags().concurrencySafe());

        NetworkntJsonSchemaValidator validator = new NetworkntJsonSchemaValidator();
        JsonObject arguments = sumArguments("2", "3");
        assertTrue(validator.isValid(tool.definition().parameters(), arguments));

        SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "session-tool");
        RunKey runKey = RunKey.of(sessionKey, "run-tool");
        CancellationTokenSource cancellationSource = new CancellationTokenSource();
        List<ToolResult> updates = new ArrayList<>();
        ToolUpdateSink sink = updates::add;
        ToolCallContext callContext = new ToolCallContext(
                sessionKey,
                runKey,
                "call-1",
                "exec-key-1",
                2,
                cancellationSource,
                sink);

        ToolResult result = tool.execute(callContext, arguments, cancellationSource, sink)
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS);

        assertEquals("5", result.text());
        assertEquals(1, bean.invocations.get());
        assertNotNull(bean.context);
        assertEquals(sessionKey, bean.context.sessionKey());
        assertEquals(runKey, bean.context.runKey());
        assertEquals(sessionKey.sessionId(), bean.context.sessionId());
        assertEquals(runKey.runId(), bean.context.runId());
        assertEquals("call-1", bean.context.toolCallId());
        assertEquals("exec-key-1", bean.context.executionKey());
        assertEquals(2, bean.context.attempt());
        assertNotNull(bean.cancellation);
        assertFalse(bean.cancellation.isCancelled());
        assertEquals(1, updates.size());
        assertEquals("progress", updates.getFirst().text());
    }

    /** Verifies NetworkNT rejects wrong Record component types before reflective invocation. */
    @Test
    void invalidRecordArgumentsFailSchemaValidation() {
        CalculatorTools bean = new CalculatorTools();
        AgentTool tool = new ToolCatalog().registerObject(bean).get("sum");
        NetworkntJsonSchemaValidator validator = new NetworkntJsonSchemaValidator();

        List<String> errors = validator.validate(
                tool.definition().parameters(), sumArguments("wrong", "3"));
        assertFalse(errors.isEmpty());
        assertEquals(0, bean.invocations.get());
    }

    /** Verifies direct and record-nested Optional parameters bind empty on missing/null and populated values. */
    @Test
    void bindsDirectAndNestedOptionalParameters() throws Exception {
        OptionalTools bean = new OptionalTools();
        AgentTool tool = new ToolCatalog().registerObject(bean).get("describe");
        SessionKey sessionKey = new SessionKey("tenant-a", "user-1", "session-opt");
        RunKey runKey = RunKey.of(sessionKey, "run-opt");
        CancellationTokenSource cancellation = new CancellationTokenSource();
        ToolCallContext ctx = new ToolCallContext(
                sessionKey, runKey, "call-opt", "ek-opt", 1, cancellation, update -> {
                });

        ToolResult missing = tool.execute(
                ctx,
                JsonObject.builder()
                        .put("request", JsonObject.builder().put("name", "item").build())
                        .build(),
                cancellation,
                update -> {
                }).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("item:none:none", missing.text());

        ToolResult explicitNull = tool.execute(
                ctx,
                JsonObject.builder()
                        .put("request", JsonObject.builder()
                                .put("name", "item")
                                .put("note", JsonNull.INSTANCE)
                                .build())
                        .put("tag", JsonNull.INSTANCE)
                        .build(),
                cancellation,
                update -> {
                }).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("item:none:none", explicitNull.text());

        ToolResult present = tool.execute(
                ctx,
                JsonObject.builder()
                        .put("request", JsonObject.builder()
                                .put("name", "item")
                                .put("note", "hello")
                                .build())
                        .put("tag", "v1")
                        .build(),
                cancellation,
                update -> {
                }).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals("item:hello:v1", present.text());
    }

    /** Builds nested Record arguments with numeric values represented as JSON strings only when requested. */
    private static JsonObject sumArguments(String left, String right) {
        JsonObject request = JsonObject.builder()
                .put("left", scalar(left))
                .put("right", scalar(right))
                .build();
        return JsonObject.builder().put("request", request).build();
    }

    /** Keeps numeric fixtures numeric and deliberately malformed fixtures textual. */
    private static JsonValue scalar(String value) {
        return value.matches("[0-9]+") ? JsonValue.of(Long.parseLong(value)) : new JsonString(value);
    }

    /** Record parameter used to verify nested schema and required markers. */
    public record SumRequest(
            @JaParam(description = "Left operand") int left,
            @JaParam(description = "Right operand") int right,
            @JaParam(description = "Optional note", required = false) String note) {
    }

    /** Annotated bean with runtime-injected parameters and progressive output. */
    public static final class CalculatorTools {
        private final AtomicInteger invocations = new AtomicInteger();
        private volatile ToolCallContext context;
        private volatile CancellationToken cancellation;

        /** Creates the test bean. */
        public CalculatorTools() {
        }

        /** Adds two values and emits one deterministic progress update. */
        @JaTool(name = "sum", description = "Adds two values", readOnly = true, concurrencySafe = false)
        public int sum(
                @JaParam(description = "Sum request") SumRequest request,
                ToolCallContext context,
                CancellationToken cancellation,
                ToolUpdateSink updates) {
            invocations.incrementAndGet();
            this.context = context;
            this.cancellation = cancellation;
            updates.onUpdate(ToolResult.text("progress"));
            return request.left() + request.right();
        }
    }

    /** Record DTO carrying an Optional component. */
    public record OptionalRequest(String name, Optional<String> note) {
    }

    /** Tool bean exercising direct and nested Optional parameters. */
    public static final class OptionalTools {
        /** Formats required name with optional note and direct optional tag. */
        @JaTool(name = "describe", description = "Describes an item")
        public String describe(OptionalRequest request, Optional<String> tag) {
            return request.name() + ":" + request.note().orElse("none") + ":" + tag.orElse("none");
        }
    }
}
