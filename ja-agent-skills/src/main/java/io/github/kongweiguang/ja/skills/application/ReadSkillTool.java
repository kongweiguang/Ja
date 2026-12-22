/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.application;

import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.domain.SkillSourceException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only agent tool which loads one complete skill body and returns correctable failures to the model.
 *
 * @author kongweiguang
 */
final class ReadSkillTool implements AgentTool {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReadSkillTool.class);

    private final SkillCatalog catalog;
    private final SkillCatalog.Snapshot catalogSnapshot;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /**
     * Captures the catalog, its point-in-time snapshot, and immutable model contract shared by
     * all concurrent calls so an in-flight turn stays aligned with the prompt snapshot it saw.
     */
    ReadSkillTool(SkillCatalog catalog, SkillCatalog.Snapshot catalogSnapshot) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.catalogSnapshot = Objects.requireNonNull(catalogSnapshot, "catalogSnapshot");
        definition = new ToolDefinition(
                SkillsExtension.READ_SKILL_TOOL_NAME,
                "Read the complete Markdown guide for an available skill by its exact name.",
                schema());
        flags = ToolFlags.builder()
                .readOnly(true)
                .concurrencySafe(true)
                .prunable(false)
                .build();
    }

    /** Returns the model-facing tool name, description, and strict name schema. */
    @Override
    public ToolDefinition definition() {
        return definition;
    }

    /** Returns read-only and concurrency-safe capabilities while preserving full bodies from pruning. */
    @Override
    public ToolFlags flags() {
        return flags;
    }

    /**
     * Returns a body on success or a model-correctable error with available names on failure.
     *
     * <p>Honors cancellation carried on both the 1.0 {@link ToolCallContext} and the method
     * parameter so cancellation always surfaces as an exceptional failed stage rather than being
     * disguised as an ordinary tool error.
     */
    @Override
    public CompletionStage<ToolResult> execute(
            ToolCallContext context,
            JsonObject arguments,
            CancellationToken cancellation,
            ToolUpdateSink updates) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(arguments, "arguments");
        CancellationToken paramCancellation =
                cancellation == null ? CancellationToken.none() : cancellation;
        try {
            throwIfCancelled(context.cancellation(), paramCancellation);
            String name = SkillDescriptor.requireValidName(arguments.getString("name"));
            Optional<SkillDocument> document = catalog.read(catalogSnapshot, name);
            throwIfCancelled(context.cancellation(), paramCancellation);
            if (document.isEmpty()) {
                return CompletableFuture.completedFuture(ToolResult.error(notFoundMessage(name)));
            }
            if (document.get().descriptor().disableModelInvocation()) {
                return CompletableFuture.completedFuture(ToolResult.error(disabledMessage(name)));
            }
            return CompletableFuture.completedFuture(ToolResult.text(document.get().body()));
        } catch (RuntimeException error) {
            if (context.cancellation().isCancelled() || paramCancellation.isCancelled()) {
                return CompletableFuture.failedFuture(error);
            }
            if (error instanceof SkillSourceException) {
                LOGGER.warn("Failed to read skill through read_skill", error);
            }
            return CompletableFuture.completedFuture(ToolResult.error(
                    "read_skill could not complete: " + safeMessage(error) + ". " + availableSkillsMessage()));
        }
    }

    /** Builds a strict object schema so invalid calls can be corrected before source access. */
    private static JsonObject schema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.builder()
                        .put("name", JsonObject.builder()
                                .put("type", "string")
                                .put("minLength", 1)
                                .put("maxLength", SkillDescriptor.MAX_NAME_LENGTH)
                                .put("pattern", "^[a-z0-9]+(?:-[a-z0-9]+)*$")
                                .put("description", "Exact ASCII lowercase kebab-case skill name")
                                .build())
                        .build())
                .put("required", JsonArray.of(JsonValue.of("name")))
                .put("additionalProperties", false)
                .build();
    }

    /** Creates an unknown-name error which explicitly suggests valid retries. */
    private String notFoundMessage(String name) {
        return "Skill '" + name + "' was not found. " + availableSkillsMessage()
                + " Retry read_skill with one of these exact names.";
    }

    /** Creates an explicit policy error for skills reserved for non-model invocation. */
    private String disabledMessage(String name) {
        return "Skill '" + name + "' is disabled for model invocation. " + availableSkillsMessage();
    }

    /** Throws cancellation from either the call context or the explicit execute parameter. */
    private static void throwIfCancelled(
            CancellationToken contextCancellation, CancellationToken parameterCancellation) {
        contextCancellation.throwIfCancelled();
        parameterCancellation.throwIfCancelled();
    }

    /** Returns names visible in this tool's captured snapshot or an explicit empty marker. */
    private String availableSkillsMessage() {
        String names = catalog.visibleForModel(catalogSnapshot).stream()
                .map(SkillDescriptor::name)
                .collect(Collectors.joining(", "));
        return names.isEmpty() ? "Available skills: <none>." : "Available skills: " + names + ".";
    }

    /** Returns a concise non-null error detail without exposing a stack trace to the model. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
