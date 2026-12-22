/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.PromptCachePolicy;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies 1.0 governance, caching, admission, SSE, approval, sub-run, and attachment property
 * binding and conversion into core {@link RuntimeSettings} (SP01, SP08).
 *
 * @author kongweiguang
 */
class JaAgentPhase8PropertiesTest {
    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-01T08:00:00Z");
    private static final Instant DEADLINE_INSTANT = Instant.parse("2026-12-31T23:59:59Z");
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentAutoConfiguration.class));

    /** Checks defaults across all governance, approval, sub-run, and attachment sections. */
    @Test
    void exposesUnifiedRuntimeSettingsDefaults() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            JaAgentProperties properties = context.getBean(JaAgentProperties.class);
            RuntimeSettings settings = properties.toRuntimeSettings();

            assertThat(settings.runBudget().maxModelCalls()).isNull();
            assertThat(settings.toolExecutionPolicy().timeout()).isEqualTo(Duration.ofSeconds(30L));
            assertThat(settings.toolExecutionPolicy().mode()).isEqualTo(ToolExecutionMode.PARALLEL);
            assertThat(settings.toolExecutionPolicy().maxConcurrent()).isEqualTo(8);
            assertThat(settings.toolExecutionPolicy().maxReplayAttempts()).isEqualTo(1);
            assertThat(settings.loopGuardPolicy().enabled()).isTrue();
            assertThat(settings.loopGuardPolicy().exemptTools())
                    .containsExactlyInAnyOrder("ask_user", "wait_subtasks");
            assertThat(settings.promptCachePolicy().mode()).isEqualTo(PromptCachePolicy.Mode.OFF);
            assertThat(settings.admissionPolicy().maxGlobalConcurrentRuns()).isEqualTo(64);
            assertThat(settings.sseBufferSize()).isEqualTo(256);
            assertThat(settings.sseHeartbeatInterval()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(settings.sseMaxTimeout()).isEqualTo(Duration.ofMinutes(10L));
            assertThat(properties.getApproval().getTimeout()).isEqualTo(Duration.ofHours(24L));
            assertThat(properties.getApproval().getPolicyRevision()).isEqualTo("v1");
            assertThat(properties.getSubrun().getMaxDepth()).isEqualTo(2);
            assertThat(properties.getSubrun().getMaxConcurrentChildren()).isEqualTo(4);
            assertThat(properties.getAttachments().getMaxFileBytes()).isEqualTo(10L * 1024L * 1024L);
            assertThat(properties.getAttachments().getMaxRequestBytes()).isEqualTo(25L * 1024L * 1024L);
        });
    }

    /** Binds all 1.0 governance policies and verifies runtime matches {@code toRuntimeSettings()}. */
    @Test
    void bindsGovernancePoliciesAndWiresContractsAndClockIntoRuntime() {
        contextRunner
                .withUserConfiguration(OutputContractAndClockConfiguration.class)
                .withPropertyValues(
                        "ja.agent.budget.max-model-calls=12",
                        "ja.agent.budget.max-tool-calls=24",
                        "ja.agent.budget.max-input-tokens=50000",
                        "ja.agent.budget.max-output-tokens=10000",
                        "ja.agent.budget.max-total-tokens=55000",
                        "ja.agent.budget.max-active-duration=90s",
                        "ja.agent.budget.deadline=" + DEADLINE_INSTANT,
                        "ja.agent.budget.max-cost-amount=2.50",
                        "ja.agent.budget.max-cost-currency=usd",
                        "ja.agent.tool-execution.timeout=12s",
                        "ja.agent.tool-execution.mode=sequential",
                        "ja.agent.tool-execution.max-concurrent=2",
                        "ja.agent.tool-execution.max-replay-attempts=3",
                        "ja.agent.loop-guard.enabled=true",
                        "ja.agent.loop-guard.window-size=10",
                        "ja.agent.loop-guard.repeat-threshold=4",
                        "ja.agent.loop-guard.consecutive-failure-threshold=5",
                        "ja.agent.loop-guard.exempt-tools=ask_user,wait_subtasks,poll_job",
                        "ja.agent.prompt-cache.mode=extended",
                        "ja.agent.prompt-cache.cache-key=tenant-prefix",
                        "ja.agent.prompt-cache.retention=1h",
                        "ja.agent.prompt-cache.cache-system-prompt=true",
                        "ja.agent.prompt-cache.cache-tools=true",
                        "ja.agent.prompt-cache.cache-history-breakpoint=true",
                        "ja.agent.admission.max-global-concurrent-runs=32",
                        "ja.agent.admission.max-tenant-concurrent-runs=8",
                        "ja.agent.admission.max-concurrent-tools-per-run=2",
                        "ja.agent.admission.max-global-concurrent-tools=16",
                        "ja.agent.admission.acquire-timeout=5s",
                        "ja.agent.sse.buffer-size=128",
                        "ja.agent.sse.heartbeat-interval=7s",
                        "ja.agent.sse.max-timeout=3m",
                        "ja.agent.approval.timeout=2h",
                        "ja.agent.approval.policy-revision=rev-9",
                        "ja.agent.approval.required-tools=refund_order",
                        "ja.agent.subrun.max-depth=3",
                        "ja.agent.subrun.max-concurrent-children=2",
                        "ja.agent.subrun.inherit-attachments=true",
                        "ja.agent.subrun.enable-subtask-tool=true",
                        "ja.agent.subrun.allowed-tools=query_orders,calculate",
                        "ja.agent.attachments.max-file-bytes=1048576",
                        "ja.agent.attachments.max-request-bytes=4194304",
                        "ja.agent.attachments.max-attachments-per-message=3",
                        "ja.agent.attachments.max-attachments-per-request=6")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    RuntimeSettings settings = context.getBean(JaAgentProperties.class).toRuntimeSettings();

                    assertThat(runtime.settings()).isEqualTo(settings);
                    assertThat(runtime.defaultBudget().maxModelCalls()).isEqualTo(12);
                    assertThat(runtime.defaultBudget().maxToolCalls()).isEqualTo(24);
                    assertThat(runtime.defaultBudget().maxInputTokens()).isEqualTo(50_000L);
                    assertThat(runtime.defaultBudget().maxOutputTokens()).isEqualTo(10_000L);
                    assertThat(runtime.defaultBudget().maxTotalTokens()).isEqualTo(55_000L);
                    assertThat(runtime.defaultBudget().maxActiveDuration()).isEqualTo(Duration.ofSeconds(90L));
                    assertThat(runtime.defaultBudget().deadline()).isEqualTo(DEADLINE_INSTANT);
                    assertThat(runtime.defaultBudget().maxCost().amount())
                            .isEqualByComparingTo(new BigDecimal("2.50"));
                    assertThat(runtime.defaultBudget().maxCost().currency()).isEqualTo("USD");

                    assertThat(runtime.toolExecutionPolicy().timeout()).isEqualTo(Duration.ofSeconds(12L));
                    assertThat(runtime.toolExecutionPolicy().mode()).isEqualTo(ToolExecutionMode.SEQUENTIAL);
                    assertThat(runtime.toolExecutionPolicy().maxConcurrent()).isEqualTo(2);
                    assertThat(runtime.toolExecutionPolicy().maxReplayAttempts()).isEqualTo(3);

                    assertThat(runtime.loopGuardPolicy().windowSize()).isEqualTo(10);
                    assertThat(runtime.loopGuardPolicy().repeatThreshold()).isEqualTo(4);
                    assertThat(runtime.loopGuardPolicy().consecutiveFailureThreshold()).isEqualTo(5);
                    assertThat(runtime.loopGuardPolicy().exemptTools())
                            .containsExactlyInAnyOrder("ask_user", "wait_subtasks", "poll_job");

                    assertThat(runtime.promptCachePolicy().mode()).isEqualTo(PromptCachePolicy.Mode.EXTENDED);
                    assertThat(runtime.promptCachePolicy().cacheKey()).isEqualTo("tenant-prefix");
                    assertThat(runtime.promptCachePolicy().retention()).isEqualTo("1h");
                    assertThat(runtime.promptCachePolicy().cacheSystemPrompt()).isTrue();
                    assertThat(runtime.promptCachePolicy().cacheTools()).isTrue();
                    assertThat(runtime.promptCachePolicy().cacheHistoryBreakpoint()).isTrue();

                    assertThat(runtime.admissionPolicy().maxGlobalConcurrentRuns()).isEqualTo(32);
                    assertThat(runtime.admissionPolicy().maxTenantConcurrentRuns()).isEqualTo(8);
                    assertThat(runtime.admissionPolicy().maxConcurrentToolsPerRun()).isEqualTo(2);
                    assertThat(runtime.admissionPolicy().maxGlobalConcurrentTools()).isEqualTo(16);
                    assertThat(runtime.admissionPolicy().acquireTimeout()).isEqualTo(Duration.ofSeconds(5L));

                    assertThat(settings.sseBufferSize()).isEqualTo(128);
                    assertThat(settings.sseHeartbeatInterval()).isEqualTo(Duration.ofSeconds(7L));
                    assertThat(settings.sseMaxTimeout()).isEqualTo(Duration.ofMinutes(3L));

                    assertThat(runtime.approvalPolicy().timeout()).isEqualTo(Duration.ofHours(2L));
                    assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("rev-9");
                    assertThat(runtime.approvalPolicy().requiresApproval("refund_order")).isTrue();
                    assertThat(runtime.subRunPolicy().maxDepth()).isEqualTo(3);
                    assertThat(runtime.subRunPolicy().maxConcurrentChildren()).isEqualTo(2);
                    assertThat(runtime.subRunPolicy().inheritAttachments()).isTrue();
                    assertThat(runtime.subRunPolicy().allowedTools())
                            .containsExactlyInAnyOrder("query_orders", "calculate");
                    assertThat(runtime.subtaskToolEnabled()).isTrue();
                    assertThat(runtime.attachmentLimits().maxFileBytes()).isEqualTo(1_048_576L);
                    assertThat(runtime.attachmentLimits().maxRequestBytes()).isEqualTo(4_194_304L);
                    assertThat(runtime.attachmentLimits().maxAttachmentsPerMessage()).isEqualTo(3);
                    assertThat(runtime.attachmentLimits().maxAttachmentsPerRequest()).isEqualTo(6);
                    assertThat(runtime.attachmentLimits().allowedMimeTypes())
                            .containsExactlyInAnyOrderElementsOf(
                                    AttachmentLimits.defaults().allowedMimeTypes());
                    assertThat(runtime.clock().instant()).isEqualTo(FIXED_INSTANT);
                    assertThat(runtime.findOutputContract("incident")).isPresent();
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class OutputContractAndClockConfiguration {
        @Bean
        OutputContract<JsonObject> incidentContract() {
            return OutputContracts.json(
                    "incident", JsonObject.builder().put("type", "object").build());
        }

        @Bean
        Clock clock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
        }
    }
}
