/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.tool;

import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceProvider;
import io.github.kongweiguang.ja.agent.workspace.file.FileContent;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Approval-gated, non-replayable tool writing UTF-8 text atomically to a workspace file.
 *
 * @author kongweiguang
 */
public final class WriteFileTool implements AgentTool {
    public static final String TOOL_NAME = "write_file";
    private static final Set<String> ALLOWED_KEYS = Set.of("path", "content");

    private final WorkspaceProvider provider;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /** Creates a {@code write_file} tool backed by {@code provider}. */
    public WriteFileTool(WorkspaceProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.definition = new ToolDefinition(
                TOOL_NAME,
                "Write UTF-8 text content to a file inside the workspace, replacing any existing file.",
                schema());
        this.flags = ToolFlags.builder()
                .readOnly(false)
                .concurrencySafe(false)
                .prunable(true)
                .requiresApproval(true)
                .replayPolicy(ReplayPolicy.NEVER)
                .build();
    }

    @Override
    public ToolDefinition definition() {
        return definition;
    }

    @Override
    public ToolFlags flags() {
        return flags;
    }

    /** Identifies this tool as contributed by {@code ja.workspace} for policy and drift checks. */
    @Override
    public ToolOrigin origin() {
        return WorkspaceToolSupport.WORKSPACE_ORIGIN;
    }

    /** Binds static tool preflight fingerprints to the provider's mode and policy digest. */
    @Override
    public String environmentFingerprint() {
        return provider.policyFingerprint();
    }

    @Override
    public CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(arguments, "arguments");
        CancellationToken combined = WorkspaceToolSupport.effectiveToken(context.cancellation(), cancellation);
        return WorkspaceToolSupport.executeSync(TOOL_NAME, provider, context, cancellation, workspace -> {
            WorkspaceToolSupport.requireOnlyKeys(arguments, ALLOWED_KEYS);
            String path = WorkspaceToolSupport.requireString(arguments, "path");
            String text = WorkspaceToolSupport.requireStringAllowEmpty(arguments, "content");
            FileInfo info = workspace.files().write(path, FileContent.ofUtf8(text), combined);
            JsonObject details = JsonObject.builder()
                    .put("path", info.path())
                    .put("sizeBytes", info.sizeBytes())
                    .put("lastModified", info.lastModified().toString())
                    .build();
            String message = "Wrote " + info.sizeBytes() + " bytes to " + info.path();
            return ToolResult.of(List.of(TextContent.of(message)), details, false);
        });
    }

    private static JsonObject schema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("path", JsonObject.builder()
                                .put("type", "string")
                                .put("minLength", 1)
                                .put("description", "Logical workspace path of the file to write")
                                .build())
                        .put("content", JsonObject.builder()
                                .put("type", "string")
                                .put("description", "Complete UTF-8 text content to write")
                                .build())
                        .build())
                .put("required", JsonArray.of(JsonValue.of("path"), JsonValue.of("content")))
                .put("additionalProperties", false)
                .build();
    }
}
