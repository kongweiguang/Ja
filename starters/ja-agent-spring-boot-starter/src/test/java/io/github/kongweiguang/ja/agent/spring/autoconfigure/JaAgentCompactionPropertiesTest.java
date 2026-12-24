/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.EstimateSource;
import io.github.kongweiguang.ja.agent.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies compaction policy binding, summary mode resolution, custom bean overrides, and
 * {@code model.maxTokens} forwarding through {@code RuntimeSettings}.
 *
 * @author kongweiguang
 */
class JaAgentCompactionPropertiesTest {
    private static final Instant NOW = Instant.parse("2026-12-22T05:00:00Z");

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentAutoConfiguration.class));

    /** Checks compaction property defaults and the derived runtime {@link ContextPolicy}. */
    @Test
    void defaultCompactionPropertiesAndPolicyMatchContract() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            JaAgentProperties properties = context.getBean(JaAgentProperties.class);
            JaAgentProperties.CompactionProperties compaction = properties.getCompaction();
            assertThat(compaction.isEnabled()).isTrue();
            assertThat(compaction.getContextWindowTokens()).isEqualTo(128_000);
            assertThat(compaction.getOutputReserveTokens()).isEqualTo(8_192);
            assertThat(compaction.getAutoCompactThreshold()).isEqualTo(0.80);
            assertThat(compaction.getKeepRecentTurns()).isEqualTo(4);
            assertThat(compaction.getKeepRecentTokens()).isEqualTo(16_384);
            assertThat(compaction.getTargetUtilization()).isEqualTo(0.55);
            assertThat(compaction.getSafetyMarginTokens()).isEqualTo(2_048);
            assertThat(compaction.getSummary().getMode())
                    .isEqualTo(JaAgentProperties.CompactionProperties.SummaryMode.DETERMINISTIC);

            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            ContextPolicy policy = runtime.contextPolicy();
            assertThat(policy.autoEnabled()).isTrue();
            assertThat(policy.safetyMarginTokens()).isEqualTo(2_048);
            assertThat(policy.keepRecentTokens()).isEqualTo(16_384);
            assertThat(policy.targetUtilization()).isEqualTo(0.55);
            assertThat(policy.protectedToolTokens()).isEqualTo(8_192);
            assertThat(policy.maxSummaryTokens()).isEqualTo(3_072);
            assertThat(policy.maxSummaryCalls()).isEqualTo(4);
            assertThat(policy.observationPruningEnabled()).isTrue();
            assertThat(policy.overflowRecoveryEnabled()).isTrue();
            assertThat(policy.maxOverflowRecoveryAttempts()).isEqualTo(1);
            assertThat(runtime.maxTokens()).isEqualTo(4_096);
        });
    }

    /** Binds customized compaction properties and forwards explicit {@code model.maxTokens}. */
    @Test
    void bindsCustomizedCompactionPropertiesAndForwardsModelMaxTokens() {
        contextRunner
                .withPropertyValues(
                        "ja.agent.model.max-tokens=2048",
                        "ja.agent.compaction.enabled=false",
                        "ja.agent.compaction.context-window-tokens=64000",
                        "ja.agent.compaction.output-reserve-tokens=4000",
                        "ja.agent.compaction.auto-compact-threshold=0.75",
                        "ja.agent.compaction.keep-recent-turns=2",
                        "ja.agent.compaction.keep-recent-tokens=10000",
                        "ja.agent.compaction.target-utilization=0.50",
                        "ja.agent.compaction.safety-margin-tokens=1024",
                        "ja.agent.compaction.pruning.enabled=false",
                        "ja.agent.compaction.pruning.protect-recent-tokens=4096",
                        "ja.agent.compaction.pruning.max-preview-chars=600",
                        "ja.agent.compaction.summary.mode=deterministic",
                        "ja.agent.compaction.summary.max-tokens=1536",
                        "ja.agent.compaction.summary.max-calls=2",
                        "ja.agent.compaction.summary.model-provider=openai",
                        "ja.agent.compaction.summary.model-name=gpt-4.1-nano",
                        "ja.agent.compaction.summary.model-api=openai-completions",
                        "ja.agent.compaction.summary.model-base-url=https://example.invalid/v1/chat/completions",
                        "ja.agent.compaction.summary.model-credential-id=SUMMARY_KEY",
                        "ja.agent.compaction.overflow-recovery.enabled=false",
                        "ja.agent.compaction.overflow-recovery.max-attempts=3")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JaAgentProperties properties = context.getBean(JaAgentProperties.class);
                    assertThat(properties.getCompaction().getPruning().getMaxPreviewChars())
                            .isEqualTo(600);
                    assertThat(properties.getCompaction().getSummary().getModelBaseUrl())
                            .isEqualTo("https://example.invalid/v1/chat/completions");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.maxTokens()).isEqualTo(2_048);
                    ContextPolicy policy = runtime.contextPolicy();
                    assertThat(policy.autoEnabled()).isFalse();
                    assertThat(policy.budget().contextWindowTokens()).isEqualTo(64_000);
                    assertThat(policy.budget().outputReserveTokens()).isEqualTo(4_000);
                    assertThat(policy.budget().autoCompactThreshold()).isEqualTo(0.75);
                    assertThat(policy.budget().keepRecentTurns()).isEqualTo(2);
                    assertThat(policy.keepRecentTokens()).isEqualTo(10_000);
                    assertThat(policy.targetUtilization()).isEqualTo(0.50);
                    assertThat(policy.safetyMarginTokens()).isEqualTo(1_024);
                    assertThat(policy.observationPruningEnabled()).isFalse();
                    assertThat(policy.protectedToolTokens()).isEqualTo(4_096);
                    assertThat(policy.maxSummaryTokens()).isEqualTo(1_536);
                    assertThat(policy.maxSummaryCalls()).isEqualTo(2);
                    assertThat(policy.overflowRecoveryEnabled()).isFalse();
                    assertThat(policy.maxOverflowRecoveryAttempts()).isEqualTo(3);
                });
    }

    /** Clamps default token reserves safely when tests configure a very small context window. */
    @Test
    void clampsLargeDefaultsForTinyTestWindow() {
        contextRunner
                .withPropertyValues(
                        "ja.agent.compaction.context-window-tokens=500",
                        "ja.agent.compaction.output-reserve-tokens=50",
                        "ja.agent.compaction.auto-compact-threshold=0.40",
                        "ja.agent.compaction.keep-recent-turns=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ContextPolicy policy = context.getBean(AgentRuntime.class).contextPolicy();
                    assertThat(policy.safetyMarginTokens()).isEqualTo(45);
                    assertThat(policy.keepRecentTokens()).isEqualTo(225);
                    assertThat(policy.targetUtilization()).isEqualTo(0.40);
                    assertThat(policy.protectedToolTokens()).isEqualTo(112);
                    assertThat(policy.maxSummaryTokens()).isEqualTo(112);
                    assertThat(policy.inputLimitTokens()).isEqualTo(405L);
                });
    }

    /** Uses deterministic summarization in {@code DETERMINISTIC} mode without calling the provider. */
    @Test
    void deterministicModeNeverCallsProviderForSummary() {
        contextRunner
                .withUserConfiguration(RecordingMockProviderConfiguration.class)
                .withPropertyValues(
                        "ja.agent.model.provider=mock",
                        "ja.agent.model.name=test-model",
                        "ja.agent.model.api=mock",
                        "ja.agent.compaction.summary.mode=deterministic",
                        "ja.agent.compaction.keep-recent-turns=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RecordingMockProvider provider = context.getBean(RecordingMockProvider.class);
                    CompactionOutcome outcome = compactSampleTree(context.getBean(AgentRuntime.class));
                    assertThat(outcome.status()).isEqualTo(CompactionStatus.APPLIED);
                    assertThat(outcome.payload().details().strategy()).isEqualTo("deterministic");
                    assertThat(provider.recordedModels).isEmpty();
                });
    }

    /** Uses {@code ModelSummaryGenerator} in {@code AUTO} mode when the route is non-mock. */
    @Test
    void autoModeUsesModelSummaryForNonMockRoute() {
        contextRunner
                .withUserConfiguration(RecordingCustomProtocolProviderConfiguration.class)
                .withPropertyValues(
                        "ja.agent.model.provider=custom",
                        "ja.agent.model.name=primary-model",
                        "ja.agent.model.api=custom-protocol",
                        "ja.agent.compaction.summary.mode=auto",
                        "ja.agent.compaction.keep-recent-turns=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RecordingCustomProtocolProvider provider =
                            context.getBean(RecordingCustomProtocolProvider.class);
                    CompactionOutcome outcome = compactSampleTree(context.getBean(AgentRuntime.class));
                    assertThat(outcome.status()).isEqualTo(CompactionStatus.APPLIED);
                    assertThat(outcome.payload().details().strategy()).isEqualTo("model");
                    assertThat(outcome.payload().summary()).contains("Short model summary");
                    assertThat(provider.recordedModels).containsExactly("primary-model");
                });
    }

    /** Uses {@code ModelSummaryGenerator} in {@code MODEL} mode even on mock routes. */
    @Test
    void modelModeCallsDedicatedSummaryRouteEvenForMockApi() {
        contextRunner
                .withUserConfiguration(RecordingMockProviderConfiguration.class)
                .withPropertyValues(
                        "ja.agent.model.provider=mock",
                        "ja.agent.model.name=primary-model",
                        "ja.agent.model.api=mock",
                        "ja.agent.compaction.summary.mode=model",
                        "ja.agent.compaction.summary.model-name=summary-model",
                        "ja.agent.compaction.keep-recent-turns=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RecordingMockProvider provider = context.getBean(RecordingMockProvider.class);
                    CompactionOutcome outcome = compactSampleTree(context.getBean(AgentRuntime.class));
                    assertThat(outcome.status()).isEqualTo(CompactionStatus.APPLIED);
                    assertThat(outcome.payload().details().strategy()).isEqualTo("model");
                    assertThat(provider.recordedModels).containsExactly("summary-model");
                });
    }

    /** Preserves Gemini endpoint normalization and custom-origin conservative capabilities. */
    @Test
    void geminiSummaryModelRefNormalizesEndpointAndPreservesCapabilities() {
        ModelRef expected = ModelRef.gemini(
                "gemini-2.5-flash", URI.create("https://gemini.example.invalid/v1beta"));
        contextRunner
                .withUserConfiguration(RecordingGeminiProviderConfiguration.class)
                .withPropertyValues(
                        "ja.agent.model.provider=mock",
                        "ja.agent.model.name=primary-model",
                        "ja.agent.model.api=mock",
                        "ja.agent.compaction.summary.mode=model",
                        "ja.agent.compaction.summary.model-provider=google",
                        "ja.agent.compaction.summary.model-name=models/gemini-2.5-flash",
                        "ja.agent.compaction.summary.model-api=" + ModelApi.GOOGLE_GEMINI,
                        "ja.agent.compaction.summary.model-base-url=https://gemini.example.invalid/v1beta",
                        "ja.agent.compaction.summary.model-credential-id=SUMMARY_GEMINI_KEY",
                        "ja.agent.compaction.keep-recent-turns=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RecordingGeminiProvider provider = context.getBean(RecordingGeminiProvider.class);
                    CompactionOutcome outcome = compactSampleTree(context.getBean(AgentRuntime.class));
                    assertThat(outcome.status()).isEqualTo(CompactionStatus.APPLIED);
                    assertThat(outcome.payload().details().strategy()).isEqualTo("model");
                    assertThat(provider.recordedRefs).hasSize(1);
                    ModelRef actual = provider.recordedRefs.getFirst();
                    assertThat(actual.provider()).isEqualTo("google");
                    assertThat(actual.model()).isEqualTo(expected.model());
                    assertThat(actual.api()).isEqualTo(ModelApi.GOOGLE_GEMINI);
                    assertThat(actual.endpoint()).isEqualTo(expected.endpoint());
                    assertThat(actual.credentialId()).isEqualTo("SUMMARY_GEMINI_KEY");
                    assertThat(actual.capabilities())
                            .isEqualTo(ModelCapabilities.conservative());
                });
    }

    /** Wires custom {@link TokenEstimator} and {@link SummaryGenerator} beans into the default strategy. */
    @Test
    void customEstimatorAndSummaryGeneratorBeansAreWired() {
        contextRunner
                .withUserConfiguration(CustomEstimatorAndSummaryConfiguration.class)
                .withPropertyValues("ja.agent.compaction.keep-recent-turns=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    CountingTokenEstimator estimator = context.getBean(CountingTokenEstimator.class);
                    CustomSummaryGenerator generator = context.getBean(CustomSummaryGenerator.class);

                    assertThat(runtime.tokenEstimator()).isSameAs(estimator);
                    CompactionOutcome outcome = compactSampleTree(runtime);
                    assertThat(outcome.status()).isEqualTo(CompactionStatus.APPLIED);
                    assertThat(outcome.payload().summary()).isEqualTo("custom-summary");
                    assertThat(generator.invocations.get()).isEqualTo(1);
                    assertThat(estimator.invocations.get()).isPositive();
                });
    }

    /** Lets a custom {@link CompactionStrategy} bean override the default auto-configured strategy. */
    @Test
    void customCompactionStrategyBeanOverridesDefault() {
        contextRunner
                .withUserConfiguration(CustomCompactionStrategyConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.compactionStrategy())
                            .isSameAs(context.getBean(CompactionStrategy.class));
                });
    }

    /** Compacts a multi-turn sample session tree with guaranteed token reduction. */
    private static CompactionOutcome compactSampleTree(AgentRuntime runtime) {
        SessionKey key = SessionKey.of("session-compact");
        String longText = "verbose conversation history line ".repeat(120);
        List<SessionEntry> entries = new ArrayList<>();
        entries.add(SessionEntry.message("e1", key.sessionId(), null, 1L, UserMessage.text(longText), NOW));
        entries.add(SessionEntry.message("e2", key.sessionId(), "e1", 2L, assistantMessage(longText), NOW));
        entries.add(SessionEntry.message("e3", key.sessionId(), "e2", 3L, UserMessage.text(longText), NOW));
        entries.add(SessionEntry.message("e4", key.sessionId(), "e3", 4L, assistantMessage(longText), NOW));
        entries.add(SessionEntry.message("e5", key.sessionId(), "e4", 5L, UserMessage.text("final question"), NOW));
        entries.add(SessionEntry.message("e6", key.sessionId(), "e5", 6L, assistantMessage("final answer"), NOW));
        SessionSnapshot snapshot =
                new SessionSnapshot(key, 6L, "e6", null, "test", Map.of(), NOW, NOW, null);
        SessionTree tree = new SessionTree(snapshot, entries);
        ContextPolicy policy = new ContextPolicy(
                new ContextBudget(16_000, 1_000, 0.50, 1),
                true,
                200,
                100,
                0.30,
                100,
                500,
                4,
                true,
                true,
                1);
        return runtime.compactionStrategy().compact(
                tree,
                policy,
                CompactionRequest.manual(),
                0L,
                10_000L,
                EstimateSource.HEURISTIC,
                CancellationToken.none());
    }

    /** Creates a minimal text assistant message for session-tree compaction fixtures. */
    private static AssistantMessage assistantMessage(String text) {
        return new AssistantMessage(
                List.of(TextContent.of(text)),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.STOP,
                null,
                NOW,
                Duration.ZERO);
    }

    @Configuration(proxyBeanMethods = false)
    static class RecordingMockProviderConfiguration {
        @Bean
        RecordingMockProvider recordingMockProvider() {
            return new RecordingMockProvider();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class RecordingCustomProtocolProviderConfiguration {
        @Bean
        RecordingCustomProtocolProvider recordingCustomProtocolProvider() {
            return new RecordingCustomProtocolProvider();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class RecordingGeminiProviderConfiguration {
        @Bean
        RecordingGeminiProvider recordingGeminiProvider() {
            return new RecordingGeminiProvider();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomEstimatorAndSummaryConfiguration {
        @Bean
        CountingTokenEstimator countingTokenEstimator() {
            return new CountingTokenEstimator();
        }

        @Bean
        CustomSummaryGenerator customSummaryGenerator() {
            return new CustomSummaryGenerator();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomCompactionStrategyConfiguration {
        @Bean
        CompactionStrategy customCompactionStrategy() {
            return (tree, policy, request, fixedTokens, currentTokens, source, cancellation) ->
                    CompactionOutcome.skipped("custom_skip");
        }
    }

    static final class RecordingMockProvider implements ModelProvider {
        private final CopyOnWriteArrayList<String> recordedModels = new CopyOnWriteArrayList<>();

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return model == null ? ModelCapabilities.textOnly() : model.capabilities();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            recordedModels.add(request.model().model());
            AssistantMessage message = new AssistantMessage(
                    List.of(TextContent.of("Short model summary")),
                    request.model().api(),
                    request.model().provider(),
                    request.model().model(),
                    null,
                    Usage.ZERO,
                    StopReason.STOP,
                    null,
                    NOW,
                    Duration.ZERO);
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
            (sink == null ? ModelEventSink.noop() : sink).accept(done);
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
            stream.complete(done, message);
            return stream;
        }
    }

    static final class RecordingCustomProtocolProvider implements ModelProvider {
        private final CopyOnWriteArrayList<String> recordedModels = new CopyOnWriteArrayList<>();

        @Override
        public String api() {
            return "custom-protocol";
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return model == null ? ModelCapabilities.textOnly() : model.capabilities();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            recordedModels.add(request.model().model());
            AssistantMessage message = new AssistantMessage(
                    List.of(TextContent.of("Short model summary")),
                    request.model().api(),
                    request.model().provider(),
                    request.model().model(),
                    null,
                    Usage.ZERO,
                    StopReason.STOP,
                    null,
                    NOW,
                    Duration.ZERO);
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
            (sink == null ? ModelEventSink.noop() : sink).accept(done);
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
            stream.complete(done, message);
            return stream;
        }
    }

    static final class RecordingGeminiProvider implements ModelProvider {
        private final CopyOnWriteArrayList<ModelRef> recordedRefs = new CopyOnWriteArrayList<>();

        @Override
        public String api() {
            return ModelApi.GOOGLE_GEMINI;
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return model == null ? ModelCapabilities.textOnly() : model.capabilities();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            recordedRefs.add(request.model());
            AssistantMessage message = new AssistantMessage(
                    List.of(TextContent.of("Short model summary")),
                    request.model().api(),
                    request.model().provider(),
                    request.model().model(),
                    null,
                    Usage.ZERO,
                    StopReason.STOP,
                    null,
                    NOW,
                    Duration.ZERO);
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
            (sink == null ? ModelEventSink.noop() : sink).accept(done);
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
            stream.complete(done, message);
            return stream;
        }
    }

    static final class CountingTokenEstimator implements TokenEstimator {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public long estimateText(String text) {
            invocations.incrementAndGet();
            return text == null ? 0L : Math.max(1L, text.length() / 4L);
        }

        @Override
        public long estimate(Message message) {
            invocations.incrementAndGet();
            return 4L + estimateText(message.toString());
        }
    }

    static final class CustomSummaryGenerator implements SummaryGenerator {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public String summarize(List<Message> messages) {
            invocations.incrementAndGet();
            return "custom-summary";
        }
    }
}
