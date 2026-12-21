/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.infrastructure.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.JaParam;
import io.github.kongweiguang.ja.agent.domain.tool.JaTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies reflective tool schemas, runtime injection, invocation, and NetworkNT error feedback.
 *
 * @author kongweiguang
 */
class ReflectiveToolAndSchemaTest {
    /** Verifies Record schema generation, excluded runtime parameters, flags, updates, and invocation. */
    @Test
    void recordToolGeneratesSchemaAndBindsRuntimeArguments() throws Exception {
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

        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "sum", sumArguments("2", "3"))
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).toolsFromObject(bean).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("start");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(1, bean.invocations.get());
            assertEquals("5", AgentTestSupport.text(AgentTestSupport.toolResults(session).getFirst()));
            assertNotNull(bean.context);
            assertEquals(session.sessionId(), bean.context.sessionId());
            assertEquals(result.runId(), bean.context.runId());
            assertNotNull(bean.cancellation);
            assertFalse(bean.cancellation.isCancelled());
            List<AgentEvent> events = run.events().historySince(0).stream()
                    .map(sequenced -> sequenced.event())
                    .toList();
            assertTrue(events.stream().anyMatch(event -> event instanceof AgentEvent.ToolExecutionUpdate update
                    && update.partial().text().equals("progress")));
        }
    }

    /** Verifies NetworkNT rejects a wrong Record component type before reflective invocation. */
    @Test
    void invalidRecordArgumentsReturnSchemaErrorToModel() throws Exception {
        CalculatorTools bean = new CalculatorTools();
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "sum", sumArguments("wrong", "3"))
                .enqueueText("invalid-feedback");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).toolsFromObject(bean).build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("start"));

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(2, result.turns());
            assertEquals(0, bean.invocations.get());
            assertTrue(AgentTestSupport.toolResults(session).getFirst().isError());
            assertTrue(AgentTestSupport.text(AgentTestSupport.toolResults(session).getFirst())
                    .contains("Schema validation"));
            assertEquals("invalid-feedback", result.finalMessage().text());
        }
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
}
