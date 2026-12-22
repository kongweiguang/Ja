/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.CompactionResult;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DeterministicSummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.solon.JaAgentSolonPlugin;
import io.github.kongweiguang.ja.solon.properties.JaAgentProperties;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Props;

/**
 * Verifies Solon compaction property binding, context-policy clamping, summary-mode routing,
 * optional compaction bean injection, and {@code model.maxTokens} forwarding.
 *
 * @author kongweiguang
 */
class JaAgentCompactionSolonTest {

    /** Binds all new compaction, pruning, summary, and overflow-recovery keys in kebab and camelCase. */
    @Test
    void bindsAllCompactionPropertiesInKebabAndCamelCase() {
        Props props = new Props();
        props.setProperty("ja.agent.compaction.enabled", "false");
        props.setProperty("ja.agent.compaction.context-window-tokens", "64000");
        props.setProperty("ja.agent.compaction.output-reserve-tokens", "4096");
        props.setProperty("ja.agent.compaction.auto-compact-threshold", "0.75");
        props.setProperty("ja.agent.compaction.keep-recent-turns", "3");
        props.setProperty("ja.agent.compaction.keep-recent-tokens", "12000");
        props.setProperty("ja.agent.compaction.targetUtilization", "0.50");
        props.setProperty("ja.agent.compaction.safety-margin-tokens", "1500");
        props.setProperty("ja.agent.compaction.pruning.enabled", "false");
        props.setProperty("ja.agent.compaction.pruning.protect-recent-tokens", "6000");
        props.setProperty("ja.agent.compaction.pruning.maxPreviewChars", "900");
        props.setProperty("ja.agent.compaction.summary.mode", "model");
        props.setProperty("ja.agent.compaction.summary.max-tokens", "2048");
        props.setProperty("ja.agent.compaction.summary.maxCalls", "6");
        props.setProperty("ja.agent.compaction.summary.model-provider", "deepseek");
        props.setProperty("ja.agent.compaction.summary.modelName", "deepseek-chat");
        props.setProperty("ja.agent.compaction.summary.model-api", "openai-completions");
        props.setProperty("ja.agent.compaction.summary.model-endpoint",
                "https://api.deepseek.com/v1/chat/completions");
        props.setProperty("ja.agent.compaction.summary.modelCredentialId", "DEEPSEEK_KEY");
        props.setProperty("ja.agent.compaction.overflow-recovery.enabled", "false");
        props.setProperty("ja.agent.compaction.overflowRecovery.max-attempts", "3");
        props.setProperty("ja.agent.model.max-tokens", "1024");

        withStartedContext(props, ctx -> {
            JaAgentProperties.CompactionProperties compaction =
                    ctx.getBean(JaAgentProperties.class).getCompaction();
            assertThat(compaction.isEnabled()).isFalse();
            assertThat(compaction.getContextWindowTokens()).isEqualTo(64_000);
            assertThat(compaction.getOutputReserveTokens()).isEqualTo(4_096);
            assertThat(compaction.getAutoCompactThreshold()).isEqualTo(0.75);
            assertThat(compaction.getKeepRecentTurns()).isEqualTo(3);
            assertThat(compaction.getKeepRecentTokens()).isEqualTo(12_000);
            assertThat(compaction.getTargetUtilization()).isEqualTo(0.50);
            assertThat(compaction.getSafetyMarginTokens()).isEqualTo(1_500);
            assertThat(compaction.getPruning().isEnabled()).isFalse();
            assertThat(compaction.getPruning().getProtectRecentTokens()).isEqualTo(6_000);
            assertThat(compaction.getPruning().getMaxPreviewChars()).isEqualTo(900);
            assertThat(compaction.getSummary().getMode())
                    .isEqualTo(JaAgentProperties.CompactionProperties.SummaryMode.MODEL);
            assertThat(compaction.getSummary().getMaxTokens()).isEqualTo(2_048);
            assertThat(compaction.getSummary().getMaxCalls()).isEqualTo(6);
            assertThat(compaction.getSummary().getModelProvider()).isEqualTo("deepseek");
            assertThat(compaction.getSummary().getModelName()).isEqualTo("deepseek-chat");
            assertThat(compaction.getSummary().getModelApi()).isEqualTo("openai-completions");
            assertThat(compaction.getSummary().getModelEndpoint())
                    .isEqualTo(URI.create("https://api.deepseek.com/v1/chat/completions"));
            assertThat(compaction.getSummary().getModelCredentialId()).isEqualTo("DEEPSEEK_KEY");
            assertThat(compaction.getOverflowRecovery().isEnabled()).isFalse();
            assertThat(compaction.getOverflowRecovery().getMaxAttempts()).isEqualTo(3);

            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(runtime.maxTokens()).isEqualTo(1024);
            ContextPolicy policy = runtime.contextPolicy();
            assertThat(policy.autoEnabled()).isFalse();
            assertThat(policy.safetyMarginTokens()).isEqualTo(1_500);
            assertThat(policy.keepRecentTokens()).isEqualTo(12_000);
            assertThat(policy.targetUtilization()).isEqualTo(0.50);
            assertThat(policy.protectedToolTokens()).isEqualTo(6_000);
            assertThat(policy.maxSummaryTokens()).isEqualTo(2_048);
            assertThat(policy.maxSummaryCalls()).isEqualTo(6);
            assertThat(policy.observationPruningEnabled()).isFalse();
            assertThat(policy.overflowRecoveryEnabled()).isFalse();
            assertThat(policy.maxOverflowRecoveryAttempts()).isEqualTo(3);
        });
    }

