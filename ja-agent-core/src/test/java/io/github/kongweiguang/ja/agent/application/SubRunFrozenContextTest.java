/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Verifies frozen child context excludes the executing delegation call and is unaffected by later
 * parent messages, branching, or compaction.
 *
 * @author kongweiguang
 */
class SubRunFrozenContextTest {
    /** Captures parent context before the delegate_subtask assistant node and never observes later edits. */
    @Test
    void frozenContextExcludesDelegationCallAndIgnoresLaterParentMutations() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-freeze", "user-freeze", "parent-freeze");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-delegate",
                        "delegate_subtask",
                        JsonObject.builder()
                                .put("task", "child-frozen-task")
                                .put("background", "frozen-bg-hint")
                                .put("inheritContext", true)
                                .build())
                .enqueueText("parent-after")
                .enqueueText("parent-later-answer")
                .enqueueText("parent-branch-answer");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueText("child-frozen-answer");
        SessionRoutingProvider provider = new SessionRoutingProvider(
                parentKey.sessionId(), parentScripts, childScripts);
        CountDownLatch childReached = new CountDownLatch(1);
        CountDownLatch allowChildRequest = new CountDownLatch(1);
        AtomicBoolean heldChild = new AtomicBoolean();
        AgentMiddleware gate = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                if (!context.sessionId().equals(parentKey.sessionId()) && heldChild.compareAndSet(false, true)) {
                    childReached.countDown();
                    awaitLatch(allowChildRequest);
                }
                return request;
            }
        };
        CompactionStrategy parentOnlyCompaction = new CompactionStrategy() {
            @Override
            public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
                return Optional.empty();
            }

            @Override
            public Optional<CompactionPayload> compactNow(SessionTree tree, ContextBudget budget) {
                if (!tree.snapshot().key().equals(parentKey)) {
                    return Optional.empty();
                }
                List<SessionEntry> path = tree.activePath();
                if (path.size() < 2) {
                    return Optional.empty();
                }
                return Optional.of(new CompactionPayload(
                        path.get(1).id(), "PARENT-COMPACTION-SUMMARY", 100, 10));
            }
        };

        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .enableSubtaskTool(true)
                .compaction(ContextBudget.defaults(), parentOnlyCompaction)
                .middleware(gate)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .build()) {
            AgentSession parentSession = runtime.openSession(parentKey);
            AgentRun parentRun = parentSession.prompt("parent-origin-context");

            assertTrue(childReached.await(10, TimeUnit.SECONDS), "child did not reach provider gate");
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            assertEquals(RunState.COMPLETED, parentResult.state());
            assertEquals("parent-after", parentResult.finalMessage().text());

            SessionSnapshot childSnapshot = runtime
                    .listSessions(parentKey.tenantId(), parentKey.userId(), 10, 0)
                    .stream()
                    .filter(snapshot -> snapshot.key().sessionId().startsWith("sub-"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("child session was not created"));
            SessionKey childKey = childSnapshot.key();
            AgentSession childSession = runtime.getSession(childKey);

            List<Message> frozenProjection =
                    new ContextProjection().project(childSession.tree());
            String frozenText = visibleText(frozenProjection);
            assertTrue(frozenText.contains("parent-origin-context"));
            assertTrue(frozenText.contains("frozen-bg-hint"));
            assertTrue(frozenText.contains("child-frozen-task"));
            assertFalse(frozenText.contains("delegate_subtask"));
            assertTrue(frozenProjection.stream().noneMatch(ToolResultMessage.class::isInstance));
            assertTrue(frozenProjection.stream().noneMatch(message -> message instanceof AssistantMessage assistant
                    && assistant.toolCalls().stream()
                            .anyMatch(call -> call.name().equals("delegate_subtask"))));
            SessionEntry sourceRecord = runtime.sessionStore().loadEntries(childKey).stream()
                    .filter(entry -> entry.type() == EntryType.CUSTOM)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("seed source record missing"));
            JsonObject sourcePayload = (JsonObject) sourceRecord.payload();
            assertEquals("initial_context_seed", sourcePayload.getString("kind"));
            assertEquals(parentRun.runId(), sourcePayload.getString("parentRunId"));

            List<SessionEntry> childEntriesBefore = runtime.sessionStore().loadEntries(childKey);
            AgentRun childRun = childSession.activeRun()
                    .orElseThrow(() -> new AssertionError("child run is not active while gated"));

            AgentResult later = AgentTestSupport.await(parentSession.prompt("parent-later-message"));
            assertEquals("parent-later-answer", later.finalMessage().text());
            String originEntryId = parentSession.tree().activePath().getFirst().id();
            parentSession.branch(originEntryId);
            AgentResult branchResult = AgentTestSupport.await(parentSession.prompt("parent-branch-message"));
            assertEquals("parent-branch-answer", branchResult.finalMessage().text());
            Optional<CompactionPayload> compacted = parentSession.compact();
            assertTrue(compacted.isPresent(), "forced parent compaction should append a boundary");
            assertEquals("PARENT-COMPACTION-SUMMARY", compacted.get().summary());
            assertTrue(visibleText(AgentTestSupport.messages(parentSession))
                    .contains("PARENT-COMPACTION-SUMMARY"));
            assertEquals(childEntriesBefore, runtime.sessionStore().loadEntries(childKey));

            allowChildRequest.countDown();
            AgentResult childResult = AgentTestSupport.await(childRun);
            assertEquals(RunState.COMPLETED, childResult.state());
            assertEquals("child-frozen-answer", childResult.finalMessage().text());

            List<Message> finalChildProjection =
                    new ContextProjection().project(childSession.tree());
            String finalChildText = visibleText(finalChildProjection);
            assertTrue(finalChildText.contains("parent-origin-context"));
            assertTrue(finalChildText.contains("child-frozen-task"));
            assertTrue(finalChildText.contains("child-frozen-answer"));
            assertFalse(finalChildText.contains("parent-after"));
            assertFalse(finalChildText.contains("parent-later-message"));
            assertFalse(finalChildText.contains("parent-later-answer"));
            assertFalse(finalChildText.contains("parent-branch-message"));
            assertFalse(finalChildText.contains("parent-branch-answer"));
            assertFalse(finalChildText.contains("PARENT-COMPACTION-SUMMARY"));
            assertTrue(finalChildProjection.stream().noneMatch(ToolResultMessage.class::isInstance));
            assertFalse(finalChildText.contains("delegate_subtask"));
        } finally {
            allowChildRequest.countDown();
        }
    }

    /** Waits for one latch with a bounded test timeout. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for latch");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for latch", error);
        }
    }

    /** Extracts visible text from projected user, assistant, and tool-result messages. */
    private static String visibleText(List<Message> messages) {
        StringBuilder text = new StringBuilder();
        for (Message message : messages) {
            if (message instanceof SystemMessage system) {
                text.append('\n').append(system.content());
            } else if (message instanceof UserMessage user) {
                user.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append('\n').append(block.text()));
            } else if (message instanceof AssistantMessage assistant) {
                text.append('\n').append(assistant.text());
                assistant.toolCalls().forEach(call -> text.append('\n').append(call.name()));
            } else if (message instanceof ToolResultMessage result) {
                result.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append('\n').append(block.text()));
            }
        }
        return text.toString();
    }

    /** Routes parent requests to one scripted provider and all child sessions to another. */
    private static final class SessionRoutingProvider implements ModelProvider {
        private final String parentSessionId;
        private final ScriptedMockProvider parentScripts;
        private final ScriptedMockProvider childScripts;

        private SessionRoutingProvider(
                String parentSessionId,
                ScriptedMockProvider parentScripts,
                ScriptedMockProvider childScripts) {
            this.parentSessionId = parentSessionId;
            this.parentScripts = parentScripts;
            this.childScripts = childScripts;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            Object sessionId = request.metadata().get("sessionId");
            return parentSessionId.equals(sessionId)
                    ? parentScripts.stream(request, cancellation)
                    : childScripts.stream(request, cancellation);
        }
    }
}
