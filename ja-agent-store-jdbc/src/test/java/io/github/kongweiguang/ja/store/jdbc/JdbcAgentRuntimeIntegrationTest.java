/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs a real agent runtime over JDBC and verifies durable recovery after a complete restart.
 *
 * @author kongweiguang
 */
class JdbcAgentRuntimeIntegrationTest {
    /** Executes tool calls, multiple turns, compaction, branching, and idempotent recovery. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void runtimePersistsCompleteConversationAndRestoresIt(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = new SessionKey("tenant", "user", "runtime-session");
        String longFirstPrompt = "first " + "context-detail ".repeat(120);
        String longFirstAnswer = "after-tool " + "analysis-result ".repeat(120);
        ScriptedProvider firstProvider = new ScriptedProvider()
                .enqueue(new MockModelProvider().enqueueToolCall("call-1", "echo", JsonObject.empty()))
                .enqueue(new MockModelProvider().enqueueText(longFirstAnswer))
                .enqueue(new MockModelProvider().enqueueText("second-answer"));
        String originalRunId;
        SessionSnapshot persistedSnapshot;
        List<SessionEntry> persistedEntries;
        int persistedEntryCount;

        try (AgentRuntime runtime = runtime(firstProvider, store)) {
            AgentSession session = runtime.openSession(key);
            AgentResult first = await(session.prompt(UserMessage.text(longFirstPrompt), "integration-op"));
            originalRunId = first.runId();
            assertEquals(RunState.COMPLETED, first.state());
            assertEquals(longFirstAnswer, first.finalMessage().text());
            AgentResult second = await(session.prompt("second"));
            assertEquals(RunState.COMPLETED, second.state());
            assertEquals("second-answer", second.finalMessage().text());
            assertTrue(session.tree().allEntries().stream()
                    .map(SessionEntry::payload)
                    .map(MessageCodec::fromJson)
                    .anyMatch(ToolResultMessage.class::isInstance));

            Optional<CompactionPayload> compaction = session.compact();
            assertTrue(compaction.isPresent());
            String compactionTip = session.snapshot().tipEntryId();
            String rootId = session.tree().allEntries().getFirst().id();
            int beforeBranch = session.tree().allEntries().size();
            session.branch(rootId);
            assertEquals(List.of(rootId), session.tree().activePath().stream().map(SessionEntry::id).toList());
            assertEquals(beforeBranch, session.tree().allEntries().size());
            session.branch(compactionTip);
            assertTrue(session.tree().allEntries().stream()
                    .anyMatch(entry -> entry.type() == EntryType.COMPACTION));
            persistedSnapshot = session.snapshot();
            persistedEntries = store.loadEntries(key);
            persistedEntryCount = persistedEntries.size();
        }

        JdbcSessionStore restoredStore = new JdbcSessionStore(dataSource);
        ScriptedProvider restoredProvider = new ScriptedProvider();
        try (AgentRuntime restoredRuntime = runtime(restoredProvider, restoredStore)) {
            AgentSession restored = restoredRuntime.openSession(key);
            assertEquals(persistedSnapshot, restored.snapshot());
            assertEquals(persistedEntries, restoredStore.loadEntries(key));
            assertEquals(persistedEntryCount, restored.tree().allEntries().size());
            assertTrue(restored.tree().allEntries().stream()
                    .anyMatch(entry -> entry.type() == EntryType.COMPACTION));

            AgentResult restoredRun = await(restored.prompt(UserMessage.text(longFirstPrompt), "integration-op"));
            assertEquals(originalRunId, restoredRun.runId());
            assertEquals(RunState.COMPLETED, restoredRun.state());
            assertEquals(persistedEntryCount, restored.tree().allEntries().size());
        }
    }

    /** Builds the real runtime composition root with one deterministic tool and compaction policy. */
    private static AgentRuntime runtime(ModelProvider provider, JdbcSessionStore store) {
        return AgentRuntime.builder()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .sessionStore(store)
                .tool(new EchoTool())
                .compaction(
                        new ContextBudget(100_000, 100, 0.80, 1),
                        new DefaultCompactionStrategy())
                .build();
    }

    /** Waits for a terminal runtime result with a bounded test timeout. */
    private static AgentResult await(AgentRun run) throws Exception {
        return run.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** Gives each model request its own MockModelProvider script, matching real multi-turn routing. */
    private static final class ScriptedProvider implements ModelProvider {
        private final Queue<MockModelProvider> scripts = new ConcurrentLinkedQueue<>();

        /** Adds one request-scoped mock script. */
        private ScriptedProvider enqueue(MockModelProvider provider) {
            scripts.add(provider);
            return this;
        }

        /** Returns the mock protocol route. */
        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        /** Delegates one request to one script and rejects unexpected requests after recovery. */
        @Override
        public EventStream<AssistantMessageEvent, io.github.kongweiguang.ja.ai.domain.model.AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            MockModelProvider script = scripts.poll();
            if (script == null) {
                throw new IllegalStateException("Unexpected model request");
            }
            return script.stream(request, cancellation);
        }
    }

    /** A real registered tool whose result is persisted by the runtime. */
    private static final class EchoTool implements AgentTool {
        /** Returns a small valid object schema for the echo tool. */
        @Override
        public ToolDefinition definition() {
            return new ToolDefinition(
                    "echo",
                    "Echo test input",
                    JsonObject.builder()
                            .put("type", "object")
                            .put("properties", JsonObject.empty())
                            .build());
        }

        /** Completes immediately with deterministic model-facing text. */
        @Override
        public CompletableFuture<ToolResult> execute(
                ToolCallContext context,
                JsonObject arguments,
                CancellationToken cancellation,
                ToolUpdateSink updates) {
            return CompletableFuture.completedFuture(ToolResult.text("tool-ok"));
        }
    }
}