    /** Clamps default token reserves safely when tests configure a tiny context window. */
    @Test
    void clampsCompactionDefaultsForTinyContextWindows() {
        Props props = new Props();
        props.setProperty("ja.agent.compaction.context-window-tokens", "1000");
        props.setProperty("ja.agent.compaction.output-reserve-tokens", "100");
        props.setProperty("ja.agent.compaction.auto-compact-threshold", "0.40");

        withStartedContext(props, ctx -> {
            ContextPolicy policy = ctx.getBean(AgentRuntime.class).contextPolicy();
            assertThat(policy.budget().usableInputTokens()).isEqualTo(900);
            assertThat(policy.safetyMarginTokens()).isEqualTo(90);
            assertThat(policy.keepRecentTokens()).isEqualTo(450);
            assertThat(policy.targetUtilization()).isEqualTo(0.40);
            assertThat(policy.protectedToolTokens()).isEqualTo(225);
            assertThat(policy.maxSummaryTokens()).isEqualTo(225);
        });
    }

    /** Defaults summary mode to deterministic and keeps AUTO deterministic on mock routes. */
    @Test
    void autoSummaryModeUsesDeterministicOnMockAndModelOnNonMock() {
        Props mockProps = new Props();
        mockProps.setProperty("ja.agent.model.provider", "mock");
        mockProps.setProperty("ja.agent.model.name", "m1");
        mockProps.setProperty("ja.agent.model.api", ModelApi.MOCK);
        mockProps.setProperty("ja.agent.compaction.summary.mode", "auto");
        withStartedContext(mockProps, ctx -> {
            assertThat(ctx.getBean(SummaryGenerator.class))
                    .isInstanceOf(DeterministicSummaryGenerator.class);
            assertThat(ctx.getBean(CompactionStrategy.class))
                    .isInstanceOf(DefaultCompactionStrategy.class);
        });

        Props realProps = new Props();
        realProps.setProperty("ja.agent.model.provider", "openai");
        realProps.setProperty("ja.agent.model.name", "gpt-4.1-mini");
        realProps.setProperty("ja.agent.model.api", ModelApi.OPENAI_COMPLETIONS);
        realProps.setProperty("ja.agent.compaction.summary.mode", "auto");
        withStartedContext(realProps, ctx -> assertThat(ctx.getBean(SummaryGenerator.class))
                .isInstanceOf(ModelSummaryGenerator.class));
    }

