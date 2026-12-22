/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.local.LocalWorkspaceProvider;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link WorkspaceExtension} tool registration, flags, fingerprints, and lifecycle.
 *
 * @author kongweiguang
 */
class WorkspaceExtensionTest {
    @TempDir
    Path tempDir;

    @Test
    void registersFourToolsByDefaultAndFiveWhenCommandsEnabled() {
        Path root = tempDir.resolve("ext");
        WorkspacePolicy defaultPolicy = WorkspacePolicy.defaults();
        LocalWorkspaceProvider defaultProvider = LocalWorkspaceProvider.sandboxed(root, defaultPolicy);
        WorkspaceExtension defaultExt = new WorkspaceExtension(defaultProvider);

        Map<String, AgentTool> defaultTools = indexByName(defaultExt);
        assertEquals(4, defaultTools.size());
        assertEquals(defaultPolicy, defaultExt.policy());
        assertFalse(defaultTools.containsKey("execute_command"));
        ToolOrigin expectedOrigin = ToolOrigin.extension(WorkspaceExtension.EXTENSION_NAME);
        defaultTools.values().forEach(tool -> assertEquals(expectedOrigin, tool.origin()));
        assertReadFlags(defaultTools.get("list_files").flags());
        assertReadFlags(defaultTools.get("read_file").flags());
        assertWriteFlags(defaultTools.get("write_file").flags());
        assertWriteFlags(defaultTools.get("delete_file").flags());

        WorkspacePolicy cmdPolicy = defaultPolicy.toBuilder().allowCommands(true).build();
        LocalWorkspaceProvider cmdProvider = LocalWorkspaceProvider.sandboxed(root, cmdPolicy);
        WorkspaceExtension cmdExt = new WorkspaceExtension(cmdProvider);

        Map<String, AgentTool> cmdTools = indexByName(cmdExt);
        assertEquals(5, cmdTools.size());
        assertEquals(cmdPolicy, cmdExt.policy());
        assertTrue(cmdTools.containsKey("execute_command"));
        assertEquals(expectedOrigin, cmdTools.get("execute_command").origin());
        assertWriteFlags(cmdTools.get("execute_command").flags());

        // Environment fingerprint changes whenever policy or command enablement changes.
        assertNotEquals(
                defaultTools.get("read_file").environmentFingerprint(),
                cmdTools.get("read_file").environmentFingerprint());
    }

    @Test
    void usesDefaultProviderPolicyWhenProviderDoesNotOverride() {
        WorkspaceProvider minimalProvider = (context, cancellation) -> {
            throw new UnsupportedOperationException("not needed for registration test");
        };
        assertEquals(WorkspacePolicy.defaults(), minimalProvider.policy());

        WorkspaceExtension extension = new WorkspaceExtension(minimalProvider);
        Map<String, AgentTool> tools = indexByName(extension);
        assertEquals(4, tools.size());
        assertFalse(tools.containsKey("execute_command"));
    }

    @Test
    void executesWriteReadListDeleteFlowThroughAgentTools() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.defaults();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("tools-flow"), policy);
        WorkspaceExtension extension = new WorkspaceExtension(provider);
        Map<String, AgentTool> tools = indexByName(extension);
        ToolCallContext ctx = context();

        ToolResult writeRes = tools.get("write_file")
                .execute(
                        ctx,
                        JsonObject.builder().put("path", "notes/hello.md").put("content", "Hello Ja").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertFalse(writeRes.isError());

        ToolResult readRes = tools.get("read_file")
                .execute(
                        ctx,
                        JsonObject.builder().put("path", "notes/hello.md").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertFalse(readRes.isError());
        assertEquals("Hello Ja", readRes.text());

        ToolResult listRes = tools.get("list_files")
                .execute(
                        ctx,
                        JsonObject.builder().put("path", "notes").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertFalse(listRes.isError());
        assertTrue(listRes.text().contains("notes/hello.md"));

        // Invalid traversal returns recoverable ToolResult.error rather than throwing.
        ToolResult escapeRes = tools.get("read_file")
                .execute(
                        ctx,
                        JsonObject.builder().put("path", "../outside.txt").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertTrue(escapeRes.isError());

        // Unexpected field rejected by strict argument validation.
        ToolResult extraArgRes = tools.get("list_files")
                .execute(
                        ctx,
                        JsonObject.builder().put("unknown", "x").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertTrue(extraArgRes.isError());

        ToolResult deleteRes = tools.get("delete_file")
                .execute(
                        ctx,
                        JsonObject.builder().put("path", "notes/hello.md").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertFalse(deleteRes.isError());
        assertTrue(deleteRes.text().contains("Deleted"));
    }

    @Test
    void listFilesToolReportsScanTruncationInTextAndDetails() throws Exception {
        WorkspacePolicy policy = WorkspacePolicy.builder()
                .maxListEntries(10)
                .maxScannedEntries(3)
                .build();
        LocalWorkspaceProvider provider = LocalWorkspaceProvider.sandboxed(tempDir.resolve("tools-trunc"), policy);
        WorkspaceExtension extension = new WorkspaceExtension(provider);
        Map<String, AgentTool> tools = indexByName(extension);
        ToolCallContext ctx = context();

        for (int i = 0; i < 6; i++) {
            ToolResult writeRes = tools.get("write_file")
                    .execute(
                            ctx,
                            JsonObject.builder()
                                    .put("path", "many/f-" + i + ".txt")
                                    .put("content", "ok")
                                    .build(),
                            CancellationToken.none(),
                            ToolUpdateSink.noop())
                    .toCompletableFuture()
                    .get();
            assertFalse(writeRes.isError());
        }

        ToolResult listRes = tools.get("list_files")
                .execute(
                        ctx,
                        JsonObject.builder().put("path", "many").build(),
                        CancellationToken.none(),
                        ToolUpdateSink.noop())
                .toCompletableFuture()
                .get();
        assertFalse(listRes.isError());
        assertTrue(listRes.text().contains("truncated after scanning 3 entries"));
        io.github.kongweiguang.ja.ai.json.JsonObject details =
                (io.github.kongweiguang.ja.ai.json.JsonObject) listRes.details();
        assertEquals(Boolean.TRUE, details.getBoolean("truncated"));
        assertEquals(3, details.getInt("scannedEntries"));
    }

    private static Map<String, AgentTool> indexByName(WorkspaceExtension extension) {
        return extension.snapshot().tools().stream()
                .collect(Collectors.toMap(tool -> tool.definition().name(), Function.identity()));
    }

    private static void assertReadFlags(ToolFlags flags) {
        assertTrue(flags.readOnly());
        assertTrue(flags.concurrencySafe());
        assertFalse(flags.requiresApproval());
        assertEquals(ReplayPolicy.SAFE, flags.replayPolicy());
    }

    private static void assertWriteFlags(ToolFlags flags) {
        assertFalse(flags.readOnly());
        assertFalse(flags.concurrencySafe());
        assertTrue(flags.requiresApproval());
        assertEquals(ReplayPolicy.NEVER, flags.replayPolicy());
    }

    private static ToolCallContext context() {
        SessionKey sessionKey = new SessionKey("tenant-x", "user-x", "session-x");
        return new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "run-x"),
                "call-x",
                "exec-x",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
    }
}
