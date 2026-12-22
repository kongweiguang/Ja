/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.extension.ExtensionRegistry;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.skills.source.InMemorySkillSource;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Direct Ja 1.0 extension contract, atomic reload snapshot, and runtime integration tests.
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
        ExtensionSnapshot snapshot = extension.snapshot();
        AgentTool tool = snapshot.tools().getFirst();

        // Act
        PromptSection section = snapshot.promptSections().getFirst();
        ToolResult success = execute(tool, JsonObject.builder().put("name", "alpha").build());
        ToolResult unknown = execute(tool, JsonObject.builder().put("name", "missing").build());
        ToolResult disabled = execute(tool, JsonObject.builder().put("name", "hidden-skill").build());
        ToolResult invalid = execute(tool, JsonObject.empty());

        // Assert
        assertAll(
                () -> assertEquals(SkillsExtension.SECTION_NAME, extension.name()),
                () -> assertEquals(ResourceOwnership.BORROWED, extension.ownership()),
                () -> assertEquals(SkillsExtension.SECTION_NAME, snapshot.extensionId()),
                () -> assertEquals(0L, snapshot.version()),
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
                () -> assertEquals(ToolOrigin.extension(SkillsExtension.SECTION_NAME), tool.origin()),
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

    /** Verifies configurable ownership defaults and explicit overrides for borrowed and owned catalogs. */
    @Test
    void ownershipDefaultsMatchCatalogOwnershipAndCanBeConfigured() {
        // Arrange
        InMemorySkillSource source = new InMemorySkillSource("memory", List.of());
        SkillCatalog catalog = new SkillCatalog(source);

        // Act
        SkillsExtension borrowedDefault = new SkillsExtension(catalog);
        SkillsExtension ownedOverride = new SkillsExtension(catalog, ResourceOwnership.OWNED);
        SkillsExtension ownedDefault = new SkillsExtension(source);
        SkillsExtension borrowedOverride = new SkillsExtension(ResourceOwnership.BORROWED, source);

        // Assert
        assertAll(
                () -> assertEquals(ResourceOwnership.BORROWED, borrowedDefault.ownership()),
                () -> assertEquals(ResourceOwnership.OWNED, ownedOverride.ownership()),
                () -> assertEquals(ResourceOwnership.OWNED, ownedDefault.ownership()),
                () -> assertEquals(ResourceOwnership.BORROWED, borrowedOverride.ownership()));
    }

    /**
     * Verifies reload atomically bumps the snapshot version, updates tools and prompt sections
     * together on registry refresh, and leaves previously captured in-flight snapshots untouched.
     */
    @Test
    void reloadBumpsSnapshotVersionAndPreservesInFlightSnapshot() {
        // Arrange
        InMemorySkillSource source = new InMemorySkillSource(
                "memory", List.of(document("alpha", "Alpha guide", "ALPHA_BODY", false)));
        SkillsExtension extension = new SkillsExtension(new SkillCatalog(source), ResourceOwnership.OWNED);
        ExtensionRegistry registry = new ExtensionRegistry();
        registry.register(extension);

        ExtensionSnapshot inFlight = registry.findSnapshot(SkillsExtension.SECTION_NAME).orElseThrow();
        AgentTool oldTool = inFlight.tools().getFirst();
        PromptSection oldSection = inFlight.promptSections().getFirst();

        // Act: mutate source and reload extension before refreshing registry.
        source.register(document("beta", "Beta guide", "BETA_BODY", false));
        ExtensionSnapshot reloaded = extension.reload();

        ExtensionSnapshot registryBeforeRefresh =
                registry.findSnapshot(SkillsExtension.SECTION_NAME).orElseThrow();

        registry.refresh(SkillsExtension.SECTION_NAME);
        ExtensionRegistry.CatalogView refreshedView = registry.currentView();
        ExtensionSnapshot registryAfterRefresh =
                refreshedView.snapshots().get(SkillsExtension.SECTION_NAME);
        AgentTool newTool = refreshedView.tools().getFirst();
        PromptSection newSection = refreshedView.promptSections().getFirst();

        ToolResult oldReadAlpha = execute(oldTool, JsonObject.builder().put("name", "alpha").build());
        ToolResult oldReadBeta = execute(oldTool, JsonObject.builder().put("name", "beta").build());
        ToolResult newReadBeta = execute(newTool, JsonObject.builder().put("name", "beta").build());

        // Subsequent reload advances version monotonically again.
        ExtensionSnapshot reloadedTwice = extension.reload();

        // Assert
        assertAll(
                () -> assertEquals(0L, inFlight.version()),
                () -> assertEquals(1L, reloaded.version()),
                () -> assertEquals(2L, reloadedTwice.version()),
                () -> assertSame(reloaded, registryAfterRefresh),
                () -> assertEquals(1L, registryBeforeRefresh.version()),
                () -> assertSame(reloaded, registryBeforeRefresh),
                () -> assertTrue(oldSection.content().contains("<name>alpha</name>")),
                () -> assertFalse(oldSection.content().contains("<name>beta</name>")),
                () -> assertFalse(oldReadAlpha.isError()),
                () -> assertEquals("ALPHA_BODY", oldReadAlpha.text()),
                () -> assertTrue(oldReadBeta.isError()),
                () -> assertTrue(oldReadBeta.text().contains("not found")),
                () -> assertFalse(oldReadBeta.text().contains("BETA_BODY")),
                () -> assertTrue(newSection.content().contains("<name>alpha</name>")),
                () -> assertTrue(newSection.content().contains("<name>beta</name>")),
                () -> assertFalse(newReadBeta.isError()),
                () -> assertEquals("BETA_BODY", newReadBeta.text()));
    }

    /** Verifies snapshot listener registration, exception isolation, duplicate-safe close, and cleanup. */
    @Test
    void reloadNotifiesSnapshotListenersWithIsolationAndNoLeaks() throws Exception {
        InMemorySkillSource source = new InMemorySkillSource(
                "memory", List.of(document("alpha", "Alpha guide", "ALPHA_BODY", false)));
        SkillsExtension extension = new SkillsExtension(new SkillCatalog(source), ResourceOwnership.OWNED);
        AtomicInteger sharedCount = new AtomicInteger();
        AtomicLong observedVersion = new AtomicLong(-1L);
        Runnable sharedListener = sharedCount::incrementAndGet;
        Runnable throwingListener = () -> {
            throw new IllegalStateException("listener boom");
        };

        AutoCloseable firstSharedHandle = extension.onSnapshotChanged(sharedListener);
        AutoCloseable throwingHandle = extension.onSnapshotChanged(throwingListener);
        AutoCloseable secondSharedHandle = extension.onSnapshotChanged(sharedListener);
        AutoCloseable observerHandle = extension.onSnapshotChanged(
                () -> observedVersion.set(extension.snapshot().version()));

        assertThrows(NullPointerException.class, () -> extension.onSnapshotChanged(null));

        // First reload invokes every listener despite throwingListener failing.
        ExtensionSnapshot v1 = extension.reload();
        assertAll(
                () -> assertEquals(1L, v1.version()),
                () -> assertEquals(2, sharedCount.get()),
                () -> assertEquals(1L, observedVersion.get()));

        // Closing one handle for a duplicate Runnable removes only that registration; double-close is a no-op.
        firstSharedHandle.close();
        firstSharedHandle.close();
        throwingHandle.close();
        extension.reload();
        assertAll(
                () -> assertEquals(3, sharedCount.get()),
                () -> assertEquals(2L, observedVersion.get()));

        // Closing the extension clears all remaining listener registrations.
        extension.close();
        extension.reload();
        assertAll(
                () -> assertEquals(3, sharedCount.get()),
                () -> assertEquals(2L, observedVersion.get()));

        secondSharedHandle.close();
        observerHandle.close();
    }

    /** Verifies scoped read_skill also reports the extension ToolOrigin rather than local. */
    @Test
    void scopedReadSkillReportsExtensionToolOrigin() {
        SkillCatalog catalog = new SkillCatalog(new InMemorySkillSource("memory", List.of()));
        SkillsExtension extension = SkillsExtension.scoped(key -> catalog);
        AgentTool tool = extension.snapshot().tools().getFirst();
        assertEquals(ToolOrigin.extension(SkillsExtension.SECTION_NAME), tool.origin());
    }

    /** Verifies cancellation carried on the 1.0 ToolCallContext fails the stage instead of masking it. */
    @Test
    void readSkillHonorsCancellationOnToolCallContext() {
        // Arrange
        SkillCatalog catalog = new SkillCatalog(new InMemorySkillSource(
                "memory", List.of(document("alpha", "Alpha guide", "ALPHA_BODY", false))));
        SkillsExtension extension = new SkillsExtension(catalog);
        AgentTool tool = extension.snapshot().tools().getFirst();
        try (CancellationTokenSource cancellation = new CancellationTokenSource()) {
            cancellation.cancel("user cancelled");
            SessionKey sessionKey = SessionKey.of("session");
            RunKey runKey = RunKey.of(sessionKey, "run");
            ToolCallContext context = new ToolCallContext(
                    sessionKey,
                    runKey,
                    "call-cancel",
                    "exec-cancel",
                    0,
                    cancellation,
                    ToolUpdateSink.noop());

            // Act and assert
            assertThrows(
                    CompletionException.class,
                    () -> tool.execute(
                            context,
                            JsonObject.builder().put("name", "alpha").build(),
                            CancellationToken.none(),
                            ToolUpdateSink.noop())
                            .toCompletableFuture()
                            .join());
        }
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
            AgentRun<String> run = session.prompt("start");
            AgentResult<String> result = run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);

            // Assert
            List<CompletionRequest> requests = provider.requests();
            assertEquals(2, requests.size());
            CompletionRequest first = requests.get(0);
            CompletionRequest second = requests.get(1);
            String systemPrompt = first.systemPrompt();
            List<ToolResultMessage> persistedResults = toolResults(
                    ContextManager.project(session.readActive()));
            List<ToolResultMessage> secondRequestResults = toolResults(second.messages());
            assertNotNull(systemPrompt);
            assertAll(
                    () -> assertEquals(RunState.COMPLETED, result.state()),
                    () -> assertEquals(2, result.turnCount()),
                    () -> assertEquals("done", result.finalMessage().text()),
                    () -> assertTrue(runtime.promptSections().stream().anyMatch(section ->
                            section.name().equals(SkillsExtension.SECTION_NAME))),
                    () -> assertTrue(systemPrompt.contains("<name>java-guide</name>")),
                    () -> assertTrue(systemPrompt.contains("Java task guide")),
                    () -> assertFalse(systemPrompt.contains("# Complete guide")),
                    () -> assertFalse(systemPrompt.contains(body)),
                    () -> assertTrue(first.tools().stream().anyMatch(definition ->
                            definition.name().equals(SkillsExtension.READ_SKILL_TOOL_NAME))),
                    () -> assertEquals(1, persistedResults.size()),
                    () -> assertFalse(persistedResults.getFirst().isError()),
                    () -> assertEquals(body, text(persistedResults.getFirst())),
                    () -> assertEquals(1, secondRequestResults.size()),
                    () -> assertEquals(body, text(secondRequestResults.getFirst())));
        }
    }

    /** Executes one direct tool call with explicit 1.0 correlation identity and no cancellation. */
    private static ToolResult execute(AgentTool tool, JsonObject arguments) {
        SessionKey sessionKey = SessionKey.of("session");
        RunKey runKey = RunKey.of(sessionKey, "run");
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                runKey,
                "call-1",
                "exec-" + tool.definition().name(),
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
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
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            requests.add(request);
            MockModelProvider script = scripts.poll();
            return (script == null ? new MockModelProvider() : script).stream(request, cancellation, sink);
        }

        /** Returns a point-in-time request snapshot for first- and second-turn assertions. */
        private List<CompletionRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
