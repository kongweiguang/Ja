/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.application;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.infrastructure.InMemorySkillSource;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Direct extension contract tests and a real two-turn AgentRuntime/MockModelProvider integration test.
 *
 * @author kongweiguang
 */
class SkillsExtensionIntegrationTest {
    /** Verifies directory-only prompting, XML escaping, tool flags, body reads, and correctable errors. */
    @Test
    void extensionContributesDirectoryAndSafeReadTool() {
        // Arrange
        SkillDocument visible = document(
                "alpha", "Use <Java> & \"tools\"", "TOP_SECRET_BODY", false);
        SkillDocument hidden = document(
                "hidden-skill", "Hidden description", "HIDDEN_BODY", true);
        SkillCatalog catalog = new SkillCatalog(new InMemorySkillSource(
                "memory", List.of(visible, hidden)));
        SkillsExtension extension = new SkillsExtension(catalog);
        AgentTool tool = extension.tools().getFirst();

        // Act
        PromptSection section = extension.promptSections().getFirst();
        ToolResult success = execute(tool, JsonObject.builder().put("name", "alpha").build());
        ToolResult unknown = execute(tool, JsonObject.builder().put("name", "missing").build());
        ToolResult disabled = execute(tool, JsonObject.builder().put("name", "hidden-skill").build());
        ToolResult invalid = execute(tool, JsonObject.empty());

        // Assert
        assertAll(
                () -> assertEquals(SkillsExtension.SECTION_NAME, extension.id()),
                () -> assertEquals(SkillsExtension.SECTION_NAME, section.name()),
                () -> assertTrue(section.content().contains("<name>alpha</name>")),
                () -> assertTrue(section.content().contains("Use &lt;Java&gt; &amp; &quot;tools&quot;")),
                () -> assertTrue(section.content().contains("read_skill")),
                () -> assertFalse(section.content().contains("TOP_SECRET_BODY")),
                () -> assertFalse(section.content().contains("hidden-skill")),
                () -> assertEquals(SkillsExtension.READ_SKILL_TOOL_NAME, tool.definition().name()),
                () -> assertTrue(tool.flags().readOnly()),
                () -> assertTrue(tool.flags().concurrencySafe()),
                () -> assertFalse(tool.flags().prunable()),
                () -> assertEquals(ToolExecutionMode.PARALLEL, tool.executionMode()),
                () -> assertFalse(success.isError()),
                () -> assertEquals("TOP_SECRET_BODY", success.text()),
                () -> assertTrue(unknown.isError()),
                () -> assertTrue(unknown.text().contains("not found")),
                () -> assertTrue(unknown.text().contains("alpha")),
                () -> assertFalse(unknown.text().contains("hidden-skill")),
                () -> assertTrue(disabled.isError()),
                () -> assertTrue(disabled.text().contains("disabled for model invocation")),
                () -> assertFalse(disabled.text().contains("HIDDEN_BODY")),
                () -> assertTrue(invalid.isError()),
                () -> assertTrue(invalid.text().contains("name")));
    }

    /** Verifies a real runtime sends only the directory first, then sends the loaded body back to the model. */
    @Test
    void runtimeLoadsSkillOnDemandAndCompletesTask() throws Exception {
        // Arrange
        String body = "# Complete guide\nUse this full body to finish the task.";
        SkillCatalog catalog = new SkillCatalog(new InMemorySkillSource(
                "memory", List.of(document("java-guide", "Java task guide", body, false))));
        RecordingProvider provider = new RecordingProvider()
                .enqueue(new MockModelProvider().enqueueToolCall(
                        "call-1",
                        SkillsExtension.READ_SKILL_TOOL_NAME,
                        JsonObject.builder().put("name", "java-guide").build()))
                .enqueue(new MockModelProvider().enqueueText("done"));
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .extension(new SkillsExtension(catalog))
                .build()) {
            AgentSession session = runtime.openSession();

            // Act
            AgentRun run = session.prompt("start");
            AgentResult result = run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);

            // Assert
            List<CompletionRequest> requests = provider.requests();
            assertEquals(2, requests.size());
            CompletionRequest first = requests.get(0);
            CompletionRequest second = requests.get(1);
            SystemMessage system = (SystemMessage) first.messages().getFirst();
            String directory = system.sections().get(SkillsExtension.SECTION_NAME);
            List<ToolResultMessage> persistedResults = toolResults(result.newMessages());
            List<ToolResultMessage> secondRequestResults = toolResults(second.messages());
            assertNotNull(directory);
            assertAll(
                    () -> assertEquals(RunState.COMPLETED, result.state()),
                    () -> assertEquals(2, result.turns()),
                    () -> assertEquals("done", result.finalMessage().text()),
                    () -> assertTrue(directory.contains("<name>java-guide</name>")),
                    () -> assertTrue(directory.contains("Java task guide")),
                    () -> assertFalse(directory.contains("# Complete guide")),
                    () -> assertFalse(directory.contains(body)),
                    () -> assertTrue(first.tools().stream().anyMatch(definition ->
                            definition.name().equals(SkillsExtension.READ_SKILL_TOOL_NAME))),
                    () -> assertEquals(1, persistedResults.size()),
                    () -> assertFalse(persistedResults.getFirst().isError()),
                    () -> assertEquals(body, text(persistedResults.getFirst())),
                    () -> assertEquals(1, secondRequestResults.size()),
                    () -> assertEquals(body, text(secondRequestResults.getFirst())));
        }
    }

    /** Executes one direct tool call with explicit correlation identity and no cancellation. */
    private static ToolResult execute(AgentTool tool, JsonObject arguments) {
        ToolCallContext context = new ToolCallContext(
                "session", "run", "turn", "call", tool.definition().name());
        return tool.execute(context, arguments, CancellationToken.none(), ToolUpdateSink.noop())
                .toCompletableFuture()
                .join();
    }

    /** Creates one deterministic in-memory skill document. */
    private static SkillDocument document(
            String name, String description, String body, boolean disableModelInvocation) {
        return new SkillDocument(
                new SkillDescriptor(
                        name,
                        description,
                        "memory",
                        List.of("test"),
                        disableModelInvocation,
                        "memory:" + name),
                body);
    }

    /** Filters model messages to persisted tool results in encounter order. */
    private static List<ToolResultMessage> toolResults(List<Message> messages) {
        return messages.stream()
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    /** Concatenates visible text blocks from one tool result. */
    private static String text(ToolResultMessage message) {
        return message.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .map(TextContent::text)
                .collect(Collectors.joining());
    }

    /** Maps each runtime request to one real MockModelProvider script and records immutable requests. */
    private static final class RecordingProvider implements ModelProvider {
        private final Queue<MockModelProvider> scripts = new ConcurrentLinkedQueue<>();
        private final List<CompletionRequest> requests = new CopyOnWriteArrayList<>();

        /** Adds one request-scoped mock script. */
        private RecordingProvider enqueue(MockModelProvider provider) {
            scripts.add(provider);
            return this;
        }

        /** Returns the mock protocol route required by ModelRef.mock. */
        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        /** Records the request and delegates it to the next real mock script. */
        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            requests.add(request);
            MockModelProvider script = scripts.poll();
            return (script == null ? new MockModelProvider() : script).stream(request, cancellation);
        }

        /** Returns a point-in-time request snapshot for first- and second-turn assertions. */
        private List<CompletionRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
