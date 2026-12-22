/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills;

import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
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
    private static final ToolOrigin ORIGIN = ToolOrigin.extension(SkillsExtension.SECTION_NAME);

    private final SkillCatalog catalog;
    private final SkillCatalog.Snapshot catalogSnapshot;
    private final SkillCatalogResolver resolver;
    private final ToolDefinition definition;
    private final ToolFlags flags;

    /**
     * Captures the catalog, its point-in-time snapshot, and immutable model contract shared by
     * all concurrent calls so an in-flight turn stays aligned with the prompt snapshot it saw.
     */
    ReadSkillTool(SkillCatalog catalog, SkillCatalog.Snapshot catalogSnapshot) {
        this(
                Objects.requireNonNull(catalog, "catalog"),
                Objects.requireNonNull(catalogSnapshot, "catalogSnapshot"),
                null);
    }

    /**
     * Creates a tenant-scoped {@code read_skill} tool that resolves the calling session's catalog
     * on every invocation so prompts and tool reads cannot cross tenant boundaries.
     */
    ReadSkillTool(SkillCatalogResolver resolver) {
        this(null, null, Objects.requireNonNull(resolver, "resolver"));
    }

    /** Shared internal initializer so schema, flags, and error formatting stay single-sourced. */
    private ReadSkillTool(
            SkillCatalog catalog,
            SkillCatalog.Snapshot catalogSnapshot,
            SkillCatalogResolver resolver) {
        this.catalog = catalog;
        this.catalogSnapshot = catalogSnapshot;
        this.resolver = resolver;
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

    /** Identifies this tool as contributed by the skills extension rather than a local host tool. */
    @Override
    public ToolOrigin origin() {
        return ORIGIN;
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
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
        SkillCatalog targetCatalog;
        SkillCatalog.Snapshot targetSnapshot;
        try {
            if (resolver != null) {
                targetCatalog = SkillsExtension.requireCatalog(resolver, context.sessionKey());
                targetSnapshot = targetCatalog.currentSnapshot();
            } else {
                targetCatalog = catalog;
                targetSnapshot = catalogSnapshot;
            }
        } catch (RuntimeException error) {
            // Resolver failure is a tenant-isolation violation; fail closed without listing any catalog.
            if (!isCancelled(context.cancellation(), paramCancellation)) {
                LOGGER.warn("Failed to resolve skill catalog for read_skill", error);
            }
            return CompletableFuture.failedFuture(error);
        }
        try {
            throwIfCancelled(context.cancellation(), paramCancellation);
            String name = SkillDescriptor.requireValidName(arguments.getString("name"));
            Optional<SkillDocument> document = targetCatalog.read(targetSnapshot, name);
            throwIfCancelled(context.cancellation(), paramCancellation);
            if (document.isEmpty()) {
                return CompletableFuture.completedFuture(
                        ToolResult.error(notFoundMessage(name, targetCatalog, targetSnapshot)));
            }
            if (document.get().descriptor().disableModelInvocation()) {
                return CompletableFuture.completedFuture(
                        ToolResult.error(disabledMessage(name, targetCatalog, targetSnapshot)));
            }
            return CompletableFuture.completedFuture(ToolResult.text(document.get().body()));
        } catch (RuntimeException error) {
            if (isCancelled(context.cancellation(), paramCancellation)) {
                return CompletableFuture.failedFuture(error);
            }
            if (error instanceof SkillSourceException) {
                LOGGER.warn("Failed to read skill through read_skill", error);
            }
            return CompletableFuture.completedFuture(ToolResult.error(
                    "read_skill could not complete: " + safeMessage(error) + ". "
                            + availableSkillsMessage(targetCatalog, targetSnapshot)));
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

    /** Creates an unknown-name error which explicitly suggests valid retries within the target catalog. */
    private static String notFoundMessage(
            String name, SkillCatalog targetCatalog, SkillCatalog.Snapshot targetSnapshot) {
        return "Skill '" + name + "' was not found. " + availableSkillsMessage(targetCatalog, targetSnapshot)
                + " Retry read_skill with one of these exact names.";
    }

    /** Creates an explicit policy error for skills reserved for non-model invocation. */
    private static String disabledMessage(
            String name, SkillCatalog targetCatalog, SkillCatalog.Snapshot targetSnapshot) {
        return "Skill '" + name + "' is disabled for model invocation. "
                + availableSkillsMessage(targetCatalog, targetSnapshot);
    }

    /** Returns whether either cancellation token has been cancelled. */
    private static boolean isCancelled(
            CancellationToken contextCancellation, CancellationToken parameterCancellation) {
        return contextCancellation.isCancelled() || parameterCancellation.isCancelled();
    }

    /** Throws cancellation from either the call context or the explicit execute parameter. */
    private static void throwIfCancelled(
            CancellationToken contextCancellation, CancellationToken parameterCancellation) {
        contextCancellation.throwIfCancelled();
        parameterCancellation.throwIfCancelled();
    }

    /** Returns names visible in the resolved catalog snapshot or an explicit empty marker. */
    private static String availableSkillsMessage(
            SkillCatalog targetCatalog, SkillCatalog.Snapshot targetSnapshot) {
        String names = targetCatalog.visibleForModel(targetSnapshot).stream()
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
