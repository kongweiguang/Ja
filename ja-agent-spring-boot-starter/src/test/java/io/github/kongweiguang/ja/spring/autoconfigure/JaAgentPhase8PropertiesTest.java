/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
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
 * Verifies Phase 8 configuration property defaults and their runtime builder wiring.
 *
 * @author kongweiguang
 */
class JaAgentPhase8PropertiesTest {
    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-01T08:00:00Z");
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentAutoConfiguration.class));

    /** Checks every new property section exposes the frozen Phase 8 defaults. */
    @Test
    void exposesPhase8PropertyDefaults() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            JaAgentProperties properties = context.getBean(JaAgentProperties.class);

            JaAgentProperties.ObservabilityProperties observability = properties.getObservability();
            assertThat(observability.isEnabled()).isTrue();
            assertThat(observability.isMetricsEnabled()).isTrue();
            assertThat(observability.isTracingEnabled()).isFalse();
            assertThat(observability.isHistogramEnabled()).isFalse();
            assertThat(observability.getAllowedProviders())
                    .containsExactlyInAnyOrder("openai", "anthropic", "mock");
            assertThat(observability.getAllowedModels()).isEmpty();
            assertThat(observability.getAllowedToolNames()).isEmpty();

            assertThat(properties.getApproval().getTimeout()).isEqualTo(Duration.ofHours(24));
            assertThat(properties.getApproval().getPolicyRevision()).isEqualTo("v1");

            JaAgentProperties.SubrunProperties subrun = properties.getSubrun();
            assertThat(subrun.getMaxDepth()).isEqualTo(2);
            assertThat(subrun.getMaxConcurrentChildren()).isEqualTo(4);
            assertThat(subrun.isInheritAttachments()).isFalse();
            assertThat(subrun.isEnableSubtaskTool()).isFalse();
            assertThat(subrun.getAllowedTools()).isEmpty();

            JaAgentProperties.AttachmentProperties attachments = properties.getAttachments();
            assertThat(attachments.getMaxFileBytes()).isEqualTo(10L * 1024 * 1024);
            assertThat(attachments.getMaxRequestBytes()).isEqualTo(25L * 1024 * 1024);
            assertThat(attachments.getMaxAttachmentsPerMessage()).isEqualTo(8);
            assertThat(attachments.getMaxAttachmentsPerRequest()).isEqualTo(16);
        });
    }

    /** Binds every Phase 8 property section and wires contracts and clock into the runtime. */
    @Test
    void bindsPhase8PropertiesAndWiresContractsAndClockIntoRuntime() {
        contextRunner
                .withUserConfiguration(OutputContractAndClockConfiguration.class)
                .withPropertyValues(
                        "ja.agent.approval.timeout=2h",
                        "ja.agent.approval.policy-revision=rev-9",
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
                    assertThat(runtime.approvalPolicy().timeout()).isEqualTo(Duration.ofHours(2));
                    assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("rev-9");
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
                    assertThat(runtime.findOutputContract("incident").orElseThrow().resultType())
                            .isEqualTo(JsonObject.class);
                    assertThat(runtime.outputContracts()).containsKey("incident");
                });
    }

    /** Contributes one structured-output contract and a fixed clock to the runtime builder. */
    @Configuration(proxyBeanMethods = false)
    static class OutputContractAndClockConfiguration {
        /** Creates a valid host-owned output contract bean. */
        @Bean
        OutputContract<JsonObject> incidentContract() {
            return OutputContracts.json(
                    "incident", JsonObject.builder().put("type", "object").build());
        }

        /** Creates a deterministic clock bean for wiring verification. */
        @Bean
        Clock clock() {
            return Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
        }
    }
}
