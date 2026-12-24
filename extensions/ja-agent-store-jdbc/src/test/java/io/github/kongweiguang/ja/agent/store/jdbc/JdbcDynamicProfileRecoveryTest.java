/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.profile.AccessScope;
import io.github.kongweiguang.ja.agent.profile.InMemoryRunProfileRegistry;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileResolver;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * H2-backed recovery tests proving that dynamic profile snapshots and pinned prompts survive a
 * real JDBC restart without changing the physical schema.
 *
 * @author kongweiguang
 */
class JdbcDynamicProfileRecoveryTest {
    private static final long AWAIT_SECONDS = 10L;

    @Test
    @SuppressWarnings("unchecked")
    void h2RestartResumesV1WithPinnedPromptAfterV2Publish() throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(dataSource);
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("jdbc-hitl");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("jdbc_approval", executions);
        registry.register(RunProfile.builder("jdbc", model)
                .version("1")
                .systemPrompt("jdbc-v1")
                .toolScope(AccessScope.only(Set.of("jdbc_approval")))
                .build());
        RecordingProvider firstProvider = new RecordingProvider()
                .enqueueToolCall("jdbc-call", "jdbc_approval", JsonObject.empty());
        SessionKey key = new SessionKey("tenant", "user", "jdbc-restart");
        String runId;
        try (AgentRuntime runtime = runtime(
                registry, firstProvider, new JdbcAgentStore(dataSource), "jdbc", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("jdbc-op").profileId("jdbc").build());
            awaitSuspension(session, run);
            runId = run.runId();
        }

        registry.register(RunProfile.builder("jdbc", model)
                .version("2")
                .systemPrompt("jdbc-v2")
                .toolScope(AccessScope.only(Set.of("jdbc_approval")))
                .build());
        RecordingProvider restartedProvider = new RecordingProvider().enqueueText("jdbc-recovered");
        try (AgentRuntime runtime = runtime(
                registry, restartedProvider, new JdbcAgentStore(dataSource), "jdbc", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> restored = (AgentRun<String>) session.findRun(runId).orElseThrow();
            SuspensionBatch batch = session.openSuspension(runId).orElseThrow();
            approve(session, restored, batch);
            assertEquals(RunState.COMPLETED, await(restored).state());
            assertEquals(1, executions.get());
            assertEquals("jdbc-v1", restartedProvider.recordedRequests().getFirst().systemPrompt());
        }
    }

