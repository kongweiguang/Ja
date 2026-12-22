/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.skills.source.InMemorySkillSource;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Multi-tenant isolation and fail-closed tests for {@link SkillScope} and
 * {@link SkillsExtension#scoped(SkillCatalogResolver)}.
 *
 * @author kongweiguang
 */
class ScopedSkillsExtensionTest {
    /** Verifies {@link SkillScope} defaults, helpers, and strict boundary validation. */
    @Test
    void skillScopeValidatesSegments() {
        String tooLong = "a".repeat(SkillScope.MAX_SEGMENT_LENGTH + 1);
        SkillScope exactMax = SkillScope.of("a".repeat(SkillScope.MAX_SEGMENT_LENGTH), "ns");
        SkillScope validPair = SkillScope.of("tenant-\uD83D\uDE80", "ns-\uD83D\uDE00");

        assertAll(
                () -> assertEquals("default", SkillScope.DEFAULT.tenantId()),
                () -> assertEquals("default", SkillScope.DEFAULT.namespace()),
                () -> assertEquals("default", SkillScope.forTenant("acme").namespace()),
                () -> assertEquals("acme", SkillScope.forTenant("acme").tenantId()),
                () -> assertEquals(SkillScope.MAX_SEGMENT_LENGTH, exactMax.tenantId().length()),
                () -> assertEquals("tenant-\uD83D\uDE80", validPair.tenantId()),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of(null, "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("  ", "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme ", "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme", " ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of(tooLong, "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme", tooLong)),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("ac\0me", "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme", "n\0s")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme\uD800", "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("\uD800x", "ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme", "\uDC00ns")),
                () -> assertThrows(SkillValidationException.class, () -> SkillScope.of("acme", "ns\uDC00")));
    }

    /** Verifies directory prompt truncation keeps complete {@code <skill>} nodes and closing XML tag. */
    @Test
    void directoryPromptTruncatesAtWholeSkillBoundariesAndPreservesClosingTag() {
        List<SkillDescriptor> many = new java.util.ArrayList<>();
        String longDesc = "d".repeat(400);
        for (int index = 0; index < 80; index++) {
            String name = String.format("skill-%02d", index);
            many.add(document(name, longDesc, "body", false).descriptor());
        }

        String rendered = SkillsExtension.renderDirectoryPrompt(many);
        int openTags = countOccurrences(rendered, "<skill>");
        int closeTags = countOccurrences(rendered, "</skill>");

        SkillCatalog catalog = new SkillCatalog(new InMemorySkillSource(
                "t", List.of(document("alpha", longDesc, "body", false))));
        SkillsExtension extension = SkillsExtension.scoped(key -> catalog);
        ContextContribution contribution = extension.snapshot()
                .contextContributors()
                .getFirst()
                .contribute(turnContext(new SessionKey("t", "u", "s")), CancellationToken.none())
                .toCompletableFuture()
                .join()
                .getFirst();

        String tight = SkillsExtension.renderDirectoryPrompt(many.subList(0, 3), 260);
        assertAll(
                () -> assertTrue(rendered.length() <= SkillsExtension.MAX_DIRECTORY_CHARS),
                () -> assertTrue(rendered.contains("<available_skills>\n")),
                () -> assertTrue(rendered.endsWith("</available_skills>")),
                () -> assertEquals(openTags, closeTags),
                () -> assertTrue(openTags > 0 && openTags < many.size()),
                () -> assertTrue(rendered.contains("skill-00")),
                () -> assertFalse(rendered.contains("skill-79")),
                () -> assertTrue(rendered.contains("additional skills omitted")),
                () -> assertTrue(tight.endsWith("</available_skills>")),
                () -> assertEquals(countOccurrences(tight, "<skill>"), countOccurrences(tight, "</skill>")),
                () -> assertTrue(contribution.maxTokens() > contribution.content().length()));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int offset = 0;
        while ((offset = text.indexOf(needle, offset)) >= 0) {
            count++;
            offset += needle.length();
        }
        return count;
    }

    /**
     * Verifies tenants with colliding skill names and tenant-only skills stay fully isolated in
     * both dynamic context contributions and {@code read_skill} invocations.
     */
    @Test
    void scopedExtensionIsolatesPromptsToolsAndDisabledSkillsPerTenant() {
        SkillCatalog tenantA = new SkillCatalog(new InMemorySkillSource("a", List.of(
                document("shared", "Shared A desc", "SHARED_A_BODY", false),
                document("only-a", "Only A desc", "ONLY_A_BODY", false),
                document("disabled-a", "Disabled A", "DISABLED_A_BODY", true))));
        SkillCatalog tenantB = new SkillCatalog(new InMemorySkillSource("b", List.of(
                document("shared", "Shared B desc", "SHARED_B_BODY", false),
                document("only-b", "Only B desc", "ONLY_B_BODY", false))));
        SkillCatalog emptyTenant = new SkillCatalog(new InMemorySkillSource("empty", List.of(
                document("hidden", "Hidden", "HIDDEN_BODY", true))));
        Map<String, SkillCatalog> byTenant = Map.of(
                "tenant-a", tenantA,
                "tenant-b", tenantB,
                "tenant-empty", emptyTenant);

        SkillsExtension extension = SkillsExtension.scoped(key -> byTenant.get(key.tenantId()));
        ExtensionSnapshot snapshot = extension.snapshot();
        ContextContributor contributor = snapshot.contextContributors().getFirst();
        AgentTool readTool = snapshot.tools().getFirst();

        SessionKey sessionA = new SessionKey("tenant-a", "u1", "s1");
        SessionKey sessionB = new SessionKey("tenant-b", "u2", "s2");
        SessionKey sessionEmpty = new SessionKey("tenant-empty", "u3", "s3");

        List<ContextContribution> contribA = contributor
                .contribute(turnContext(sessionA), CancellationToken.none())
                .toCompletableFuture()
                .join();
        List<ContextContribution> contribB = contributor
                .contribute(turnContext(sessionB), CancellationToken.none())
                .toCompletableFuture()
                .join();
        List<ContextContribution> contribEmpty = contributor
                .contribute(turnContext(sessionEmpty), CancellationToken.none())
                .toCompletableFuture()
                .join();

        ToolResult readSharedA = execute(readTool, sessionA, "shared");
        ToolResult readSharedB = execute(readTool, sessionB, "shared");
        ToolResult readCrossTenant = execute(readTool, sessionA, "only-b");
        ToolResult readDisabled = execute(readTool, sessionA, "disabled-a");
        String crossAvailable = readCrossTenant.text().substring(readCrossTenant.text().indexOf("Available skills:"));
        String disabledAvailable = readDisabled.text().substring(readDisabled.text().indexOf("Available skills:"));

        assertAll(
                () -> assertEquals(ResourceOwnership.BORROWED, extension.ownership()),
                () -> assertTrue(snapshot.promptSections().isEmpty()),
                () -> assertEquals(1, snapshot.contextContributors().size()),
                () -> assertTrue(readTool.flags().readOnly()),
                () -> assertTrue(readTool.flags().concurrencySafe()),
                () -> assertFalse(readTool.flags().prunable()),
                () -> assertEquals(1, contribA.size()),
                () -> assertTrue(contribA.getFirst().content().contains("<name>shared</name>")),
                () -> assertTrue(contribA.getFirst().content().contains("Shared A desc")),
                () -> assertTrue(contribA.getFirst().content().contains("<name>only-a</name>")),
                () -> assertFalse(contribA.getFirst().content().contains("only-b")),
                () -> assertFalse(contribA.getFirst().content().contains("disabled-a")),
                () -> assertFalse(contribA.getFirst().content().contains("SHARED_A_BODY")),
                () -> assertEquals("tenant-a", contribA.getFirst().scope()),
                () -> assertEquals(1, contribB.size()),
                () -> assertTrue(contribB.getFirst().content().contains("Shared B desc")),
                () -> assertTrue(contribB.getFirst().content().contains("<name>only-b</name>")),
                () -> assertFalse(contribB.getFirst().content().contains("only-a")),
                () -> assertTrue(contribEmpty.isEmpty()),
                () -> assertFalse(readSharedA.isError()),
                () -> assertEquals("SHARED_A_BODY", readSharedA.text()),
                () -> assertFalse(readSharedB.isError()),
                () -> assertEquals("SHARED_B_BODY", readSharedB.text()),
                () -> assertTrue(readCrossTenant.isError()),
                () -> assertFalse(crossAvailable.contains("only-b")),
                () -> assertFalse(crossAvailable.contains("disabled-a")),
                () -> assertTrue(crossAvailable.contains("only-a")),
                () -> assertTrue(readDisabled.isError()),
                () -> assertTrue(readDisabled.text().contains("disabled for model invocation")),
                () -> assertFalse(readDisabled.text().contains("DISABLED_A_BODY")),
                () -> assertFalse(disabledAvailable.contains("disabled-a")));
    }

    /** Verifies a {@code null} catalog from the resolver fails closed on both prompt and tool paths. */
    @Test
    void nullResolvedCatalogFailsClosed() {
        SkillsExtension extension = SkillsExtension.scoped(key -> null, ResourceOwnership.OWNED);
        ExtensionSnapshot snapshot = extension.snapshot();
        ContextContributor contributor = snapshot.contextContributors().getFirst();
        AgentTool readTool = snapshot.tools().getFirst();
        SessionKey unknownTenant = new SessionKey("unknown-tenant", "u1", "s1");

        CompletionException contribError = assertThrows(
                CompletionException.class,
                () -> contributor.contribute(turnContext(unknownTenant), CancellationToken.none())
                        .toCompletableFuture()
                        .join());
        CompletionException toolError = assertThrows(
                CompletionException.class,
                () -> execute(readTool, unknownTenant, "shared"));

        assertAll(
                () -> assertEquals(ResourceOwnership.OWNED, extension.ownership()),
                () -> assertInstanceOf(SkillSourceException.class, contribError.getCause()),
                () -> assertInstanceOf(SkillSourceException.class, toolError.getCause()));
    }

    /** Verifies reload advances version monotonically in scoped mode without dropping the resolver. */
    @Test
    void reloadInScopedModeBumpsVersionAndPreservesResolver() {
        InMemorySkillSource source = new InMemorySkillSource(
                "tenant-a", List.of(document("alpha", "Alpha", "ALPHA_BODY", false)));
        SkillCatalog catalog = new SkillCatalog(source);
        SkillsExtension extension = SkillsExtension.scoped(key -> catalog);

        ExtensionSnapshot v0 = extension.snapshot();
        source.register(document("beta", "Beta", "BETA_BODY", false));
        catalog.reload();
        ExtensionSnapshot v1 = extension.reload();

        ToolResult readBeta = execute(
                v1.tools().getFirst(), new SessionKey("tenant-a", "u", "s"), "beta");

        assertAll(
                () -> assertEquals(0L, v0.version()),
                () -> assertEquals(1L, v1.version()),
                () -> assertTrue(v1.promptSections().isEmpty()),
                () -> assertEquals("BETA_BODY", readBeta.text()));
    }

    /** Verifies cancellation is honored before invoking the tenant resolver. */
    @Test
    void scopedReadSkillHonorsCancellation() {
        SkillsExtension extension = SkillsExtension.scoped(key -> {
            throw new AssertionError("Resolver must not be called when already cancelled");
        });
        AgentTool tool = extension.snapshot().tools().getFirst();
        try (CancellationTokenSource cancellation = new CancellationTokenSource()) {
            cancellation.cancel("stop");
            SessionKey sessionKey = new SessionKey("tenant-a", "u", "s");
            ToolCallContext context = new ToolCallContext(
                    sessionKey,
                    RunKey.of(sessionKey, "run"),
                    "call-cancel",
                    "exec-cancel",
                    0,
                    cancellation,
                    ToolUpdateSink.noop());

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

    /** Verifies a shared {@link AgentRuntime} injects tenant-specific directories into dynamic context. */
    @Test
    void runtimeInjectsIsolatedSkillDirectoryPerTenantSession() throws Exception {
        Map<String, SkillCatalog> catalogs = Map.of(
                "tenant-a", new SkillCatalog(new InMemorySkillSource(
                        "a", List.of(document("only-a", "A guide", "A_BODY", false)))),
                "tenant-b", new SkillCatalog(new InMemorySkillSource(
                        "b", List.of(document("only-b", "B guide", "B_BODY", false)))));
        RecordingProvider provider = new RecordingProvider()
                .enqueue(new MockModelProvider().enqueueText("done-a"))
                .enqueue(new MockModelProvider().enqueueText("done-b"));

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .extension(SkillsExtension.scoped(key -> catalogs.get(key.tenantId())))
                .build()) {
            AgentSession sessionA = runtime.openSession(new SessionKey("tenant-a", "u", "sess-a"));
            AgentSession sessionB = runtime.openSession(new SessionKey("tenant-b", "u", "sess-b"));

            AgentResult<String> resultA = sessionA.prompt("hi A").result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            AgentResult<String> resultB = sessionB.prompt("hi B").result().toCompletableFuture().get(10, TimeUnit.SECONDS);

            List<CompletionRequest> requests = provider.requests();
            assertEquals(2, requests.size());
            String sysA = requests.get(0).systemPrompt();
            String dynA = requests.get(0).dynamicContextPrompt();
            String dynB = requests.get(1).dynamicContextPrompt();
            assertNotNull(dynA);
            assertNotNull(dynB);
            assertAll(
                    () -> assertEquals(RunState.COMPLETED, resultA.state()),
                    () -> assertEquals(RunState.COMPLETED, resultB.state()),
                    () -> assertTrue(sysA == null || !sysA.contains("<available_skills>")),
                    () -> assertTrue(dynA.contains("<name>only-a</name>")),
                    () -> assertFalse(dynA.contains("only-b")),
                    () -> assertTrue(dynB.contains("<name>only-b</name>")),
                    () -> assertFalse(dynB.contains("only-a")));
        }
    }

    /** Executes {@code read_skill} for the given session key and skill name. */
    private static ToolResult execute(AgentTool tool, SessionKey sessionKey, String skillName) {
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-" + skillName),
                "call-1",
                "exec-" + skillName,
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
        return tool.execute(
                context,
                JsonObject.builder().put("name", skillName).build(),
                CancellationToken.none(),
                ToolUpdateSink.noop())
                .toCompletableFuture()
                .join();
    }

    /** Creates one minimal valid {@link TurnContext}. */
    private static TurnContext turnContext(SessionKey sessionKey) {
        return new TurnContext(
                sessionKey,
                RunKey.of(sessionKey, "run-1"),
                0,
                ModelRef.mock("test-model"),
                ThinkingLevel.OFF,
                Usage.ZERO,
                Usage.ZERO,
                "default",
                null,
                List.of());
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

    /** Records provider requests and delegates each call to the next mock script. */
    private static final class RecordingProvider implements ModelProvider {
        private final Queue<MockModelProvider> scripts = new ConcurrentLinkedQueue<>();
        private final List<CompletionRequest> requests = new CopyOnWriteArrayList<>();

        private RecordingProvider enqueue(MockModelProvider provider) {
            scripts.add(provider);
            return this;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            requests.add(request);
            MockModelProvider script = scripts.poll();
            return (script == null ? new MockModelProvider() : script).stream(request, cancellation, sink);
        }

        private List<CompletionRequest> requests() {
            return List.copyOf(requests);
        }
    }
}