    /** MODEL mode routes summaries to the configured dedicated model override. */
    @Test
    void modelSummaryModeHonorsDedicatedSummaryRoute() {
        Props props = new Props();
        props.setProperty("ja.agent.model.provider", "mock");
        props.setProperty("ja.agent.model.name", "primary-model");
        props.setProperty("ja.agent.model.api", ModelApi.MOCK);
        props.setProperty("ja.agent.compaction.summary.mode", "model");
        props.setProperty("ja.agent.compaction.summary.model-name", "summary-model");

        AtomicBoolean sawSummaryModel = new AtomicBoolean();
        MockModelProvider mockProvider = new MockModelProvider()
                .enqueueText("## Goal\nSummarized cleanly");
        // Wrap MockModelProvider to capture the resolved summary model name.
        ModelProvider recordingProvider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public boolean supports(ModelRef model) {
                return ModelApi.MOCK.equals(model.api());
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellationToken) {
                if ("summary-model".equals(request.model().model())) {
                    sawSummaryModel.set(true);
                }
                return mockProvider.stream(request, cancellationToken);
            }
        };

        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut("recordingProvider", recordingProvider);
        ctx.start();
        try {
            SummaryGenerator generator = ctx.getBean(SummaryGenerator.class);
            assertThat(generator).isInstanceOf(ModelSummaryGenerator.class);
            String summary = generator.summarize(List.of(UserMessage.text("hello")));
            assertThat(summary).contains("Summarized cleanly");
            assertThat(sawSummaryModel).isTrue();
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Host-registered TokenEstimator, SummaryGenerator, and CompactionStrategy beans win. */
    @Test
    void hostCompactionBeansTakePrecedence() {
        TokenEstimator customEstimator = new TokenEstimator() {
            @Override
            public long estimateText(String text) {
                return 3L;
            }

            @Override
            public long estimate(Message message) {
                return 7L;
            }
        };
        SummaryGenerator customSummary = messages -> "custom-summary";
        CompactionStrategy customStrategy = new CompactionStrategy() {
            @Override
            public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
                return Optional.empty();
            }

            @Override
            public CompactionResult compact(
                    SessionTree tree,
                    ContextPolicy policy,
                    CompactionRequest request,
                    long fixedRequestTokens,
                    long currentEffectiveTokens,
                    EstimateSource estimateSource,
                    CancellationToken cancellation) {
                return new CompactionResult.Skipped(
                        CompactionResult.SkipReason.BELOW_THRESHOLD, ContextUsage.empty(policy));
            }
        };

        AppContext ctx = new AppContext(new Props());
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(TokenEstimator.class, customEstimator);
        ctx.wrapAndPut(SummaryGenerator.class, customSummary);
        ctx.wrapAndPut(CompactionStrategy.class, customStrategy);
        ctx.start();
        try {
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(runtime.tokenEstimator()).isSameAs(customEstimator);
            assertThat(runtime.compactionStrategy()).isSameAs(customStrategy);
            assertThat(ctx.getBean(SummaryGenerator.class)).isSameAs(customSummary);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Host SummaryGenerator is reused when no custom CompactionStrategy is supplied. */
    @Test
    void hostSummaryGeneratorIsUsedByDefaultStrategy() {
        SummaryGenerator customSummary = messages -> "host-summary";
        Props props = new Props();
        props.setProperty("ja.agent.compaction.summary.mode", "model");
        props.setProperty("ja.agent.model.api", "unregistered-api");

        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(SummaryGenerator.class, customSummary);
        ctx.start();
        try {
            // If defaultSummaryGenerator had executed, resolving "unregistered-api" would have thrown.
            assertThat(ctx.getBean(SummaryGenerator.class)).isSameAs(customSummary);
            assertThat(ctx.getBean(CompactionStrategy.class))
                    .isInstanceOf(DefaultCompactionStrategy.class);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Starts a fresh Solon context with the Ja plugin and always tears both down cleanly. */
    private static void withStartedContext(Props props, Consumer<AppContext> assertion) {
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.start();
        try {
            assertion.accept(ctx);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }
}
