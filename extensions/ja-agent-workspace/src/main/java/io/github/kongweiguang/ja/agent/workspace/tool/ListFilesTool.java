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
import io.github.kongweiguang.ja.agent.workspace.file.DirectoryListing;
import io.github.kongweiguang.ja.agent.workspace.file.FileInfo;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Read-only, concurrency-safe tool listing direct entries inside a workspace directory.
 *
 * @author kongweiguang
 */
public final class ListFilesTool implements AgentTool {
    public static final String TOOL_NAME = "list_files";
    private static final Set<String> ALLOWED_KEYS = Set.of("path");

    private final WorkspaceProvider provider;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /** Creates a {@code list_files} tool backed by {@code provider}. */
    public ListFilesTool(WorkspaceProvider provider) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.definition = new ToolDefinition(
                TOOL_NAME,
                "List files and directories directly inside a workspace directory path.",
                schema());
        this.flags = ToolFlags.builder()
                .readOnly(true)
                .concurrencySafe(true)
                .prunable(true)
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
            String path = arguments.getString("path");
            DirectoryListing listing = workspace.files().listWithMetadata(path == null ? "" : path, combined);
            return formatEntries(listing);
        });
    }

    private static ToolResult formatEntries(DirectoryListing listing) {
        List<FileInfo> entries = listing.entries();
        List<JsonValue> jsonEntries = new ArrayList<>(entries.size());
        StringBuilder text = new StringBuilder();
        if (entries.isEmpty()) {
            text.append("(empty directory)");
        } else {
            for (int i = 0; i < entries.size(); i++) {
                FileInfo entry = entries.get(i);
                if (i > 0) {
                    text.append('\n');
                }
                text.append(entry.directory() ? "[dir] " : "[file] ")
                        .append(entry.path());
                if (!entry.directory()) {
                    text.append(" (").append(entry.sizeBytes()).append(" bytes)");
                }
                jsonEntries.add(JsonObject.builder()
                        .put("path", entry.path())
                        .put("directory", entry.directory())
                        .put("sizeBytes", entry.sizeBytes())
                        .put("lastModified", entry.lastModified().toString())
                        .build());
            }
        }
        if (listing.truncated()) {
            text.append("\n(directory listing truncated after scanning ")
                    .append(listing.scannedEntries())
                    .append(" entries)");
        }
        JsonObject details = JsonObject.builder()
                .put("entries", JsonArray.of(jsonEntries))
                .put("count", entries.size())
                .put("scannedEntries", listing.scannedEntries())
                .put("truncated", listing.truncated())
                .build();
        return ToolResult.of(List.of(TextContent.of(text.toString())), details, false);
    }

    private static JsonObject schema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("path", JsonObject.builder()
                                .put("type", "string")
                                .put("description", "Logical workspace directory path; omit or pass empty string for root")
                                .build())
                        .build())
                .put("required", JsonArray.of())
                .put("additionalProperties", false)
                .build();
    }
}