    @Test
    void h2RestartFailsClosedWhenActiveProfileIsDeleted() throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(dataSource);
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("jdbc-delete");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("jdbc_delete_tool", executions);
        registry.register(RunProfile.builder("jdbc-delete", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("jdbc_delete_tool")))
                .build());
        RecordingProvider firstProvider = new RecordingProvider()
                .enqueueToolCall("jdbc-delete-call", "jdbc_delete_tool", JsonObject.empty())
                .enqueueText("must-not-run");
        SessionKey key = new SessionKey("tenant", "user", "jdbc-delete");
        String runId;
        try (AgentRuntime runtime = runtime(
                registry, firstProvider, new JdbcAgentStore(dataSource), "jdbc-delete", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("jdbc-delete-op").profileId("jdbc-delete").build());
            awaitSuspension(session, run);
            runId = run.runId();
        }

        registry.remove("jdbc-delete");
        RecordingProvider restartedProvider = new RecordingProvider().enqueueText("must-not-run");
        try (AgentRuntime runtime = runtime(
                registry, restartedProvider, new JdbcAgentStore(dataSource), "jdbc-delete", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<?> restored = session.findRun(runId).orElseThrow();
            SuspensionBatch batch = session.openSuspension(runId).orElseThrow();
            approve(session, restored, batch);
            assertFailsClosed(restored);
            assertEquals(0, executions.get());
        }
    }

    @Test
    void legacyV2SnapshotRoundTripsThroughH2AndFingerprintVerification() {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcAgentSchema.install(dataSource);
        JdbcAgentStore store = new JdbcAgentStore(dataSource);
        SessionKey key = new SessionKey("tenant", "user", "legacy-v2");
        store.create(key, "legacy", Map.of());
        ModelRef model = ModelRef.mock("legacy-model");
        RunProfile profile = RunProfile.builder("legacy", model)
                .version("1")
                .systemPrompt("legacy-prompt")
                .build();
        String fingerprint = RunFingerprints.profileV2(profile);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1", fingerprint, key, "v2");
        RunKey runKey = RunKey.of(key, "legacy-run");
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        ExecutionFence fence = new ExecutionFence("owner", 0L, now.plus(Duration.ofMinutes(5)));
        SessionEntry entry = SessionEntry.message(
                "legacy-entry", key.sessionId(), null, 1L, UserMessage.text("legacy"), now);
        StoredRun initialRun = new StoredRun(
                runKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                entry.id(),
                null,
                snapshot,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                now,
                now,
                null,
                null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.PREPARE_TURN,
                0,
                entry.id(),
                null,
                null,
                snapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        store.start(new StartRunCommand(
                key,
                0L,
                null,
                EntryBatch.single(entry),
                initialRun,
                checkpoint,
                "legacy-op",
                "legacy-request",
                fence,
                List.of()));

        RunProfileSnapshot decoded = store.findRun(runKey).orElseThrow().profile();
        assertEquals(snapshot, decoded);
        assertEquals("v2", decoded.fingerprintVersion());
        assertTrue(RunFingerprints.matches(profile, decoded));
        assertTrue(RunFingerprints.matches(profile, RunProfileSnapshot.fromProfile(
                profile, "1", RunFingerprints.profile(profile), key, "v3")));
    }

    private static AgentRuntime runtime(
            RunProfileResolver resolver,
            ModelProvider provider,
            AgentStore store,
            String defaultProfileId,
            AgentTool... tools) {
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .profileResolver(resolver)
                .defaultProfile(defaultProfileId)
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .autoRecovery(false)
                .shutdownTimeout(Duration.ofMillis(200));
        for (AgentTool tool : tools) {
            builder.tool(tool);
        }
        return builder.build();
    }

    private static AgentTool approvalTool(String name, AtomicInteger executions) {
        ToolDefinition definition = new ToolDefinition(
                name, "approval test tool", JsonObject.builder().put("type", "object").build());
        ToolFlags flags = ToolFlags.builder()
                .readOnly(false)
                .concurrencySafe(false)
                .requiresApproval(true)
                .replayPolicy(ReplayPolicy.NEVER)
                .build();
        return new AgentTool() {
            @Override
            public ToolDefinition definition() {
                return definition;
            }

            @Override
            public ToolFlags flags() {
                return flags;
            }

            @Override
            public CompletableFuture<ToolResult> execute(
                    ToolCallContext context,
                    JsonObject arguments,
                    CancellationToken cancellation,
                    ToolUpdateSink updates) {
                executions.incrementAndGet();
                return CompletableFuture.completedFuture(ToolResult.text("ok"));
            }
        };
    }

    private static SuspensionBatch awaitSuspension(AgentSession session, AgentRun<?> run)
            throws Exception {
        awaitUntil("suspension", () -> run.state() == RunState.SUSPENDED);
        return session.openSuspension(run.runId()).orElseThrow();
    }

    private static void approve(AgentSession session, AgentRun<?> run, SuspensionBatch batch) {
        SuspensionItem item = batch.items().getFirst();
        session.submitSuspension(
                run.runId(),
                batch.batchId(),
                new SuspensionSubmission(
                        item.itemId(),
                        batch.revision(),
                        "jdbc-approval-op",
                        "operator",
                        new ApprovalAnswer(true, "approved")));
    }

    private static void assertFailsClosed(AgentRun<?> run) throws Exception {
        awaitUntil("fail-closed completion", () -> run.result().toCompletableFuture().isDone());
        assertFalse(run.state() == RunState.COMPLETED);
        assertTrue(run.result().toCompletableFuture().isCompletedExceptionally()
                || run.state() == RunState.FAILED);
    }

    private static <T> AgentResult<T> await(AgentRun<T> run) throws Exception {
        return run.result().toCompletableFuture().get(AWAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static void awaitUntil(String description, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    /** Small request-recording provider local to this module's tests. */
    private static final class RecordingProvider implements ModelProvider {
        private final Queue<MockModelProvider> scripts = new ConcurrentLinkedQueue<>();
        private final List<CompletionRequest> requests = new CopyOnWriteArrayList<>();

        private RecordingProvider enqueueText(String... chunks) {
            scripts.add(new MockModelProvider().enqueueText(chunks));
            return this;
        }

        private RecordingProvider enqueueToolCall(String id, String name, JsonObject arguments) {
            scripts.add(new MockModelProvider().enqueueToolCall(id, name, arguments));
            return this;
        }

        private List<CompletionRequest> recordedRequests() {
            return List.copyOf(requests);
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return ModelCapabilities.openAiOfficialDefaults();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            requests.add(request);
            MockModelProvider script = scripts.poll();
            return (script == null ? new MockModelProvider() : script)
                    .stream(request, cancellation, sink);
        }
    }
}
