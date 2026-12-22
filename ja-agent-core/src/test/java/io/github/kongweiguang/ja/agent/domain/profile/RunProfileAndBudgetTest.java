/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.domain.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.domain.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link RunProfile}, {@link RunProfileSnapshot}, and governance value objects.
 *
 * @author kongweiguang
 */
class RunProfileAndBudgetTest {
    private static final ModelRef PRIMARY = ModelRef.mock("primary");
    private static final ModelRef SECONDARY = ModelRef.mock("secondary");
    private static final SessionKey SESSION_KEY = new SessionKey("tenant-a", "user-a", "session-1");

    /** Verifies RunProfile normalizes candidate models, sorts prompt sections, and freezes sets. */
    @Test
    void runProfileAndSnapshotNormalizeModelsSectionsAndAllowlists() {
        RunProfile profile = RunProfile.builder("assistant", PRIMARY)
                .displayName("Assistant")
                .addCandidateModel(SECONDARY)
                .addCandidateModel(SECONDARY)
                .addPromptSection(new PromptSection("z-tail", 20, "tail"))
                .addPromptSection(new PromptSection("b-mid", 10, "mid"))
                .addPromptSection(new PromptSection("a-mid", 10, "first-mid"))
                .allowedTools(Set.of("read_file", "search"))
                .mcpServerIds(Set.of("docs"))
                .defaultOutputContractId("  report.v1  ")
                .build();

        assertEquals(List.of(PRIMARY, SECONDARY), profile.candidateModels());
        assertTrue(profile.isModelAllowed(PRIMARY));
        assertTrue(profile.isModelAllowed(SECONDARY));
        assertFalse(profile.isModelAllowed(ModelRef.mock("other")));
        assertEquals(
                List.of("a-mid", "b-mid", "z-tail"),
                profile.promptSections().stream().map(PromptSection::name).toList());
        assertTrue(profile.isToolAllowed("read_file"));
        assertFalse(profile.isToolAllowed("delete_file"));
        assertEquals("report.v1", profile.defaultOutputContractId());

        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                profile, "1.0", "fp-1", SESSION_KEY);
        assertEquals("assistant", snapshot.profileId());
        assertEquals("1.0", snapshot.version());
        assertEquals("fp-1", snapshot.fingerprint());
        assertEquals(SESSION_KEY, snapshot.sessionKey());
        assertTrue(snapshot.isModelAllowed(SECONDARY));
        assertTrue(snapshot.isToolAllowed("search"));
        assertFalse(snapshot.isToolAllowed("shell"));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.allowedTools().add("shell"));

        RunProfile defaults = RunProfile.defaults("default", PRIMARY);
        assertTrue(defaults.isToolAllowed("any_tool"));
        assertNull(defaults.defaultOutputContractId());
        assertEquals(
                JaErrorCode.INVALID_ARGUMENT,
                assertThrows(JaException.class, () -> RunProfile.defaults(" ", PRIMARY)).errorCode());
    }

    /** Verifies MoneyAmount normalizes currency codes, compares numerically, and rejects mismatches. */
    @Test
    void moneyAmountEnforcesCurrencyAndNumericComparison() {
        MoneyAmount one = new MoneyAmount(new BigDecimal("1.50"), " usd ");
        MoneyAmount equivalent = new MoneyAmount(new BigDecimal("1.5"), "USD");
        MoneyAmount half = new MoneyAmount(new BigDecimal("0.50"), "USD");
        MoneyAmount eur = MoneyAmount.zero("eur");

        assertEquals("USD", one.currency());
        assertEquals("EUR", eur.currency());
        assertFalse(one.isGreaterThan(equivalent));
        assertTrue(one.plus(half).isGreaterThan(one));
        assertEquals(0, one.plus(half).amount().compareTo(new BigDecimal("2.0")));

        assertEquals(
                JaErrorCode.INVALID_ARGUMENT,
                assertThrows(JaException.class, () -> one.plus(eur)).errorCode());
        assertEquals(
                JaErrorCode.INVALID_ARGUMENT,
                assertThrows(JaException.class, () -> one.isGreaterThan(eur)).errorCode());
        assertEquals(
                JaErrorCode.INVALID_ARGUMENT,
                assertThrows(JaException.class, () -> new MoneyAmount(new BigDecimal("-0.01"), "USD")).errorCode());
        assertEquals(
                JaErrorCode.INVALID_ARGUMENT,
                assertThrows(JaException.class, () -> new MoneyAmount(BigDecimal.ONE, "US")).errorCode());
    }

    /** Verifies RunBudget builder bounds and RunAccounting immutable transitions without fake currency. */
    @Test
    void runBudgetAndAccountingEnforceBounds() {
        RunBudget unlimited = RunBudget.unlimited();
        assertNull(unlimited.maxModelCalls());
        assertNull(unlimited.maxCost());

        Instant deadline = Instant.parse("2026-01-01T01:00:00Z");
        RunBudget budget = RunBudget.builder()
                .maxModelCalls(5)
                .maxToolCalls(10)
                .maxInputTokens(1_000L)
                .maxOutputTokens(500L)
                .maxTotalTokens(1_500L)
                .maxActiveDuration(Duration.ofMinutes(2L))
                .deadline(deadline)
                .maxCost(new MoneyAmount(new BigDecimal("2.50"), "USD"))
                .build();
        assertEquals(5, budget.maxModelCalls());
        assertEquals(deadline, budget.deadline());

        assertThrows(JaException.class, () -> RunBudget.builder().maxModelCalls(0).build());
        assertThrows(JaException.class, () -> RunBudget.builder().maxTotalTokens(-5L).build());
        assertThrows(JaException.class, () -> RunBudget.builder().maxActiveDuration(Duration.ZERO).build());
        assertThrows(JaException.class, () -> RunBudget.builder().maxCost(MoneyAmount.zero("USD")).build());

        assertNull(RunAccounting.ZERO.estimatedCost());
        Usage consumed = new Usage(100, 50, 0, 0, 0, 150);
        Usage reserved = new Usage(20, 10, 0, 0, 0, 30);
        MoneyAmount cost = new MoneyAmount(new BigDecimal("0.05"), "USD");
        RunAccounting updated = RunAccounting.ZERO
                .withConsumed(1, 2, consumed)
                .withReserved(reserved)
                .withUnknownUsage()
                .withTurnCompleted()
                .withActiveDuration(Duration.ofMillis(500L))
                .withCost(cost);

        assertEquals(1, updated.modelCalls());
        assertEquals(2, updated.toolCalls());
        assertEquals(consumed, updated.consumedUsage());
        assertEquals(reserved, updated.reservedUsage());
        assertTrue(updated.unknownUsagePresent());
        assertEquals(1, updated.turnCount());
        assertEquals(Duration.ofMillis(500L), updated.activeDuration());
        assertEquals(cost, updated.estimatedCost());
        assertThrows(
                JaException.class,
                () -> RunAccounting.ZERO.withActiveDuration(Duration.ofMillis(-1L)));
    }

    /** Verifies LoopGuardPolicy and ExecutionAdmissionPolicy defaults and threshold invariants. */
    @Test
    void loopGuardAndAdmissionPoliciesValidateBounds() {
        LoopGuardPolicy loopDefaults = LoopGuardPolicy.defaults();
        assertTrue(loopDefaults.enabled());
        assertEquals(8, loopDefaults.windowSize());
        assertEquals(3, loopDefaults.repeatThreshold());
        assertEquals(3, loopDefaults.consecutiveFailureThreshold());
        assertTrue(loopDefaults.isExempt("ask_user"));
        assertTrue(loopDefaults.isExempt("wait_subtasks"));
        assertFalse(loopDefaults.isExempt("shell"));

        LoopGuardPolicy loopDisabled = LoopGuardPolicy.disabled();
        assertFalse(loopDisabled.enabled());
        assertThrows(JaException.class, () -> new LoopGuardPolicy(true, 0, 1, 1, Set.of()));
        assertThrows(JaException.class, () -> new LoopGuardPolicy(false, -1, 0, 0, Set.of()));

        ExecutionAdmissionPolicy admission = ExecutionAdmissionPolicy.defaults();
        assertEquals(64, admission.maxGlobalConcurrentRuns());
        assertEquals(16, admission.maxTenantConcurrentRuns());
        assertEquals(4, admission.maxConcurrentToolsPerRun());
        assertEquals(32, admission.maxGlobalConcurrentTools());
        assertEquals(Duration.ofSeconds(10L), admission.acquireTimeout());
        assertThrows(
                JaException.class,
                () -> new ExecutionAdmissionPolicy(0, 1, 1, 1, Duration.ofSeconds(1L)));
        assertThrows(
                JaException.class,
                () -> new ExecutionAdmissionPolicy(1, 1, 1, 1, Duration.ZERO));
    }
}
