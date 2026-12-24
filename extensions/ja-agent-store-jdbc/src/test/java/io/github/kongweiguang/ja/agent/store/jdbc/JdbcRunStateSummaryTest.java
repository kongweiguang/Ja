/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.RunStateSummary;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URI;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link JdbcAgentStore#summarizeRunStates()} aggregation accuracy across effective run
 * states and JSON-persisted costs, plus numeric/nested {@link CompatibilityProfile} JDBC
 * round-trip compatibility with {@link RecoveryValidator}.
 *
 * @author kongweiguang
 */
class JdbcRunStateSummaryTest {
    private static final Instant NOW = JdbcV1TestFixtures.BASE_TIME;
    private static final ExecutionFence FENCE =
            new ExecutionFence("worker-1", 1L, NOW.plusSeconds(60L));

    /** Returns zero counts and zero cost when {@code ja_run} is empty. */
    @Test
    void returnsZerosWhenTableIsEmpty() {
        DataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcAgentStore store = JdbcTestSupport.store(dataSource);

        RunStateSummary summary = store.summarizeRunStates();
        assertEquals(0, summary.activeRuns());
        assertEquals(0, summary.waitingRuns());
        assertEquals(0, summary.unknownOutcomeRuns());
        assertTrue(summary.estimatedCostByCurrency().isEmpty());
        assertEquals(0, BigDecimal.ZERO.compareTo(summary.totalEstimatedCost()));
    }

    /** Aggregates all lifecycle states (including cancel intent) and sums estimated JSON costs. */
    @Test
    void aggregatesAllRunStatesEffectiveCancelIntentAndEstimatedCost() {
        DataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcAgentStore store = JdbcTestSupport.store(dataSource);

        CancellationIntent cancelIntent =
                new CancellationIntent("cancel-op", "operator", "user requested", NOW);

        insertRun(store, "s-accepted", "r1", RunState.ACCEPTED, null,
                accountingWithCost("0.1250"));
        insertRun(store, "s-running", "r2", RunState.RUNNING, null,
                accountingWithCost("0.2500"));
        insertRun(store, "s-running-cancel", "r3", RunState.RUNNING, cancelIntent,
                RunAccounting.ZERO);
        insertRun(store, "s-cancel-requested", "r4", RunState.CANCEL_REQUESTED, cancelIntent,
                accountingWithCost("0.0500"));
        insertRun(store, "s-suspended", "r5", RunState.SUSPENDED, null,
                accountingWithCost("1.0000"));
        insertRun(store, "s-suspended-cancel", "r6", RunState.SUSPENDED, cancelIntent,
                RunAccounting.ZERO);
        insertRun(store, "s-unknown", "r7", RunState.OUTCOME_UNKNOWN, null,
                accountingWithCost("0.5000"));
        insertRun(store, "s-completed", "r8", RunState.COMPLETED, null,
                accountingWithCost("2.1000"));
        insertRun(store, "s-failed", "r9", RunState.FAILED, null,
                accountingWithCost("0.3000"));
        insertRun(store, "s-cancelled", "r10", RunState.CANCELLED, cancelIntent,
                RunAccounting.ZERO);

        RunStateSummary summary = store.summarizeRunStates();
        // Active: ACCEPTED (r1), RUNNING (r2), RUNNING+cancel (r3), CANCEL_REQUESTED (r4),
        // SUSPENDED+cancel (r6 -> effectiveState CANCEL_REQUESTED).
        assertEquals(5, summary.activeRuns());
        assertEquals(1, summary.waitingRuns());
        assertEquals(1, summary.unknownOutcomeRuns());
        assertEquals(Set.of("USD"), summary.estimatedCostByCurrency().keySet());
        assertEquals(0, new BigDecimal("4.3250").compareTo(summary.estimatedCostByCurrency().get("USD")));
        assertEquals(0, new BigDecimal("4.3250").compareTo(summary.totalEstimatedCost()));
    }

