/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.support;

import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Shared deterministic fixtures and bounded await helpers for core tests.
 *
 * @author kongweiguang
 */
public final class AgentTestSupport {
    private static final long AWAIT_SECONDS = 10L;

    /** Prevents instantiation. */
    private AgentTestSupport() {
    }

    /** Creates a runtime builder using one explicit local provider. */
    public static AgentRuntime.Builder runtime(ModelProvider provider) {
        return Ja.agent()
                .model(ModelRef.mock("test-model"))
                .providerRegistry(new ProviderRegistry(List.of(provider)));
    }

    /** Waits for a terminal result with a test-timeout guard and cancels on timeout. */
    public static <T> AgentResult<T> await(AgentRun<T> run) throws Exception {
        try {
            return run.result().toCompletableFuture().get(AWAIT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            run.abort("Test timeout");
            throw error;
        }
    }

    /** Returns the current model-visible projection. */
    public static List<Message> messages(AgentSession session) {
        return new ContextProjection().project(session.readTree());
    }

    /** Returns persisted tool-result messages in active-path order. */
    public static List<ToolResultMessage> toolResults(AgentSession session) {
        return session.readTree().activePath().stream()
                .filter(entry -> entry.type() == EntryType.MESSAGE)
                .map(SessionEntry::payload)
                .map(MessageCodec::fromJson)
                .filter(ToolResultMessage.class::isInstance)
                .map(ToolResultMessage.class::cast)
                .toList();
    }

    /** Concatenates visible text from a tool-result message. */
    public static String text(ToolResultMessage message) {
        StringBuilder text = new StringBuilder();
        message.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }
}
