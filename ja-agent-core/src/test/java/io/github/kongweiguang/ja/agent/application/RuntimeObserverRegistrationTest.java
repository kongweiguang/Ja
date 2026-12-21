/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.agent.application.subrun.DelegateSubtaskTool;
import io.github.kongweiguang.ja.agent.application.subrun.GetSubtaskResultTool;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Verifies runtime composition registration: Phase 8 configuration defaults and overrides, output
 * contract registry deduplication, reserved tool-name rejection, built-in subtask tools, observer
 * middleware/extension ordering, and cached-session snapshots.
 *
 * @author kongweiguang
 */
class RuntimeObserverRegistrationTest {
    /** Minimal record used as a structured-output contract result type. */
    record Report(String title) {
    }

    /** Conflicting result type used for the same contract identity. */
    record Conflict(String other) {
    }

    /** Builder defaults expose Phase 8 configuration and wired runtime collaborators. */
    @Test
    void builderDefaultsExposePhase8ConfigurationAndCollaborators() {
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider()).build()) {
            assertEquals(Duration.ofHours(24), runtime.approvalPolicy().timeout());
            assertEquals("v1", runtime.approvalPolicy().policyRevision());
            assertNotNull(runtime.approvalPolicy().argumentProjector());
            assertNotNull(runtime.clock());
            assertEquals(AttachmentLimits.defaults(), runtime.attachmentLimits());
            assertTrue(runtime.outputContracts().isEmpty());
            assertEquals(SubRunPolicy.defaults(), runtime.subRunPolicy());
            assertFalse(runtime.subtaskToolEnabled());
            assertTrue(runtime.tools().isEmpty());
            assertNotNull(runtime.attachmentPolicy());
            assertNotNull(runtime.approvalCoordinator());
            assertNotNull(runtime.subRunExecutor());
            assertNotNull(runtime.expiryScheduler());
            assertTrue(runtime.cachedSessions().isEmpty());
            assertTrue(runtime.findOutputContract("missing").isEmpty());
            assertTrue(runtime.findOutputContract(null).isEmpty());
        }
    }

    /** Explicit Phase 8 builder configuration is retained and enables frozen built-in subtask tools. */
    @Test
    void builderRecordsExplicitPhase8ConfigurationAndBuiltInSubtaskTools() {
        ApprovalPolicy policy = new ApprovalPolicy(
                Duration.ofMinutes(30),
                DefaultApprovalArgumentProjector.strictDefault(),
                "rev-registration");
        Clock clock = Clock.fixed(Instant.parse("2026-03-01T00:00:00Z"), ZoneOffset.UTC);
        AttachmentLimits limits = new AttachmentLimits(
                1024, 2048, 1, 2, Set.of("image/png"));
        SubRunPolicy subRunPolicy = new SubRunPolicy(3, 2, true, Set.of("echo"));
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .approvalPolicy(policy)
                .clock(clock)
                .attachmentLimits(limits)
                .subRunPolicy(subRunPolicy)
                .enableSubtaskTool(true)
                .build()) {
            assertSame(policy, runtime.approvalPolicy());
            assertSame(clock, runtime.clock());
            assertEquals(limits, runtime.attachmentLimits());
            assertSame(subRunPolicy, runtime.subRunPolicy());
            assertTrue(runtime.subtaskToolEnabled());
            assertEquals(2, runtime.tools().size());
            assertInstanceOf(
                    DelegateSubtaskTool.class,
                    runtime.tools().find("delegate_subtask").orElseThrow());
            assertInstanceOf(
                    GetSubtaskResultTool.class,
                    runtime.tools().find("get_subtask_result").orElseThrow());
            assertTrue(runtime.tools().isFrozen());
            assertThrows(
                    JaException.class,
                    () -> runtime.tools().register(Tools.define(
                            "late",
                            "must fail on frozen catalog",
                            io.github.kongweiguang.ja.ai.domain.json.JsonObject.empty(),
                            ToolFlags.defaults(),
                            (context, arguments, cancellation, updates) ->
                                    CompletableFuture.completedFuture(
                                            io.github.kongweiguang.ja.agent.domain.tool.ToolResult.text("x")))));
        }
    }

    /** Identical contracts deduplicate while conflicting shape fingerprints and reserved tools fail. */
    @Test
    void outputContractsDeduplicateAndRejectConflictsAndReservedToolNames() {
        OutputContract<Report> first = OutputContracts.forRecord("report_v1", Report.class);
        OutputContract<Report> second = OutputContracts.forRecord("report_v1", Report.class);
        OutputContract<Conflict> conflict = OutputContracts.forRecord("report_v1", Conflict.class);
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .outputContract(first)
                .outputContract(second)
                .build()) {
            assertEquals(1, runtime.outputContracts().size());
            assertSame(first, runtime.findOutputContract("report_v1").orElseThrow());
            assertEquals(Optional.of(first), runtime.findOutputContract("report_v1"));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> runtime.outputContracts().put("other", first));
        }
        JaException duplicateConflict = assertThrows(
                JaException.class,
                () -> AgentTestSupport.runtime(new ScriptedMockProvider())
                        .outputContract(first)
                        .outputContract(conflict));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, duplicateConflict.errorCode());

        AgentTool reserved = Tools.define(
                "ja_submit_output",
                "reserved synthetic output tool",
                io.github.kongweiguang.ja.ai.domain.json.JsonObject.empty(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(
                                io.github.kongweiguang.ja.agent.domain.tool.ToolResult.text("x")));
        JaException directReject = assertThrows(
                JaException.class,
                () -> AgentTestSupport.runtime(new ScriptedMockProvider()).tool(reserved));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, directReject.errorCode());

        AgentExtension extension = new AgentExtension() {
            @Override
            public String id() {
                return "reserved-extension";
            }

            @Override
            public List<AgentTool> tools() {
                return List.of(reserved);
            }
        };
        AgentRuntime.Builder builder =
                AgentTestSupport.runtime(new ScriptedMockProvider()).extension(extension);
        JaException extensionReject = assertThrows(JaException.class, builder::build);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, extensionReject.errorCode());
    }

    /** Middleware, guardrails, extensions, and cached session facades register in stable order. */
    @Test
    void middlewareGuardrailExtensionAndSessionRegistrationOrder() {
        AgentMiddleware late = middleware(20);
        AgentMiddleware early = middleware(10);
        AgentMiddleware extensionMiddleware = middleware(15);
        ToolGuardrail guardrail = (context, tool, arguments) -> new GuardrailDecision.Allow();
        ToolGuardrail extensionGuardrail = (context, tool, arguments) -> new GuardrailDecision.Allow();
        PromptSection extensionSection = new PromptSection("extension-section", 5, "extension prompt");
        AgentTool baseTool = tool("base_tool");
        AgentTool extensionTool = tool("extension_tool");
        AgentExtension extension = new AgentExtension() {
            @Override
            public String id() {
                return "observer-extension";
            }

            @Override
            public List<AgentTool> tools() {
                return List.of(extensionTool);
            }

            @Override
            public List<AgentMiddleware> middlewares() {
                return List.of(extensionMiddleware);
            }

            @Override
            public List<ToolGuardrail> guardrails() {
                return List.of(extensionGuardrail);
            }

            @Override
            public List<PromptSection> promptSections() {
                return List.of(extensionSection);
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .tool(baseTool)
                .middleware(late)
                .middleware(early)
                .guardrail(guardrail)
                .extension(extension)
                .build()) {
            assertEquals(List.of(early, extensionMiddleware, late), runtime.middlewares());
            assertEquals(List.of(guardrail, extensionGuardrail), runtime.guardrails());
            assertEquals(List.of(extension), runtime.extensions());
            assertEquals(List.of(extensionSection), runtime.promptSections());
            assertTrue(runtime.tools().find("base_tool").isPresent());
            assertTrue(runtime.tools().find("extension_tool").isPresent());

            SessionKey firstKey = SessionKey.of("cache-first");
            SessionKey secondKey = SessionKey.of("cache-second");
            AgentSession first = runtime.openSession(firstKey);
            AgentSession second = runtime.openSession(secondKey);
            assertSame(first, runtime.openSession(firstKey));
            assertEquals(2, runtime.cachedSessions().size());
            assertTrue(runtime.cachedSessions().contains(first));
            assertTrue(runtime.cachedSessions().contains(second));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> runtime.cachedSessions().add(first));

            first.close(Duration.ZERO);
            assertEquals(1, runtime.cachedSessions().size());
            AgentSession reopened = runtime.openSession(firstKey);
            assertNotSame(first, reopened);
            assertEquals(2, runtime.cachedSessions().size());
            assertTrue(runtime.cachedSessions().contains(reopened));
        }
        JaException duplicateExtension = assertThrows(
                JaException.class,
                () -> AgentTestSupport.runtime(new ScriptedMockProvider())
                        .extension(extension)
                        .extension(extension));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, duplicateExtension.errorCode());
    }

    /** Creates a no-op middleware with the supplied ordering value. */
    private static AgentMiddleware middleware(int order) {
        return new AgentMiddleware() {
            @Override
            public int order() {
                return order;
            }
        };
    }

    /** Creates a minimal echo tool with permissive empty object arguments. */
    private static AgentTool tool(String name) {
        return Tools.define(
                name,
                "test tool " + name,
                io.github.kongweiguang.ja.ai.domain.json.JsonObject.builder()
                        .put("type", "object")
                        .put("properties", io.github.kongweiguang.ja.ai.domain.json.JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.defaults(),
                (context, arguments, cancellation, updates) ->
                        CompletableFuture.completedFuture(
                                io.github.kongweiguang.ja.agent.domain.tool.ToolResult.text("ok")));
    }
}
