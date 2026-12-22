/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.domain.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link AgentSession#contextUsage()} stays calibrated across messages, compaction, and
 * branch switches without callers duplicating token estimation logic.
 *
 * @author kongweiguang
 */
class AgentSessionContextUsageTest {
    /** Confirms usage increases with active turns and drops after compaction or branching back. */
    @Test
    void contextUsageReflectsTurnsCompactionAndBranchSwitch() throws Exception {
        String longReply = "Detailed analytical response. ".repeat(120);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("First short answer")
                .enqueueText(longReply)
                .enqueueText(longReply);
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(8_192, 512, 0.80, 1),
                true,
                256,
                128,
                0.55,
                256,
                512,
                2,
                true,
                true,
                1);
        SummaryGenerator summaryGenerator = messages -> "Compact summary";

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("context-meter"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .systemPrompt("Base system prompt")
                .compaction(
                        policy,
                        new DefaultCompactionStrategy(new DefaultTokenEstimator(), summaryGenerator))
                .build()) {
            AgentSession session = runtime.openSession();
            ContextUsage initial = session.contextUsage();
            assertEquals(0L, initial.conversationTokens());
            assertTrue(initial.systemTokens() > 0L);

            var firstRun = session.prompt("Question one");
            assertEquals(RunState.COMPLETED, Phase9TestFixtures.await(firstRun).state());
            SessionSnapshot afterFirst = session.readActive().session();
            ContextUsage afterFirstUsage = session.contextUsage();
            assertTrue(afterFirstUsage.conversationTokens() > initial.conversationTokens());

            var secondRun = session.prompt("Question two");
            assertEquals(RunState.COMPLETED, Phase9TestFixtures.await(secondRun).state());
            var thirdRun = session.prompt("Question three");
            assertEquals(RunState.COMPLETED, Phase9TestFixtures.await(thirdRun).state());
            ContextUsage beforeCompact = session.contextUsage();
            assertTrue(beforeCompact.conversationTokens() > afterFirstUsage.conversationTokens());

            CompactionOutcome outcome = session.compact(CompactionRequest.manual());
            assertTrue(outcome.isApplied(), "expected compaction to apply: " + outcome.status());
            ContextUsage afterCompact = session.contextUsage();
            assertNotNull(afterCompact.latestCompactionEntryId());
            assertEquals(1, afterCompact.compactionCount());
            assertTrue(afterCompact.conversationTokens() < beforeCompact.conversationTokens());

            session.branch(afterFirst.tipEntryId());
            ContextUsage afterBranch = session.contextUsage();
            assertEquals(0, afterBranch.compactionCount());
            assertEquals(afterFirstUsage.conversationTokens(), afterBranch.conversationTokens());
        }
    }
}
