/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies typed structured prompts, durable terminal restoration, contract mismatch rejection,
 * failed-run restoration with null value, and structured operation-key idempotency.
 *
 * @author kongweiguang
 */
class SessionStructuredPromptTest {
    /** Minimal record decoded from a strict output contract. */
    record Report(String title, int count) {
    }

    /** Different result type used to construct a conflicting contract with the same identity. */
    record OtherReport(String label) {
    }

    /** A structured prompt validates its JSON answer and publishes a typed result. */
    @Test
    void promptStructuredReturnsTypedResultAndPersistsContractMetadata() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("{\"title\":\"hello\",\"count\":2}");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("produce a report"), contract);

            assertSame(contract, run.contract());
            AgentResult agentResult = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, agentResult.state());
            StructuredResult<Report> structured =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, structured.agentResult().state());
            assertEquals(new Report("hello", 2), structured.value());
            assertEquals(new Report("hello", 2), structured.requireValue());
            assertNotNull(structured.strategyUsed());

            StoredRun stored = runtime.sessionStore()
                    .findRun(session.key(), run.runId())
                    .orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertEquals(contract.id(), stored.outputContractId());
            assertEquals(contract.fingerprint(), stored.outputContractFingerprint());
            assertNotNull(stored.finalEntryId());
        }
    }

    /** A completed structured run restores its typed value exactly across a runtime restart. */
    @Test
    void restoreStructuredFromTerminalDurableRunAcrossRestart() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("structured-restore");
        String runId;
        try (AgentRuntime runtime1 = AgentTestSupport.runtime(
                        new ScriptedMockProvider()
                                .enqueueText("{\"title\":\"persisted\",\"count\":7}"))
                .sessionStore(store)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime1.openSession(key);
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("persist report"), contract);
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(run).state());
            runId = run.runId();
        }

        try (AgentRuntime runtime2 = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(store)
                .build()) {
            AgentSession session = runtime2.openSession(key);
            StructuredAgentRun<Report> restored = session.restoreStructured(runId, contract);

            assertEquals(runId, restored.runId());
            assertSame(contract, restored.contract());
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(restored).state());
            StructuredResult<Report> result =
                    restored.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(new Report("persisted", 7), result.value());
            assertNotNull(result.strategyUsed());
            assertEquals(2, session.tree().allEntries().size());
        }
    }

    /** Restoring a structured handle rejects mismatched contract identities, fingerprints, or plain runs. */
    @Test
    void restoreStructuredRejectsContractMismatchWithoutExecuting() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        OutputContract<OtherReport> sameIdDifferentShape =
                OutputContracts.forRecord("report_v1", OtherReport.class);
        OutputContract<Report> differentId = OutputContracts.forRecord("other_v1", Report.class);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("{\"title\":\"ok\",\"count\":1}")
                .enqueueText("plain-answer");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> structured =
                    session.promptStructured(UserMessage.text("report"), contract);
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(structured).state());
            String structuredRunId = structured.runId();

            JaException sameId = assertThrows(
                    JaException.class,
                    () -> session.restoreStructured(structuredRunId, sameIdDifferentShape));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, sameId.errorCode());

            JaException otherId = assertThrows(
                    JaException.class,
                    () -> session.restoreStructured(structuredRunId, differentId));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, otherId.errorCode());

            var plainRun = session.prompt(UserMessage.text("plain prompt"));
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(plainRun).state());
            JaException plain = assertThrows(
                    JaException.class,
                    () -> session.restoreStructured(plainRun.runId(), contract));
            assertEquals(JaErrorCode.APPROVAL_CONFLICT, plain.errorCode());
        }
    }

    /** Failed structured runs persist failure state and restore with an explicit null value. */
    @Test
    void failedStructuredRunRestoresWithNullValue() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord(
                "report_fail_v1",
                Report.class,
                OutputStrategyMode.NATIVE_JSON_SCHEMA,
                0);
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("not-json"))
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> run =
                    session.promptStructured(UserMessage.text("invalid report"), contract);
            AgentResult agentResult = AgentTestSupport.await(run);
            assertEquals(RunState.FAILED, agentResult.state());

            StructuredResult<Report> failed =
                    run.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertNull(failed.value());
            assertThrows(JaException.class, failed::requireValue);

            StructuredAgentRun<Report> restored =
                    session.restoreStructured(run.runId(), contract);
            assertEquals(RunState.FAILED, AgentTestSupport.await(restored).state());
            StructuredResult<Report> restoredResult =
                    restored.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertNull(restoredResult.value());
            assertThrows(JaException.class, restoredResult::requireValue);
        }
    }

    /** Retrying a structured operation key returns the restored value without another model request. */
    @Test
    void structuredOperationKeyRetryDoesNotReExecute() throws Exception {
        OutputContract<Report> contract = OutputContracts.forRecord("report_v1", Report.class);
        AtomicInteger requests = new AtomicInteger();
        AgentMiddleware counter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.incrementAndGet();
                return request;
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("{\"title\":\"first\",\"count\":4}")
                .enqueueText("{\"title\":\"must-not-run\",\"count\":9}");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .middleware(counter)
                .outputContract(contract)
                .build()) {
            AgentSession session = runtime.openSession();
            StructuredAgentRun<Report> first = session.promptStructured(
                    UserMessage.text("report"), contract, "struct-op");
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(first).state());
            assertEquals(1, requests.get());

            StructuredAgentRun<Report> retried = session.promptStructured(
                    UserMessage.text("retry"), contract, "struct-op");
            assertEquals(first.runId(), retried.runId());
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(retried).state());
            StructuredResult<Report> value =
                    retried.structuredResult().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(new Report("first", 4), value.value());
            assertEquals(1, requests.get());
            assertEquals(2, session.tree().allEntries().size());
        }
    }
}
