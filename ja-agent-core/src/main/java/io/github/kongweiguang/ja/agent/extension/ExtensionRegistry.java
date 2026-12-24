/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.extension;

import io.github.kongweiguang.ja.agent.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.profile.RuntimeDescription;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe registry of {@link AgentExtension} instances publishing atomic, versioned catalog
 * snapshots so dynamic refreshes take effect on new turns without disturbing in-flight executions.
 *
 * <p>Mutations ({@link #register}, {@link #refresh}, {@link #refreshAll}, {@link #closeOwned}) are
 * serialized under an internal monitor and validate collisions before swapping the published
 * {@link CatalogView}. Read paths stay lock-free against the atomic view reference and sort merged
 * extension tools deterministically to preserve prompt-cache prefix stability.
 *
 * @author kongweiguang
 */
public final class ExtensionRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger(ExtensionRegistry.class);
    private static final Comparator<AgentTool> TOOL_ORDER =
            Comparator.comparing(tool -> tool.definition().name());
    private static final Comparator<PromptSection> PROMPT_SECTION_ORDER =
            Comparator.comparingInt(PromptSection::order).thenComparing(PromptSection::name);
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final Object lock = new Object();
    private final Map<String, RegisteredExtension> extensions = new LinkedHashMap<>();
    private final Map<String, AutoCloseable> snapshotRegistrations = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, ExtensionSnapshot> latestSnapshots =
            new ConcurrentHashMap<>();
    private final AtomicReference<CatalogView> catalogView =
            new AtomicReference<>(CatalogView.empty());
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Creates an empty extension registry. */
    public ExtensionRegistry() {
    }

    /**
     * Registers an extension using its initial {@link ExtensionSnapshot} and atomically republishes
     * the merged catalog view.
     *
     * @param extension extension to register; duplicate or blank snapshot ids are rejected
     * @throws JaException when the registry is closed, the id collides, or contributed tools conflict
     */
    public void register(AgentExtension extension) {
        Objects.requireNonNull(extension, "extension");
        synchronized (lock) {
            String extensionId = null;
            try {
                ensureOpen();
                ExtensionSnapshot snapshot = requireValidSnapshot(extension, null);
                extensionId = snapshot.extensionId();
                if (extensions.containsKey(extensionId)) {
                    throw JaException.invalidArgument("Duplicate extension id: " + extensionId);
                }
                RegisteredExtension entry = new RegisteredExtension(extension, snapshot);
                Map<String, RegisteredExtension> candidate = new LinkedHashMap<>(extensions);
                candidate.put(extensionId, entry);
                CatalogView nextView = buildCatalogView(candidate);
                String registeredId = extensionId;
                AutoCloseable registration = extension.onSnapshotChanged(
                        () -> onExtensionSnapshotChanged(registeredId));
                extensions.put(extensionId, entry);
                if (registration != null) {
                    snapshotRegistrations.put(extensionId, registration);
                }
                latestSnapshots.put(extensionId, snapshot);
                catalogView.set(nextView);
            } catch (Throwable error) {
                if (!isAlreadyRegistered(extension)) {
                    closeOwnedExtensionOnFailure(extension, extensionId, error);
                }
                throw error;
            }
        }
    }

    /**
     * Pulls a fresh snapshot from one registered extension and atomically swaps the published view.
     *
     * <p>If snapshot retrieval or collision validation fails, the previous immutable view remains
     * active so concurrent turns never observe a partially updated catalog.
     *
     * @param extensionId stable extension identifier
     * @throws JaException when the registry is closed, the id is unknown, or the new snapshot is invalid
     */
    public void refresh(String extensionId) {
        requireNonBlank(extensionId, "extensionId");
        synchronized (lock) {
            ensureOpen();
            RegisteredExtension entry = extensions.get(extensionId);
            if (entry == null) {
                throw JaException.invalidArgument("Unknown extension: " + extensionId);
            }
            refreshLocked(extensionId, entry);
        }
    }

    /** Replaces one extension's snapshot atomically under {@code lock}. */
    private void refreshLocked(String extensionId, RegisteredExtension entry) {
        ExtensionSnapshot refreshed = requireValidSnapshot(entry.extension(), extensionId);
        Map<String, RegisteredExtension> candidate = new LinkedHashMap<>(extensions);
        RegisteredExtension updated = new RegisteredExtension(entry.extension(), refreshed);
        candidate.put(extensionId, updated);
        CatalogView nextView = buildCatalogView(candidate);
        extensions.put(extensionId, updated);
        latestSnapshots.put(extensionId, refreshed);
        catalogView.set(nextView);
    }

    /**
     * Handles push notifications from dynamic extensions so subsequent turns observe refreshed
     * catalogs while in-flight turns keep their frozen {@link CatalogView}.
     */
    private void onExtensionSnapshotChanged(String extensionId) {
        synchronized (lock) {
            if (closed.get()) {
                return;
            }
            RegisteredExtension entry = extensions.get(extensionId);
            if (entry == null) {
                return;
            }
            try {
                refreshLocked(extensionId, entry);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to refresh extension {} after snapshot change: {}",
                        extensionId,
                        safeMessage(error));
            }
        }
    }

    /**
     * Pulls fresh snapshots from all registered extensions and publishes a single atomic view swap
     * so readers never observe a half-refreshed multi-extension state.
     *
     * @throws JaException when the registry is closed or any refreshed snapshot fails validation
     */
    public void refreshAll() {
        synchronized (lock) {
            ensureOpen();
            if (extensions.isEmpty()) {
                return;
            }
            Map<String, RegisteredExtension> candidate = new LinkedHashMap<>(extensions.size());
            for (Map.Entry<String, RegisteredExtension> item : extensions.entrySet()) {
                String id = item.getKey();
                AgentExtension extension = item.getValue().extension();
                ExtensionSnapshot refreshed = requireValidSnapshot(extension, id);
                candidate.put(id, new RegisteredExtension(extension, refreshed));
            }
            CatalogView nextView = buildCatalogView(candidate);
            extensions.clear();
            extensions.putAll(candidate);
            for (Map.Entry<String, RegisteredExtension> item : candidate.entrySet()) {
                latestSnapshots.put(item.getKey(), item.getValue().snapshot());
            }
            catalogView.set(nextView);
        }
    }

    /** Returns the current immutable catalog view captured lock-free for one turn. */
    public CatalogView currentView() {
        return catalogView.get();
    }

    /** Returns the latest published snapshot for {@code extensionId}, if registered. */
    public Optional<ExtensionSnapshot> findSnapshot(String extensionId) {
        if (extensionId == null || extensionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(latestSnapshots.get(extensionId));
    }

    /**
     * Merges immutable base tools with the latest atomic extension snapshot into a frozen catalog.
     *
     * <p>When no extensions contribute tools and {@code baseTools} is already frozen, the base
     * catalog is returned directly to avoid unnecessary per-turn copying.
     */
    public ToolCatalog currentToolCatalog(ToolCatalog baseTools) {
        return mergeToolCatalog(baseTools, catalogView.get());
    }

    /** Merges immutable base tools with an already-captured {@link CatalogView} for a single turn. */
    public ToolCatalog mergeToolCatalog(ToolCatalog baseTools, CatalogView view) {
        Objects.requireNonNull(baseTools, "baseTools");
        Objects.requireNonNull(view, "view");
        if (view.tools().isEmpty() && baseTools.isFrozen()) {
            return baseTools;
        }
        ToolCatalog merged = new ToolCatalog();
        for (AgentTool tool : baseTools.tools()) {
            rejectReservedToolName(tool.definition().name());
            merged.register(tool);
        }
        for (AgentTool tool : view.tools()) {
            rejectReservedToolName(tool.definition().name());
            merged.register(tool);
        }
        return merged.freeze();
    }

    /**
     * Merges base prompt sections with the latest atomic extension prompt sections, rejecting
     * duplicate names and sorting deterministically by {@code (order, name)}.
     */
    public List<PromptSection> currentPromptSections(List<PromptSection> baseSections) {
        return mergePromptSections(baseSections, catalogView.get());
    }

    /** Merges base prompt sections with an already-captured {@link CatalogView} for a single turn. */
    public List<PromptSection> mergePromptSections(List<PromptSection> baseSections, CatalogView view) {
        Objects.requireNonNull(baseSections, "baseSections");
        Objects.requireNonNull(view, "view");
        if (view.promptSections().isEmpty()) {
            return sortUniquePromptSections(baseSections);
        }
        List<PromptSection> merged =
                new ArrayList<>(baseSections.size() + view.promptSections().size());
        merged.addAll(baseSections);
        merged.addAll(view.promptSections());
        return sortUniquePromptSections(merged);
    }

    /**
     * Merges base dynamic context contributors with those published by the latest extension
     * snapshot so tenant-scoped extensions stay synchronized with refreshes.
     */
    public List<ContextContributor> currentContextContributors(List<ContextContributor> baseContributors) {
        return mergeContextContributors(baseContributors, catalogView.get());
    }

    /** Merges base context contributors with an already-captured {@link CatalogView} for a single turn. */
    public List<ContextContributor> mergeContextContributors(
            List<ContextContributor> baseContributors, CatalogView view) {
        Objects.requireNonNull(baseContributors, "baseContributors");
        Objects.requireNonNull(view, "view");
        if (view.contextContributors().isEmpty()) {
            return List.copyOf(baseContributors);
        }
        List<ContextContributor> merged =
                new ArrayList<>(baseContributors.size() + view.contextContributors().size());
        merged.addAll(baseContributors);
        merged.addAll(view.contextContributors());
        return List.copyOf(merged);
    }

    /** Returns an immutable point-in-time list of registered extensions in registration order. */
    public List<AgentExtension> extensions() {
        synchronized (lock) {
            List<AgentExtension> result = new ArrayList<>(extensions.size());
            for (RegisteredExtension entry : extensions.values()) {
                result.add(entry.extension());
            }
            return List.copyOf(result);
        }
    }

    /** Returns redacted read-only summaries describing each registered extension and version. */
    public List<RuntimeDescription.ExtensionSummary> summaries() {
        CatalogView view = catalogView.get();
        boolean active = !closed.get();
        List<RegisteredExtension> snapshotEntries;
        synchronized (lock) {
            snapshotEntries = List.copyOf(extensions.values());
        }
        List<RuntimeDescription.ExtensionSummary> result =
                new ArrayList<>(snapshotEntries.size());
        for (RegisteredExtension entry : snapshotEntries) {
            String id = entry.snapshot().extensionId();
            ExtensionSnapshot current = view.snapshots().getOrDefault(id, entry.snapshot());
            String kind = extensionKind(entry.extension());
            result.add(new RuntimeDescription.ExtensionSummary(
                    id,
                    kind,
                    Long.toString(current.version()),
                    entry.extension().ownership().name(),
                    active));
        }
        return List.copyOf(result);
    }

    /**
     * Closes only extensions declaring {@link ResourceOwnership#OWNED}, isolating close failures
     * so every remaining owned extension still releases its resources.
     *
     * <p>Host-managed {@link ResourceOwnership#BORROWED} extensions are intentionally left open.
     */
    public void closeOwned() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<RegisteredExtension> toClose;
        List<AutoCloseable> registrationsToClose;
        synchronized (lock) {
            toClose = List.copyOf(extensions.values());
            registrationsToClose = List.copyOf(snapshotRegistrations.values());
            snapshotRegistrations.clear();
        }
        for (AutoCloseable registration : registrationsToClose) {
            try {
                registration.close();
            } catch (Exception error) {
                LOGGER.warn("Failed to close extension snapshot listener: {}", safeMessage(error));
            }
        }
        for (RegisteredExtension entry : toClose) {
            AgentExtension extension = entry.extension();
            if (extension.ownership() != ResourceOwnership.OWNED) {
                continue;
            }
            try {
                extension.close();
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to close owned extension {}: {}",
                        entry.snapshot().extensionId(),
                        safeMessage(error));
            }
        }
    }

    /** Builds a validated, deterministically sorted immutable catalog view from registry state. */
    private static CatalogView buildCatalogView(Map<String, RegisteredExtension> entries) {
        List<AgentTool> tools = new ArrayList<>();
        Set<String> toolNames = new HashSet<>();
        List<PromptSection> promptSections = new ArrayList<>();
        List<ContextContributor> contributors = new ArrayList<>();
        Map<String, ExtensionSnapshot> snapshots = new LinkedHashMap<>(entries.size());
        for (RegisteredExtension entry : entries.values()) {
            ExtensionSnapshot snapshot = entry.snapshot();
            snapshots.put(snapshot.extensionId(), snapshot);
            for (AgentTool tool : snapshot.tools()) {
                String name = tool.definition().name();
                rejectReservedToolName(name);
                if (!toolNames.add(name)) {
                    throw JaException.invalidArgument(
                            "Duplicate extension tool name: " + name
                                    + " (extension " + snapshot.extensionId() + ")");
                }
                tools.add(tool);
            }
            promptSections.addAll(snapshot.promptSections());
            contributors.addAll(snapshot.contextContributors());
        }
        tools.sort(TOOL_ORDER);
        List<PromptSection> sortedSections = sortUniquePromptSections(promptSections);
        return new CatalogView(tools, sortedSections, contributors, snapshots);
    }

    /** Fetches and validates one extension snapshot against an optional expected identifier. */
    private static ExtensionSnapshot requireValidSnapshot(
            AgentExtension extension, String expectedId) {
        ExtensionSnapshot snapshot = extension.snapshot();
        if (snapshot == null) {
            throw JaException.invalidArgument(
                    "Extension snapshot cannot be null: " + extension.name());
        }
        if (expectedId != null && !expectedId.equals(snapshot.extensionId())) {
            throw JaException.invalidArgument(
                    "Extension snapshot id changed from '" + expectedId
                            + "' to '" + snapshot.extensionId() + "'");
        }
        return snapshot;
    }

    /** Validates unique section names and stably sorts sections by {@code (order, name)}. */
    private static List<PromptSection> sortUniquePromptSections(List<PromptSection> sections) {
        if (sections.isEmpty()) {
            return List.of();
        }
        List<PromptSection> sorted = new ArrayList<>(sections.size());
        Set<String> seen = new HashSet<>(sections.size());
        for (PromptSection section : sections) {
            Objects.requireNonNull(section, "promptSection");
            if (!seen.add(section.name())) {
                throw JaException.invalidArgument("Duplicate prompt section: " + section.name());
            }
            sorted.add(section);
        }
        sorted.sort(PROMPT_SECTION_ORDER);
        return List.copyOf(sorted);
    }

    /** Rejects extension tools colliding with the reserved synthetic structured-output tool. */
    private static void rejectReservedToolName(String name) {
        if (ToolFallbackStrategy.isSyntheticTool(name)) {
            throw JaException.invalidArgument(
                    "Tool name '" + name + "' is reserved for structured-output submission");
        }
    }

    /** Returns a non-blank extension kind label suitable for redacted diagnostics. */
    private static String extensionKind(AgentExtension extension) {
        String name = extension.name();
        return name == null || name.isBlank() ? "extension" : name;
    }

    /** Returns whether the exact extension instance is already owned by this registry. */
    private boolean isAlreadyRegistered(AgentExtension candidate) {
        for (RegisteredExtension entry : extensions.values()) {
            if (entry.extension() == candidate) {
                return true;
            }
        }
        return false;
    }

    /**
     * Closes an {@link ResourceOwnership#OWNED} extension that failed before insertion into the
     * registry so constructor rollback cleans it up exactly once.
     */
    private static void closeOwnedExtensionOnFailure(
            AgentExtension extension, String extensionId, Throwable failure) {
        if (extension.ownership() != ResourceOwnership.OWNED) {
            return;
        }
        try {
            extension.close();
        } catch (Throwable closeError) {
            failure.addSuppressed(closeError);
            LOGGER.warn(
                    "Failed to close owned extension {} after registration failure: {}",
                    extensionId != null ? extensionId : extension.getClass().getSimpleName(),
                    safeMessage(closeError));
        }
    }

    /** Rejects mutations after {@link #closeOwned()} has released owned extensions. */
    private void ensureOpen() {
        if (closed.get()) {
            throw JaException.invalidArgument("Extension registry is closed");
        }
    }

    /** Rejects null or blank identifiers cleanly. */
    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw JaException.invalidArgument(field + " cannot be blank");
        }
    }

    /** Sanitizes throwable diagnostics before writing warnings. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }

    /**
     * Immutable atomic view of all registered extension snapshots, tools, and prompt sections.
     *
     * @author kongweiguang
     * @param tools deterministically sorted extension tools across all registered extensions
     * @param promptSections deterministically sorted unique prompt sections
     * @param snapshots immutable map of extension id to snapshot version captured with this view
     */
    public record CatalogView(
            List<AgentTool> tools,
            List<PromptSection> promptSections,
            List<ContextContributor> contextContributors,
            Map<String, ExtensionSnapshot> snapshots) {
        private static final CatalogView EMPTY =
                new CatalogView(List.of(), List.of(), List.of(), Map.of());

        /** Copies all collections defensively so published views cannot be mutated externally. */
        public CatalogView {
            tools = tools == null ? List.of() : List.copyOf(tools);
            promptSections = promptSections == null ? List.of() : List.copyOf(promptSections);
            contextContributors = contextContributors == null ? List.of() : List.copyOf(contextContributors);
            snapshots = snapshots == null ? Map.of() : Map.copyOf(snapshots);
        }

        /** Returns the shared empty catalog view. */
        public static CatalogView empty() {
            return EMPTY;
        }
    }

    /** Pairs one registered extension instance with its currently published snapshot. */
    private record RegisteredExtension(AgentExtension extension, ExtensionSnapshot snapshot) {
    }
}
