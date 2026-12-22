/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.phase9.Phase9TestFixtures;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies the minimal Ja 1.0 facade through the same public entry point used by applications.
 *
 * @author kongweiguang
 */
class JaFacadeQuickstartTest {
    /** Runs a complete builder -> session -> prompt -> typed result flow with zero network calls. */
    @Test
    void fiveLineQuickstartCompletes() throws Exception {
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueueText("Hello", " from Ja");
        try (AgentRuntime runtime = Ja.agent()
                .model(ModelRef.mock("quickstart"))
                .providerRegistry(new ProviderRegistry(List.of(provider)))
                .systemPrompt("Be concise")
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("Hi");
            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("Hello from Ja", result.finalMessage().text());
            assertEquals(1, result.turnCount());
            assertTrue(result.isSuccess());
        }
    }

    /** Verifies one-shot quickChat runs inside an isolated runtime and returns plain assistant text. */
    @Test
    void quickChatUsesIsolatedRuntime() {
        String response = Ja.quickChat(ModelRef.mock("quick-chat"), "Hi");
        assertEquals("", response);
    }
}
