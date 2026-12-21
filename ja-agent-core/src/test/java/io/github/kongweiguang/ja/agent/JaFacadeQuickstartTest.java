/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies the minimal Ja facade through the same public entry point used by applications.
 *
 * @author kongweiguang
 */
class JaFacadeQuickstartTest {
    /** Runs a complete builder -> session -> prompt -> result flow in five lines. */
    @Test
    void fiveLineQuickstartCompletes() throws Exception {
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("Hello", " from Ja");
        try (AgentRuntime runtime = Ja.agent()
                .model(ModelRef.mock("quickstart"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .systemPrompt("Be concise")
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("Hi");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("Hello from Ja", result.finalMessage().text());
            assertEquals(1, result.turns());
            assertTrue(result.isSuccessful());
        }
    }

    /** Verifies one-shot quickChat with the default local mock provider and no external credentials. */
    @Test
    void quickChatUsesIsolatedRuntime() {
        AgentResult result = Ja.quickChat(ModelRef.mock("quick-chat"), "Hi");
        assertEquals(RunState.COMPLETED, result.state());
        assertEquals("", result.finalMessage().text());
    }
}
