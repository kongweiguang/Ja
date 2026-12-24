/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunOptions;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * Real-runtime integration coverage for dynamic profile isolation, pinned recovery, and fail-closed
 * authorization. Providers are deterministic test doubles only; the session, engine, stores, and
 * recovery paths are the production implementations.
 *
 * @author kongweiguang
 */
class DynamicProfileIntegrationTest {
    private static final long AWAIT_SECONDS = 10L;

    @Test
    void pureDynamicRuntimeRunsWithoutStaticModelOrProfile() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("dynamic-model");
        registry.register(RunProfile.builder("dynamic", model)
                .version("7.2")
                .systemPrompt("dynamic-v1-prompt")
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("done");
        SessionKey key = new SessionKey("tenant", "user", "pure-dynamic");

        try (AgentRuntime runtime = runtime(registry, provider, new InMemoryAgentStore(), "dynamic")) {
            assertNull(runtime.model());
            assertNull(runtime.defaultProfile());
            assertTrue(runtime.validate().isValid());
            assertTrue(runtime.validateProfile(key, "dynamic").isValid());
            assertTrue(runtime.describeProfile(key, "dynamic").isPresent());
            assertTrue(runtime.describe().profiles().isEmpty());

            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("hello")
                    .operationKey("pure-op")
                    .profileId("dynamic")
                    .build());
            AgentResult<String> result = await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("dynamic-v1-prompt", provider.recordedRequests().getFirst().systemPrompt());
        }
    }

    @Test
    void hotUpdateKeepsPinnedPromptAndCallerRetryIdentity() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("hot-model");
        registry.register(RunProfile.builder("hot", model)
                .version("1")
                .systemPrompt("prompt-v1")
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("first")
                .enqueueText("second");
        SessionKey key = new SessionKey("tenant", "user", "hot-retry");

        try (AgentRuntime runtime = runtime(registry, provider, new InMemoryAgentStore(), "hot")) {
            AgentSession session = runtime.openSession(key);
            RunRequest<String> request = RunRequest.<String>builder()
                    .text("same")
                    .operationKey("same-op")
                    .profileId("hot")
                    .build();
            AgentRun<String> first = session.start(request);
            assertEquals(RunState.COMPLETED, await(first).state());
            registry.register(RunProfile.builder("hot", model)
                    .version("2")
                    .systemPrompt("prompt-v2")
                    .build());
            AgentRun<String> replay = session.start(request);
            assertEquals(first.runId(), replay.runId());
            assertEquals(1, provider.recordedRequests().size());
            assertThrows(SessionConflictException.class, () -> session.start(RunRequest.<String>builder()
                    .text("different")
                    .operationKey("same-op")
                    .profileId("hot")
                    .build()));
            assertThrows(SessionConflictException.class, () -> session.start(RunRequest.<String>builder()
                    .text("same")
                    .operationKey("same-op")
                    .profileId("hot")
                    .options(RunOptions.builder().maxTokens(123).build())
                    .build()));
            assertThrows(SessionConflictException.class, () -> session.start(RunRequest.<String>builder()
                    .text("same")
                    .operationKey("same-op")
                    .profileId("missing-other-profile")
                    .build()));
        }
    }

    @Test
    void revokedActiveProfileFailsRecoveryClosed() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("revoke-model");
        registry.register(RunProfile.builder("revoke", model)
                .version("1")
                .systemPrompt("pinned")
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("done");
        SessionKey key = new SessionKey("tenant", "user", "revoke");

        try (AgentRuntime runtime = runtime(registry, provider, new InMemoryAgentStore(), "revoke")) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("hello")
                    .operationKey("revoke-op")
                    .profileId("revoke")
                    .build());
            await(run);
            registry.remove("revoke");
            assertTrue(runtime.resolveProfile(key, "revoke").isEmpty());
            assertFalse(runtime.validateProfile(key, "revoke").isValid());
        }
    }

    @Test
    void suspendedV1ResumeUsesPinnedPromptAfterV2Publish() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("hitl-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("approve_me", executions);
        registry.register(RunProfile.builder("hitl", model)
                .version("1")
                .systemPrompt("prompt-v1")
                .toolScope(AccessScope.only(Set.of("approve_me")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-1", "approve_me", JsonObject.empty())
                .enqueueText("approved");
        SessionKey key = new SessionKey("tenant", "user", "hitl-same-jvm");

        try (AgentRuntime runtime = runtime(registry, provider, new InMemoryAgentStore(), "hitl", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run")
                    .operationKey("hitl-op")
                    .profileId("hitl")
                    .build());
            SuspensionBatch batch = awaitSuspension(session, run);
            registry.register(RunProfile.builder("hitl", model)
                    .version("2")
                    .systemPrompt("prompt-v2")
                    .toolScope(AccessScope.only(Set.of("approve_me")))
                    .build());
            approve(session, run, batch);
            assertEquals(RunState.COMPLETED, await(run).state());
            assertEquals(1, executions.get());
            assertEquals(2, provider.recordedRequests().size());
            assertTrue(provider.recordedRequests().stream()
                    .allMatch(request -> "prompt-v1".equals(request.systemPrompt())));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void suspendedV1ResumeUsesPinnedPromptAfterJsonlRestart() throws Exception {
        Path directory = Files.createTempDirectory("ja-dynamic-jsonl");
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("jsonl-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("approve_jsonl", executions);
        registry.register(RunProfile.builder("jsonl", model)
                .version("1")
                .systemPrompt("jsonl-v1")
                .toolScope(AccessScope.only(Set.of("approve_jsonl")))
                .build());
        Phase9TestFixtures.ScriptedProvider firstProvider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-jsonl", "approve_jsonl", JsonObject.empty());
        SessionKey key = new SessionKey("tenant", "user", "jsonl-restart");
        String runId;
        try (AgentRuntime runtime = runtime(
                registry, firstProvider, new JsonlAgentStore(directory), "jsonl", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run")
                    .operationKey("jsonl-op")
                    .profileId("jsonl")
                    .build());
            awaitSuspension(session, run);
            runId = run.runId();
        }

        registry.register(RunProfile.builder("jsonl", model)
                .version("2")
                .systemPrompt("jsonl-v2")
                .toolScope(AccessScope.only(Set.of("approve_jsonl")))
                .build());
        Phase9TestFixtures.ScriptedProvider restartedProvider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("after-restart");
        try (AgentRuntime runtime = runtime(
                registry, restartedProvider, new JsonlAgentStore(directory), "jsonl", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> restored = (AgentRun<String>) session.findRun(runId).orElseThrow();
            SuspensionBatch batch = session.openSuspension(runId).orElseThrow();
            approve(session, restored, batch);
            assertEquals(RunState.COMPLETED, await(restored).state());
            assertEquals(1, executions.get());
            assertEquals("jsonl-v1", restartedProvider.recordedRequests().getFirst().systemPrompt());
        }
    }

    @Test
    void concurrentProfilesDoNotShareFrozenPoliciesOrPrompts() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("shared-model");
        ContextPolicy contextA = ContextPolicy.fromBudget(new ContextBudget(32_000, 1_000, 0.70, 2));
        ContextPolicy contextB = ContextPolicy.fromBudget(new ContextBudget(64_000, 2_000, 0.80, 3));
        registry.register(RunProfile.builder("a", model)
                .version("a1")
                .systemPrompt("prompt-a")
                .contextPolicy(contextA)
                .approvalConstraints(ApprovalConstraints.builder()
                        .timeout(Duration.ofMinutes(5))
                        .revision("a")
                        .build())
                .maxTurns(1)
                .defaultBudget(RunBudget.builder().maxModelCalls(1).build())
                .build());
        registry.register(RunProfile.builder("b", model)
                .version("b1")
                .systemPrompt("prompt-b")
                .contextPolicy(contextB)
                .approvalConstraints(ApprovalConstraints.builder()
                        .timeout(Duration.ofMinutes(10))
                        .revision("b")
                        .build())
                .maxTurns(3)
                .defaultBudget(RunBudget.builder().maxModelCalls(2).build())
                .build());
        Phase9TestFixtures.ScriptedProvider providerA = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("A");
        Phase9TestFixtures.ScriptedProvider providerB = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("B");
        Phase9TestFixtures.SessionRoutingProvider router =
                new Phase9TestFixtures.SessionRoutingProvider()
                        .register("session-a", providerA)
                        .register("session-b", providerB);

        try (AgentRuntime runtime = runtime(registry, router, new InMemoryAgentStore(), "a")) {
            AgentSession sessionA = runtime.openSession(new SessionKey("t", "u", "session-a"));
            AgentSession sessionB = runtime.openSession(new SessionKey("t", "u", "session-b"));
            AgentRun<String> runA = sessionA.start(RunRequest.<String>builder()
                    .text("A").operationKey("op-a").profileId("a").build());
            AgentRun<String> runB = sessionB.start(RunRequest.<String>builder()
                    .text("B").operationKey("op-b").profileId("b").build());
            assertEquals(RunState.COMPLETED, await(runA).state());
            assertEquals(RunState.COMPLETED, await(runB).state());

            RunProfileSnapshot snapshotA = runtime.store().findRun(runA.runKey()).orElseThrow().profile();
            RunProfileSnapshot snapshotB = runtime.store().findRun(runB.runKey()).orElseThrow().profile();
            assertEquals(contextA, snapshotA.contextPolicy());
            assertEquals(contextB, snapshotB.contextPolicy());
            assertEquals(1, snapshotA.maxTurns());
            assertEquals(3, snapshotB.maxTurns());
            assertEquals(1, snapshotA.budget().maxModelCalls());
            assertEquals(2, snapshotB.budget().maxModelCalls());
            assertEquals(Duration.ofMinutes(5), snapshotA.approvalConstraints().timeout());
            assertEquals(Duration.ofMinutes(10), snapshotB.approvalConstraints().timeout());
            assertEquals("prompt-a", providerA.recordedRequests().getFirst().systemPrompt());
            assertEquals("prompt-b", providerB.recordedRequests().getFirst().systemPrompt());
        }
    }

    @Test
    void tightenedApprovalDeadlineAndRevisionRejectOldApproval() throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(
                Instant.parse("2026-01-01T00:00:00Z"));
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("tighten-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("tighten_tool", executions);
        registry.register(RunProfile.builder("tighten", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("tighten_tool")))
                .approvalConstraints(ApprovalConstraints.builder()
                        .timeout(Duration.ofHours(1))
                        .revision("v1")
                        .build())
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-tighten", "tighten_tool", JsonObject.empty())
                .enqueueText("after-rejection");
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        SessionKey key = new SessionKey("t", "u", "tighten");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("tighten")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(store)
                .clock(clock)
                .tool(tool)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("tighten-op").profileId("tighten").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            Instant originalExpiry = batch.items().getFirst().expiresAt();
            registry.register(RunProfile.builder("tighten", model)
                    .version("2")
                    .toolScope(AccessScope.only(Set.of("tighten_tool")))
                    .approvalConstraints(ApprovalConstraints.builder()
                            .timeout(Duration.ofMinutes(10))
                            .revision("v2")
                            .build())
                    .build());
            clock.advance(Duration.ofMinutes(30));
            approve(session, run, batch);

            awaitUntil("tightened rejection", () -> store.findIntents(run.runKey(), batch.batchId())
                    .getFirst().state() == ToolIntentState.REJECTED);
            assertEquals(0, executions.get());
            assertEquals(originalExpiry, store.findBatch(run.runKey(), batch.batchId())
                    .orElseThrow().items().getFirst().expiresAt());
            assertEquals(RunState.COMPLETED, await(run).state());
        }
    }

    @Test
    void guardrailApprovalSummaryCannotBypassProjectorRedaction() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("redaction-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Phase9TestFixtures.tool(
                "redact_tool",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (context, arguments) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("ok"));
                });
        registry.register(RunProfile.builder("redact", model)
                .toolScope(AccessScope.only(Set.of("redact_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-redact", "redact_tool", JsonObject.builder()
                        .put("secret", JsonString.of("raw-secret"))
                        .put("rawField", JsonString.of("raw-value"))
                        .build());
        SessionKey key = new SessionKey("t", "u", "redaction");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("redact")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore())
                .tool(tool)
                .guardrail((context, currentTool, arguments) ->
                        new GuardrailDecision.AskApproval(
                                "review-reason",
                                JsonObject.builder()
                                        .put("secret", JsonString.of("raw-secret"))
                                        .put("rawField", JsonString.of("raw-value"))
                                        .build()))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("redact-op").profileId("redact").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            ApprovalRequest request = (ApprovalRequest) batch.items().getFirst().request();
            assertEquals("review-reason", request.reason());
            String summary = request.argumentSummary().toString();
            assertFalse(summary.contains("raw-secret"));
            assertFalse(summary.contains("raw-value"));
            assertEquals(0, executions.get());
        }
    }

    @Test
    void subRunNarrowsV3ProfileAndReplaysCallerOperationAfterHotUpdate() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("subrun-model");
        ContextPolicy parentContext = ContextPolicy.fromBudget(new ContextBudget(32_000, 1_000, 0.7, 2));
        ContextPolicy childContext = ContextPolicy.fromBudget(new ContextBudget(16_000, 500, 0.6, 1));
        registry.register(RunProfile.builder("parent", model)
                .version("parent-1")
                .systemPrompt("parent-prompt")
                .contextPolicy(parentContext)
                .maxTurns(4)
                .defaultBudget(RunBudget.builder().maxModelCalls(5).build())
                .approvalConstraints(ApprovalConstraints.builder()
                        .timeout(Duration.ofMinutes(30))
                        .revision("parent")
                        .build())
                .build());
        registry.register(RunProfile.builder("child", model)
                .version("child-7")
                .systemPrompt("child-prompt-v1")
                .toolScope(AccessScope.only(Set.of("child_tool")))
                .contextPolicy(childContext)
                .maxTurns(2)
                .defaultBudget(RunBudget.builder().maxModelCalls(2).build())
                .approvalConstraints(ApprovalConstraints.builder()
                        .timeout(Duration.ofMinutes(10))
                        .revision("child")
                        .build())
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("parent-done")
                .enqueueText("child-done");
        SessionKey key = new SessionKey("t", "u", "subrun");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("parent")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore())
                .enableSubtaskTool(true)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> parent = session.start(RunRequest.<String>builder()
                    .text("parent").operationKey("parent-op").profileId("parent").build());
            assertEquals(RunState.COMPLETED, await(parent).state());
            ChildRunRequest<String> request = ChildRunRequest.<String>builder()
                    .profileId("child")
                    .task("child-task")
                    .operationKey("child-op")
                    .build();
            ChildRunHandle<String> child = session.spawnChild(parent.runId(), request);
            ChildRunResult<String> childResult = child.result().toCompletableFuture()
                    .get(AWAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.terminalState());

            RunProfileSnapshot snapshot = runtime.store()
                    .findRun(child.childRunKey()).orElseThrow().profile();
            assertEquals("child-7", snapshot.version());
            assertEquals("v3", snapshot.fingerprintVersion());
            assertEquals(AccessScope.only(Set.of("child_tool")), snapshot.toolScope());
            assertEquals(childContext, snapshot.contextPolicy());
            assertEquals(2, snapshot.maxTurns());
            assertEquals(2, snapshot.budget().maxModelCalls());
            assertEquals(Duration.ofMinutes(10), snapshot.approvalConstraints().timeout());
            assertTrue(provider.recordedRequests().stream()
                    .anyMatch(requestItem -> "child-prompt-v1".equals(requestItem.systemPrompt())));

            int requestsBeforeRetry = provider.recordedRequests().size();
            registry.register(RunProfile.builder("child", model)
                    .version("child-8")
                    .systemPrompt("child-prompt-v2")
                    .toolScope(AccessScope.only(Set.of("child_tool")))
                    .build());
            ChildRunHandle<String> replay = session.spawnChild(parent.runId(), request);
            assertEquals(child.childRunKey(), replay.childRunKey());
            assertEquals(requestsBeforeRetry, provider.recordedRequests().size());
            assertThrows(SessionConflictException.class, () -> session.spawnChild(
                    parent.runId(),
                    ChildRunRequest.<String>builder()
                            .profileId("child")
                            .task("changed-task")
                            .operationKey("child-op")
                            .build()));
        }
    }

    @Test
    void deletedActiveProfileFailsClosedOnApprovalResume() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("delete-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("delete_tool", executions);
        registry.register(RunProfile.builder("delete", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("delete_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-delete", "delete_tool", JsonObject.empty())
                .enqueueText("must-not-run");
        SessionKey key = new SessionKey("t", "u", "delete");

        try (AgentRuntime runtime = runtime(registry, provider, new InMemoryAgentStore(), "delete", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("delete-op").profileId("delete").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            registry.remove("delete");
            approve(session, run, batch);
            assertFailsClosed(run);
            assertEquals(0, executions.get());
        }
    }

    @Test
    void revokingLastToolOrModelFailsClosedWithoutAllowAllFallback() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("revoke-tool-model");
        ModelRef otherModel = ModelRef.mock("other-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("revoke_tool", executions);
        registry.register(RunProfile.builder("revoke-scope", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("revoke_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-revoke", "revoke_tool", JsonObject.empty())
                .enqueueText("must-not-run");
        SessionKey key = new SessionKey("t", "u", "revoke-scope");

        try (AgentRuntime runtime = runtime(
                registry, provider, new InMemoryAgentStore(), "revoke-scope", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("revoke-scope-op").profileId("revoke-scope").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            registry.register(RunProfile.builder("revoke-scope", otherModel)
                    .version("2")
                    .candidateModels(List.of(otherModel))
                    .toolScope(AccessScope.none())
                    .build());
            approve(session, run, batch);
            assertFailsClosed(run);
            assertEquals(0, executions.get());
            assertFalse(AccessScope.none().permits("revoke_tool"));
        }
    }

    @Test
    void missingHistoricalVersionAndTransientResolverHaveDistinctRecoverySemantics() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("history-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("history_tool", executions);
        registry.register(RunProfile.builder("history", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("history_tool")))
                .build());
        SwitchableResolver resolver = new SwitchableResolver(registry);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-history", "history_tool", JsonObject.empty())
                .enqueueText("recovered");
        InMemoryAgentStore store = new InMemoryAgentStore();
        SessionKey key = new SessionKey("t", "u", "history");

        try (AgentRuntime runtime = runtime(resolver, provider, store, "history", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("history-op").profileId("history").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            resolver.missingHistory = true;
            approve(session, run, batch);
            assertFailsClosed(run);
            assertEquals(0, executions.get());
        }

        // A fresh suspended run demonstrates that a retryable resolver error is non-terminal and
        // that the same durable run can recover after the registry becomes healthy again.
        SwitchableResolver transientResolver = new SwitchableResolver(registry);
        Phase9TestFixtures.ScriptedProvider transientProvider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-transient", "history_tool", JsonObject.empty())
                .enqueueText("recovered");
        InMemoryAgentStore transientStore = new InMemoryAgentStore();
        SessionKey transientKey = new SessionKey("t", "u", "transient");
        try (AgentRuntime runtime = runtime(
                transientResolver, transientProvider, transientStore, "history", tool)) {
            AgentSession session = runtime.openSession(transientKey);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("transient-op").profileId("history").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            transientResolver.failure = JaException.providerError("temporary", true, 503, null);
            StoredRun stored = transientStore.findRun(run.runKey()).orElseThrow();
            RunCheckpoint checkpoint = transientStore.findCheckpoint(run.runKey()).orElseThrow();
            RecoveryValidator validator = new RecoveryValidator(
                    transientResolver,
                    ProfileCeiling.unrestricted(),
                    ignored -> Optional.empty(),
                    ignored -> true,
                    ignored -> true,
                    () -> new io.github.kongweiguang.ja.agent.tool.ToolCatalog().register(tool).freeze(),
                    (runKey, contractId) -> Optional.empty());
            RecoveryValidationResult rejected = validator.validateActiveAuthorization(
                    stored, checkpoint.profile());
            assertTrue(rejected instanceof RecoveryValidationResult.Rejected);
            assertFalse(((RecoveryValidationResult.Rejected) rejected).terminal());
            transientResolver.failure = null;
            RecoveryValidationResult valid = validator.validateActiveAuthorization(
                    stored, checkpoint.profile());
            assertTrue(valid instanceof RecoveryValidationResult.Valid);
            approve(session, run, batch);
            assertEquals(RunState.COMPLETED, await(run).state());
            assertEquals(1, executions.get());
        }
    }

    @Test
    void outcomeUnknownOperatorRetryRechecksActiveAuthorization() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("unknown-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Phase9TestFixtures.tool(
                "unknown_tool",
                ToolFlags.builder()
                        .readOnly(false)
                        .concurrencySafe(false)
                        .replayPolicy(ReplayPolicy.NEVER)
                        .build(),
                (context, arguments) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.failedFuture(
                            new ToolOutcomeUnknownException("side effect outcome unknown"));
                });
        registry.register(RunProfile.builder("unknown", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("unknown_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-unknown", "unknown_tool", JsonObject.empty())
                .enqueueText("must-not-run");
        InMemoryAgentStore store = new InMemoryAgentStore();
        SessionKey key = new SessionKey("t", "u", "unknown");

        try (AgentRuntime runtime = runtime(registry, provider, store, "unknown", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("unknown-op").profileId("unknown").build());
            awaitUntil("outcome unknown", () -> store.findRun(run.runKey())
                    .map(stored -> stored.state() == RunState.OUTCOME_UNKNOWN)
                    .orElse(false));
            StoredRun unknown = store.findRun(run.runKey()).orElseThrow();
            String batchId = store.findCheckpoint(run.runKey()).orElseThrow().batchId();
            registry.register(RunProfile.builder("unknown", model)
                    .version("2")
                    .toolScope(AccessScope.none())
                    .build());
            assertThrows(JaException.class, () -> session.resolveUnknownOutcome(
                    new OutcomeResolutionRequest(
                            run.runKey(),
                            batchId,
                            0,
                            unknown.revision(),
                            OutcomeDisposition.AUTHORIZE_RETRY,
                            "operator",
                            "retry",
                            "unknown-resolution-op",
                            null)));
            assertEquals(RunState.OUTCOME_UNKNOWN, store.findRun(run.runKey()).orElseThrow().state());
            assertEquals(1, executions.get());
        }
    }

    @Test
    void requiredToolsTighteningInvalidatesPreTighteningApproval() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("required-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Phase9TestFixtures.tool(
                "required_tool",
                ToolFlags.builder().readOnly(false).replayPolicy(ReplayPolicy.NEVER).build(),
                (context, arguments) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("ok"));
                });
        registry.register(RunProfile.builder("required", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("required_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-required", "required_tool", JsonObject.empty())
                .enqueueText("after-rejection");
        SessionKey key = new SessionKey("t", "u", "required");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("required")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore())
                .tool(tool)
                .guardrail((context, currentTool, arguments) ->
                        new GuardrailDecision.AskApproval("initial-review", JsonObject.empty()))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("required-op").profileId("required").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            registry.register(RunProfile.builder("required", model)
                    .version("2")
                    .toolScope(AccessScope.only(Set.of("required_tool")))
                    .approvalConstraints(ApprovalConstraints.builder()
                            .requireTool("required_tool")
                            .revision("required-v2")
                            .build())
                    .build());
            approve(session, run, batch);
            awaitUntil("required-tool rejection", () -> runtime.store()
                    .findIntents(run.runKey(), batch.batchId())
                    .getFirst().state() == ToolIntentState.REJECTED);
            assertEquals(0, executions.get());
        }
    }

    @Test
    void profileTurnLimitIsEnforcedAtTheNextTurn() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("turn-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Phase9TestFixtures.readOnlyTool("turn_tool", arguments -> {
            executions.incrementAndGet();
            return "ok";
        });
        registry.register(RunProfile.builder("turn", model)
                .version("1")
                .maxTurns(1)
                .toolScope(AccessScope.only(Set.of("turn_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-turn", "turn_tool", JsonObject.empty())
                .enqueueText("must-not-run");
        SessionKey key = new SessionKey("t", "u", "turn");

        try (AgentRuntime runtime = runtime(registry, provider, new InMemoryAgentStore(), "turn", tool)) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("turn-op").profileId("turn").build());
            AgentResult<String> result = await(run);
            assertEquals(RunState.FAILED, result.state());
            assertEquals(1, executions.get());
            assertEquals(1, provider.recordedRequests().size());
            assertTrue(result.failure().getMessage().contains("maximum turn limit: 1"));
        }
    }

    @Test
    void childRecoveryKeepsPinnedVersionAndPromptAcrossHotUpdate() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("child-recovery-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("child_approval", executions);
        registry.register(RunProfile.builder("parent-recovery", model)
                .version("parent-1")
                .systemPrompt("parent-recovery-prompt")
                .build());
        registry.register(RunProfile.builder("child-recovery", model)
                .version("child-1")
                .systemPrompt("child-recovery-v1")
                .toolScope(AccessScope.only(Set.of("child_approval")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("parent-done")
                .enqueueToolCall("child-call", "child_approval", JsonObject.empty())
                .enqueueText("child-done");
        SessionKey key = new SessionKey("t", "u", "child-recovery");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("parent-recovery")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore())
                .tool(tool)
                .enableSubtaskTool(true)
                .autoRecovery(false)
                .build()) {
            AgentSession parentSession = runtime.openSession(key);
            AgentRun<String> parent = parentSession.start(RunRequest.<String>builder()
                    .text("parent").operationKey("parent-recovery-op")
                    .profileId("parent-recovery").build());
            assertEquals(RunState.COMPLETED, await(parent).state());
            ChildRunHandle<String> child = parentSession.spawnChild(
                    parent.runId(),
                    ChildRunRequest.<String>builder()
                            .profileId("child-recovery")
                            .task("child-task")
                            .operationKey("child-recovery-op")
                            .build());
            awaitUntil("child suspension", () -> runtime.store()
                    .findRun(child.childRunKey())
                    .map(stored -> stored.state() == RunState.SUSPENDED)
                    .orElse(false));
            AgentSession childSession = runtime.openSession(child.childRunKey().sessionKey());
            SuspensionBatch batch = childSession.openSuspension(child.childRunKey().runId())
                    .orElseThrow();
            registry.register(RunProfile.builder("child-recovery", model)
                    .version("child-2")
                    .systemPrompt("child-recovery-v2")
                    .toolScope(AccessScope.only(Set.of("child_approval")))
                    .build());
            approve(childSession, childSession.findRun(child.childRunKey().runId()).orElseThrow(), batch);
            assertEquals(RunState.COMPLETED, child.result().toCompletableFuture()
                    .get(AWAIT_SECONDS, TimeUnit.SECONDS).terminalState());
            assertEquals(1, executions.get());
            assertTrue(provider.recordedRequests().stream()
                    .anyMatch(request -> "child-recovery-v1".equals(request.systemPrompt())));
            assertFalse(provider.recordedRequests().stream()
                    .anyMatch(request -> "child-recovery-v2".equals(request.systemPrompt())));
        }
    }

    @Test
    void concurrentChildRetriesShareOneDurableRun() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("concurrent-child-model");
        registry.register(RunProfile.builder("concurrent-parent", model)
                .version("1")
                .build());
        registry.register(RunProfile.builder("concurrent-child", model)
                .version("1")
                .systemPrompt("concurrent-child-prompt")
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("parent-done")
                .enqueueText("child-done");
        SessionKey key = new SessionKey("t", "u", "concurrent-child");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("concurrent-parent")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore())
                .enableSubtaskTool(true)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> parent = session.start(RunRequest.<String>builder()
                    .text("parent").operationKey("concurrent-parent-op")
                    .profileId("concurrent-parent").build());
            assertEquals(RunState.COMPLETED, await(parent).state());
            ChildRunRequest<String> request = ChildRunRequest.<String>builder()
                    .profileId("concurrent-child")
                    .task("child-task")
                    .operationKey("concurrent-child-op")
                    .build();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<ChildRunHandle<String>> first = pool.submit(() -> {
                ready.countDown();
                start.await();
                return session.spawnChild(parent.runId(), request);
            });
            Future<ChildRunHandle<String>> second = pool.submit(() -> {
                ready.countDown();
                start.await();
                return session.spawnChild(parent.runId(), request);
            });
            assertTrue(ready.await(AWAIT_SECONDS, TimeUnit.SECONDS));
            start.countDown();
            ChildRunHandle<String> firstHandle = first.get(AWAIT_SECONDS, TimeUnit.SECONDS);
            ChildRunHandle<String> secondHandle = second.get(AWAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(firstHandle.childRunKey(), secondHandle.childRunKey());
            assertEquals(RunState.COMPLETED, firstHandle.result().toCompletableFuture()
                    .get(AWAIT_SECONDS, TimeUnit.SECONDS).terminalState());
            assertEquals(RunState.COMPLETED, secondHandle.result().toCompletableFuture()
                    .get(AWAIT_SECONDS, TimeUnit.SECONDS).terminalState());
            assertEquals(2, provider.recordedRequests().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void removingPlannedToolFromLiveCatalogFailsRecoveryClosed() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("catalog-revoke-model");
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = approvalTool("catalog_tool", executions);
        MutableExtension extension = new MutableExtension(tool);
        registry.register(RunProfile.builder("catalog-revoke", model)
                .version("1")
                .toolScope(AccessScope.only(Set.of("catalog_tool")))
                .build());
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueToolCall("call-catalog", "catalog_tool", JsonObject.empty())
                .enqueueText("must-not-run");
        SessionKey key = new SessionKey("t", "u", "catalog-revoke");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(registry)
                .defaultProfile("catalog-revoke")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore())
                .extension(extension)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("catalog-revoke-op")
                    .profileId("catalog-revoke").build());
            SuspensionBatch batch = awaitSuspension(session, run);
            extension.snapshot = new ExtensionSnapshot("catalog-ext", 2L, List.of(), List.of());
            runtime.refreshExtension("catalog-ext");
            approve(session, run, batch);
            assertFailsClosed(run);
            assertEquals(0, executions.get());
        }
    }

    @Test
    void legacyV2CannotHideDynamicPolicyOrVersionDrift() {
        ModelRef model = ModelRef.mock("legacy-dynamic-model");
        SessionKey key = new SessionKey("t", "u", "legacy-dynamic");
        RunProfile profile = RunProfile.builder("legacy-dynamic", model)
                .version("1")
                .toolScope(AccessScope.none())
                .contextPolicy(ContextPolicy.defaults())
                .build();
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1", RunFingerprints.profileV2(profile), key, "v2");
        assertFalse(RunFingerprints.matches(profile, snapshot));
        RunProfileSnapshot wrongVersion = RunProfileSnapshot.fromProfile(
                profile, "2", RunFingerprints.profileV2(profile), key, "v2");
        assertFalse(RunFingerprints.matches(profile, wrongVersion));
    }

    @Test
    void transientResolverFailurePausesEngineWithoutTerminalRevocation() throws Exception {
        Phase9TestFixtures.MutableClock clock = new Phase9TestFixtures.MutableClock(
                Instant.parse("2026-01-01T00:00:00Z"));
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        ModelRef model = ModelRef.mock("pause-model");
        registry.register(RunProfile.builder("pause", model).version("1").build());
        SwitchableResolver resolver = new SwitchableResolver(registry);
        Phase9TestFixtures.ScriptedProvider delegate = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("recovered");
        TriggerProvider provider = new TriggerProvider(delegate, resolver);
        SessionKey key = new SessionKey("t", "u", "pause");

        try (AgentRuntime runtime = AgentRuntime.builder()
                .profileResolver(resolver)
                .defaultProfile("pause")
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .store(new InMemoryAgentStore(clock))
                .clock(clock)
                .executingClaimLease(Duration.ofSeconds(1))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun<String> run = session.start(RunRequest.<String>builder()
                    .text("run").operationKey("pause-op").profileId("pause").build());
            awaitUntil("transient pause", () -> resolver.failure != null);
            Thread.sleep(100L);
            assertFalse(run.result().toCompletableFuture().isDone());
            assertFalse(run.state() == RunState.FAILED);
            resolver.failure = null;
            for (int attempt = 0; attempt < 20 && !run.result().toCompletableFuture().isDone(); attempt++) {
                clock.advance(Duration.ofSeconds(1));
                runtime.recoverOnce();
                Thread.sleep(20L);
            }
            assertEquals(RunState.COMPLETED, await(run).state());
            assertEquals(1, delegate.recordedRequests().size());
        }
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
        return Phase9TestFixtures.tool(
                name,
                ToolFlags.builder()
                        .readOnly(false)
                        .concurrencySafe(false)
                        .requiresApproval(true)
                        .replayPolicy(ReplayPolicy.NEVER)
                        .build(),
                (context, arguments) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("ok"));
                });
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
                        "approval-op",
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

    /** Triggers one retryable resolver failure at the planner/provider capability boundary. */
    private static final class TriggerProvider implements ModelProvider {
        private final Phase9TestFixtures.ScriptedProvider delegate;
        private final SwitchableResolver resolver;
        private final AtomicBoolean trigger = new AtomicBoolean(true);

        private TriggerProvider(
                Phase9TestFixtures.ScriptedProvider delegate, SwitchableResolver resolver) {
            this.delegate = delegate;
            this.resolver = resolver;
        }

        @Override
        public String api() {
            return delegate.api();
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            if (trigger.compareAndSet(true, false)) {
                resolver.failure = JaException.providerError("temporary", true, 503, null);
            }
            return delegate.capabilities(model);
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            return delegate.stream(request, cancellation, sink);
        }
    }

    /** Mutable extension used to revoke a previously planned tool from the live catalog. */
    private static final class MutableExtension implements AgentExtension {
        private volatile ExtensionSnapshot snapshot;

        private MutableExtension(AgentTool tool) {
            this.snapshot = new ExtensionSnapshot("catalog-ext", 1L, List.of(tool), List.of());
        }

        @Override
        public String name() {
            return "catalog-ext";
        }

        @Override
        public ExtensionSnapshot snapshot() {
            return snapshot;
        }
    }

    /** Mutable resolver fault injection while retaining the real registry and recovery code. */
    private static final class SwitchableResolver implements RunProfileResolver {
        private final RunProfileResolver delegate;
        private volatile boolean missingHistory;
        private volatile JaException failure;

        private SwitchableResolver(RunProfileResolver delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<RunProfile> resolve(SessionKey sessionKey, String profileId) {
            if (failure != null) {
                throw failure;
            }
            return delegate.resolve(sessionKey, profileId);
        }

        @Override
        public Optional<RunProfile> resolveForRecovery(
                SessionKey sessionKey,
                String profileId,
                String version,
                String expectedFingerprint) {
            if (failure != null) {
                throw failure;
            }
            if (missingHistory) {
                return Optional.empty();
            }
            return delegate.resolveForRecovery(
                    sessionKey, profileId, version, expectedFingerprint);
        }
    }
}
