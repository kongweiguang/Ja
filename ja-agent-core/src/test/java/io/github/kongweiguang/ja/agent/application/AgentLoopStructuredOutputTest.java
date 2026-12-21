/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.application.output.StructuredOutputValidator;
import io.github.kongweiguang.ja.agent.application.output.ValidationOutcome;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies strict structured-output validation, canonical persistence, candidate isolation,
 * bounded correction attempts, and single AUTO native-to-tool fallback.
 *
 * @author kongweiguang
 */
class AgentLoopStructuredOutputTest {
    private static final Usage U1 = new Usage(10, 4, 1, 1, 2, 14);
    private static final Usage U2 = new Usage(20, 6, 0, 0, 1, 26);
    private static final Usage U3 = new Usage(30, 8, 0, 0, 0, 38);

    /** Minimal record decoded from the strict output contract. */
    record Report(String title, int count) {
    }

    /** A valid native JSON answer is validated, canonicalized, persisted, and returned typed. */
    @Test
    void nativeStructuredAnswerValidatesAndPersistsCanonicalJson() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueText("{\"title\":\"ok\", \"count\":2}"));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("make report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult agentResult = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, agentResult.state());
            assertEquals(new Report("ok", 2), structured.value());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, structured.strategyUsed());
            assertEquals(U1, agentResult.totalUsage());
            assertEquals(1, agentResult.turns());
            assertNotNull(agentResult.finalMessage());
            ValidationOutcome<Report> revalidated = new StructuredOutputValidator()
                    .validate(contract, agentResult.finalMessage().text());
            assertInstanceOf(ValidationOutcome.Valid.class, revalidated);
            assertEquals(new Report("ok", 2), ((ValidationOutcome.Valid<Report>) revalidated).value());
            assertEquals(1, agentResult.finalMessage().content().size());
            assertTrue(agentResult.finalMessage().content().getFirst() instanceof TextContent);

            List<AgentEvent> events = events(run);
            assertTrue(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.ModelCallEnded ended
                            && ended.outcome().equals("success")
                            && ended.usage().equals(U1)));
            assertTrue(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.MessageEnd end
                            && end.message() instanceof AssistantMessage));
            assertTrue(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.TurnEnd end
                            && end.assistantMessage().equals(agentResult.finalMessage())));

            assertEquals(2, session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .count());
            StoredRun stored = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertEquals(1, stored.turns());
            assertEquals(U1, stored.totalUsage());
            assertEquals(contract.id(), stored.outputContractId());
            assertEquals(contract.fingerprint(), stored.outputContractFingerprint());
            assertNotNull(stored.finalEntryId());
        }
    }

    /** An invalid candidate stays out of history/SSE and is corrected within the bounded budget. */
    @Test
    void invalidCandidateIsIsolatedAndCorrectedWithinBudget() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_v1", Report.class, OutputStrategyMode.AUTO, 2);
        RecordingProvider provider = new RecordingProvider(new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueText("{\"title\":\"BAD_CANDIDATE\",\"count\":\"oops\"}"))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueText("{\"title\":\"fixed\",\"count\":3}")));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("make report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("fixed", 3), structured.value());
            assertEquals(1, structured.correctionAttempts());
            assertEquals(OutputStrategyMode.NATIVE_JSON_SCHEMA, structured.strategyUsed());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(2, result.newMessages().size());

            List<AgentEvent> events = events(run);
            List<AgentEvent.OutputCorrectionRequested> corrections = events.stream()
                    .filter(AgentEvent.OutputCorrectionRequested.class::isInstance)
                    .map(AgentEvent.OutputCorrectionRequested.class::cast)
                    .toList();
            assertEquals(1, corrections.size());
            assertEquals(1, corrections.getFirst().attempt());
            assertEquals("NATIVE_JSON_SCHEMA", corrections.getFirst().strategy());
            assertTrue(corrections.getFirst().reason().contains("count"));
            assertFalse(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.MessageEnd end
                            && end.message() instanceof AssistantMessage assistant
                            && assistant.text().contains("BAD_CANDIDATE")));

            String allPayloads = session.tree().activePath().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(allPayloads.contains("BAD_CANDIDATE"));
            assertEquals(2, session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .count());

            assertEquals(2, provider.requests().size());
            CompletionRequest correctionRequest = provider.requests().get(1);
            assertTrue(correctionRequest.tools().isEmpty());
            assertTrue(correctionRequest.messages().stream()
                    .filter(UserMessage.class::isInstance)
                    .map(UserMessage.class::cast)
                    .flatMap(message -> message.content().stream())
                    .filter(TextContent.class::isInstance)
                    .map(TextContent.class::cast)
                    .anyMatch(text -> text.text().contains("OUTPUT_SCHEMA_VIOLATION")));
        }
    }

    /** Exhausted correction attempts fail with C0210, keep invalid candidates out, and keep usage. */
    @Test
    void correctionExhaustionFailsWithC0210AndIsolatesInvalidCandidates() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_exhaust_v1",
                Report.class,
                OutputStrategyMode.NATIVE_JSON_SCHEMA,
                1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U1)
                        .enqueueText("{\"title\":\"BAD_ONE\",\"count\":\"oops\"}"))
                .enqueue(new MockModelProvider()
                        .enqueueUsage(U2)
                        .enqueueText("{\"title\":\"BAD_TWO\",\"count\":\"oops\"}"));
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("invalid report"), contract);
            AgentResult result = AgentTestSupport.await(run);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);

            assertEquals(RunState.FAILED, result.state());
            assertTrue(result.errorMessage().contains("failed validation"));
            assertNull(structured.value());
            assertEquals(1, structured.correctionAttempts());
            JaException requireError = assertThrows(JaException.class, structured::requireValue);
            assertEquals(JaErrorCode.OUTPUT_VALIDATION_FAILED, requireError.errorCode());
            assertEquals("C0210", requireError.code());
            assertEquals(U1.plus(U2), result.totalUsage());
            assertEquals(2, result.turns());
            assertEquals(1, result.newMessages().size());

            assertEquals(1, session.tree().activePath().stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .count());
            String allPayloads = session.tree().activePath().stream()
                    .map(entry -> entry.payload().toString())
                    .reduce("", (left, right) -> left + right);
            assertFalse(allPayloads.contains("BAD_ONE"));
            assertFalse(allPayloads.contains("BAD_TWO"));

            StoredRun stored = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.FAILED, stored.state());
            assertEquals("C0210", stored.errorCode());
            assertNotNull(stored.errorMessage());
            assertEquals(U1.plus(U2), stored.totalUsage());
            assertEquals(2, stored.turns());

            List<AgentEvent> events = events(run);
            assertTrue(events.stream().anyMatch(AgentEvent.OutputCorrectionRequested.class::isInstance));
            assertFalse(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.MessageEnd end
                            && end.message() instanceof AssistantMessage));
        }
    }

    /** AUTO degrades once from native schema to synthetic tool after a format client rejection. */
    @Test
    void autoFallsBackFromNativeOnlyOnFormatClientError() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        AtomicInteger calls = new AtomicInteger();
        MockModelProvider fallbackScript = new MockModelProvider()
                .enqueueUsage(U2)
                .enqueueToolCall(
                        "submit-1",
                        "ja_submit_output",
                        JsonObject.builder().put("title", "fallback").put("count", 7).build());
        RecordingProvider provider = new RecordingProvider(new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                if (calls.incrementAndGet() == 1) {
                    throw JaException.unsupportedResponseFormat(400, "response_format is not supported");
                }
                return fallbackScript.stream(request, cancellation);
            }
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("fallback report"), contract);
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(new Report("fallback", 7), structured.value());
            assertEquals(OutputStrategyMode.TOOL_FALLBACK, structured.strategyUsed());
            assertEquals(0, structured.correctionAttempts());
            assertEquals(U2, result.totalUsage());
            assertEquals(1, result.turns());
            assertEquals(2, provider.requests().size());
            assertNotNull(provider.requests().get(0).responseFormat());
            assertNull(provider.requests().get(1).responseFormat());
            assertTrue(provider.requests().get(1).tools().stream()
                    .anyMatch(tool -> tool.name().equals("ja_submit_output")));

            List<AgentEvent> events = events(run);
            List<AgentEvent.ModelCallStarted> started = events.stream()
                    .filter(AgentEvent.ModelCallStarted.class::isInstance)
                    .map(AgentEvent.ModelCallStarted.class::cast)
                    .toList();
            assertEquals(2, started.size());
            assertEquals(1, started.get(0).turnIndex());
            assertEquals(1, started.get(0).attempt());
            assertEquals(1, started.get(1).turnIndex());
            assertEquals(2, started.get(1).attempt());
            List<AgentEvent.ModelCallEnded> ended = events.stream()
                    .filter(AgentEvent.ModelCallEnded.class::isInstance)
                    .map(AgentEvent.ModelCallEnded.class::cast)
                    .toList();
            assertEquals(List.of("error", "success"), ended.stream().map(AgentEvent.ModelCallEnded::outcome).toList());
            assertEquals(Usage.ZERO, ended.get(0).usage());
            assertEquals(U2, ended.get(1).usage());
        }
    }

    /** Rate limits and other non-format failures never trigger format degradation. */
    @Test
    void autoDoesNotFallbackOnRateLimit() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        AtomicInteger calls = new AtomicInteger();
        RecordingProvider provider = new RecordingProvider(new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                calls.incrementAndGet();
                throw JaException.rateLimited("busy", 429, Duration.ZERO);
            }
        });
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("limited"), contract);
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.FAILED, result.state());
            assertEquals(1, calls.get());
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertNull(structured.value());
            List<AgentEvent.RunFailed> failures = events(run).stream()
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .toList();
            assertEquals(1, failures.size());
            assertEquals(JaErrorCode.RATE_LIMITED, failures.getFirst().error().errorCode());
        }
    }

    /** Recording provider capturing every request before delegating to its scripted delegate. */
    private static final class RecordingProvider implements ModelProvider {
        private final ModelProvider delegate;
        private final List<CompletionRequest> requests = new ArrayList<>();

        /** Wraps one delegate provider while retaining request history. */
        private RecordingProvider(ModelProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public String api() {
            return delegate.api();
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return delegate.capabilities(model);
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            synchronized (requests) {
                requests.add(request);
            }
            return delegate.stream(request, cancellation);
        }

        /** Returns a stable snapshot of captured requests. */
        private List<CompletionRequest> requests() {
            synchronized (requests) {
                return List.copyOf(requests);
            }
        }
    }

    /** Returns retained run events in sequence order. */
    private static List<AgentEvent> events(
            io.github.kongweiguang.ja.agent.domain.run.AgentRun run) {
        return run.events().historySince(0).stream().map(event -> event.event()).toList();
    }
}
