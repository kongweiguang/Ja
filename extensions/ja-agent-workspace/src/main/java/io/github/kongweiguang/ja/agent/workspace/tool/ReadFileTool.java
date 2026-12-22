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
 * Read-only, concurrency-safe tool reading a UTF-8 file from the workspace.
 *
 * @author kongweiguang
 */
public final class ReadFileTool implements AgentTool {
    public static final String TOOL_NAME = "read_file";
    private static final Set<String> ALLOWED_KEYS = Set.of("path");

    private final WorkspaceProvider provider;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /** Creates a {@code read_file} tool backed by {@code provider}. */
    public ReadFileTool(WorkspaceProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.definition = new ToolDefinition(
                TOOL_NAME,
                "Read the UTF-8 contents of a file inside the workspace.",
                schema());
        this.flags = ToolFlags.builder()
                .readOnly(true)
                .concurrencySafe(true)
                .prunable(false)
                .requiresApproval(false)
                .replayPolicy(ReplayPolicy.SAFE)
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
            FileContent content = workspace.files().read(path, combined);
            JsonObject details = JsonObject.builder()
                    .put("path", path)
                    .put("mimeType", content.mimeType())
                    .put("sizeBytes", content.sizeBytes())
                    .build();
            return ToolResult.of(List.of(TextContent.of(content.asUtf8String())), details, false);
        });
    }

    private static JsonObject schema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("path", JsonObject.builder()
                                .put("type", "string")
                                .put("minLength", 1)
                                .put("description", "Logical workspace path of the file to read")
                                .build())
                        .build())
                .put("required", JsonArray.of(JsonValue.of("path")))
                .put("additionalProperties", false)
                .build();
    }
}