    /** Groups mixed currencies separately and exposes {@code null} for {@link RunStateSummary#totalEstimatedCost()}. */
    @Test
    void aggregatesMixedCurrenciesWithoutSummingAndUsesSingleReadSnapshotTransaction() {
        DataSource delegate = JdbcTestSupport.dataSource("");
        JdbcAgentStore seedStore = JdbcTestSupport.store(delegate);
        insertRun(seedStore, "s-usd", "r-usd", RunState.COMPLETED, null,
                accountingWithCost("1.25", "USD"));
        insertRun(seedStore, "s-cny", "r-cny", RunState.COMPLETED, null,
                accountingWithCost("20.00", "CNY"));

        List<String> events = new ArrayList<>();
        AtomicInteger prepareCount = new AtomicInteger();
        AtomicInteger commitCount = new AtomicInteger();
        AtomicBoolean restoredAutoCommit = new AtomicBoolean();
        AtomicBoolean restoredReadOnly = new AtomicBoolean();
        AtomicBoolean sawReadOnlyFalseRestore = new AtomicBoolean();
        DataSource spy = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName()) && (args == null || args.length == 0)) {
                        Connection real = delegate.getConnection();
                        int initialIsolation = real.getTransactionIsolation();
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (connProxy, connMethod, connArgs) -> {
                                    String name = connMethod.getName();
                                    if ("setAutoCommit".equals(name)) {
                                        boolean value = (Boolean) connArgs[0];
                                        events.add("autoCommit=" + value);
                                        if (value) {
                                            restoredAutoCommit.set(true);
                                        }
                                    } else if ("setReadOnly".equals(name)) {
                                        boolean value = (Boolean) connArgs[0];
                                        events.add("readOnly=" + value);
                                        if (!value) {
                                            sawReadOnlyFalseRestore.set(true);
                                        }
                                    } else if ("setTransactionIsolation".equals(name)) {
                                        events.add("isolation=" + connArgs[0]);
                                    } else if ("prepareStatement".equals(name)) {
                                        prepareCount.incrementAndGet();
                                        events.add("prepare");
                                    } else if ("commit".equals(name)) {
                                        commitCount.incrementAndGet();
                                        events.add("commit");
                                    }
                                    if ("close".equals(name)) {
                                        restoredReadOnly.set(!real.isReadOnly());
                                        assertEquals(initialIsolation, real.getTransactionIsolation());
                                    }
                                    return connMethod.invoke(real, connArgs);
                                });
                    }
                    return method.invoke(delegate, args);
                });

        JdbcAgentStore spyStore = JdbcTestSupport.store(spy);
        prepareCount.set(0);
        commitCount.set(0);
        events.clear();
        restoredAutoCommit.set(false);
        sawReadOnlyFalseRestore.set(false);
        restoredReadOnly.set(false);
        RunStateSummary summary = spyStore.summarizeRunStates();
        assertEquals(0, summary.activeRuns());
        assertEquals(0, summary.waitingRuns());
        assertEquals(0, summary.unknownOutcomeRuns());
        assertEquals(Set.of("CNY", "USD"), summary.estimatedCostByCurrency().keySet());
        assertEquals(0, new BigDecimal("20.00").compareTo(summary.estimatedCostByCurrency().get("CNY")));
        assertEquals(0, new BigDecimal("1.25").compareTo(summary.estimatedCostByCurrency().get("USD")));
        assertNull(summary.totalEstimatedCost());
        assertEquals(2, prepareCount.get());
        assertEquals(1, commitCount.get());
        assertTrue(events.indexOf("autoCommit=false") < events.indexOf("prepare"));
        assertTrue(events.indexOf("readOnly=true") < events.indexOf("prepare"));
        assertTrue(events.lastIndexOf("prepare") < events.indexOf("commit"));
        assertTrue(restoredAutoCommit.get());
        assertTrue(sawReadOnlyFalseRestore.get());
        assertTrue(restoredReadOnly.get());
    }

    /** Round-trips numeric and nested {@code extraBodyParams} and passes recovery validation. */
    @Test
    void roundTripsNumericAndNestedCompatibilityProfileAndValidatesRecovery() {
        DataSource dataSource = JdbcTestSupport.dataSource("");
        JdbcAgentStore store = JdbcTestSupport.store(dataSource);
        SessionKey sessionKey = new SessionKey("t1", "u1", "s-compat");
        RunKey runKey = new RunKey(sessionKey, "run-compat");

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("intVal", 42);
        nested.put("longVal", 9_007_199_254_740_993L);
        nested.put("decimalVal", new BigDecimal("0.75"));
        nested.put("flag", true);
        nested.put("label", "strict");
        nested.put("empty", null);

        Map<String, Object> extraBody = new LinkedHashMap<>();
        extraBody.put("topInt", 7);
        extraBody.put("topLong", 5_000_000_000L);
        extraBody.put("topDecimal", new BigDecimal("1.25"));
        extraBody.put("nested", nested);
        extraBody.put("items", List.of(1, 3_000_000_000L, new BigDecimal("2.5"), Map.of("k", "v")));

        CompatibilityProfile compatibility = new CompatibilityProfile(
                true, true, false, "reasoning_content", Map.of("X-Test", "1"), extraBody);
        ModelRef model = new ModelRef(
                "custom",
                "custom-model",
                "openai-completions",
                URI.create("https://proxy.example.invalid/v1/chat/completions"),
                "CUSTOM_KEY",
                compatibility,
                ModelCapabilities.conservative());

        RunProfile activeProfile = RunProfile.builder("compat-profile", model)
                .candidateModels(List.of(model))
                .allowedTools(Set.of("refund_order"))
                .defaultBudget(RunBudget.unlimited())
                .toolExecutionPolicy(ToolExecutionPolicy.defaults())
                .loopGuardPolicy(LoopGuardPolicy.defaults())
                .cachePolicy(PromptCachePolicy.off())
                .thinkingLevel(ThinkingLevel.OFF)
                .subRunPolicy(SubRunPolicy.defaults())
                .build();

        String fingerprint = "fp-compat-1";
        RunProfileSnapshot snapshot = new RunProfileSnapshot(
                activeProfile.id(),
                "1.0",
                fingerprint,
                sessionKey,
                model,
                List.of(model),
                activeProfile.allowedTools(),
                activeProfile.mcpServerIds(),
                activeProfile.defaultBudget(),
                activeProfile.toolExecutionPolicy(),
                activeProfile.loopGuardPolicy(),
                activeProfile.cachePolicy(),
                activeProfile.thinkingLevel(),
                activeProfile.subRunPolicy(),
                null);

        SessionSnapshot session = store.create(sessionKey, "compat", Map.of());
        String entryId = "entry-compat-1";
        SessionEntry initEntry = JdbcTestSupport.entry(sessionKey.sessionId(), entryId, null, 1L);
        StoredRun initialRun = new StoredRun(
                runKey,
                RunState.RUNNING,
                ExecutionPhase.PREPARE_TURN,
                0L,
                FENCE,
                entryId,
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
                NOW,
                NOW,
                null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey,
                0L,
                ExecutionPhase.PREPARE_TURN,
                0,
                entryId,
                null,
                null,
                snapshot,
                new TurnSnapshot(0, "att-0", null, null, false, 0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());

        store.start(new StartRunCommand(
                sessionKey,
                session.version(),
                session.tipEntryId(),
                EntryBatch.single(initEntry),
                initialRun,
                checkpoint,
                "op-compat-1",
                "fp-op-1",
                FENCE,
                List.of()));

        StoredRun reloaded = store.findRun(runKey).orElseThrow();
        CompatibilityProfile reloadedCompat = reloaded.profile().defaultModel().compatibility();
        assertEquals(compatibility, reloadedCompat);
        assertEquals(model, reloaded.profile().defaultModel());

        SessionSnapshot reloadedSession = store.find(sessionKey).orElseThrow();
        RunCheckpoint reloadedCheckpoint = store.findCheckpoint(runKey).orElseThrow();
        RecoveryValidator validator = new RecoveryValidator(
                id -> id.equals(activeProfile.id())
                        ? Optional.of(activeProfile)
                        : Optional.empty(),
                profile -> fingerprint,
                id -> Optional.empty(),
                candidate -> candidate.equals(model),
                null);

        RecoveryValidationResult validation =
                validator.validate(reloaded, reloadedCheckpoint, reloadedSession, null);
        assertInstanceOf(RecoveryValidationResult.Valid.class, validation);
    }

    private static RunAccounting accountingWithCost(String amount) {
        return accountingWithCost(amount, "USD");
    }

    private static RunAccounting accountingWithCost(String amount, String currency) {
        return new RunAccounting(
                1,
                0,
                new Usage(10, 5, 0, 0, 0, 15),
                Usage.ZERO,
                false,
                1,
                Duration.ofMillis(20L),
                new MoneyAmount(new BigDecimal(amount), currency));
    }

    private static void insertRun(
            JdbcAgentStore store,
            String sessionId,
            String runId,
            RunState state,
            CancellationIntent cancellation,
            RunAccounting accounting) {
        SessionKey sessionKey = new SessionKey("t1", "u1", sessionId);
        SessionSnapshot session = store.create(sessionKey, sessionId, Map.of());
        RunKey runKey = new RunKey(sessionKey, runId);
        String entryId = "entry-" + runId;
        SessionEntry initEntry = JdbcTestSupport.entry(sessionKey.sessionId(), entryId, null, 1L);
        StoredRun storedRun = new StoredRun(
                runKey,
                state,
                ExecutionPhase.PREPARE_TURN,
                0L,
                state.isTerminal() ? null : FENCE,
                entryId,
                null,
                JdbcV1TestFixtures.profile(sessionKey),
                accounting,
                null,
                null,
                null,
                null,
                0,
                state == RunState.FAILED ? "ERR" : null,
                state == RunState.FAILED ? "boom" : null,
                null,
                NOW,
                NOW,
                state.isTerminal() ? NOW : null,
                cancellation);
        RunCheckpoint checkpoint = JdbcV1TestFixtures.checkpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, entryId, null, null);
        store.start(new StartRunCommand(
                sessionKey,
                session.version(),
                session.tipEntryId(),
                EntryBatch.single(initEntry),
                storedRun,
                checkpoint,
                "op-" + runId,
                "fp-" + runId,
                FENCE,
                List.of()));
    }
}
