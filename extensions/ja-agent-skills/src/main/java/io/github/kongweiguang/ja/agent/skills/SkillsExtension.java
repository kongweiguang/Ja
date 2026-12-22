/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills;

import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridges the skill catalog into Ja 1.0 as an atomic, versioned {@link ExtensionSnapshot} pairing
 * the deterministic directory prompt with one on-demand {@code read_skill} tool.
 *
 * <p>Each {@link #reload()} reloads the underlying {@link SkillCatalog}, captures a fresh
 * point-in-time binding snapshot, increments the snapshot version monotonically, and swaps the
 * {@link AtomicReference}. In-flight turns continue observing the immutable snapshot they captured
 * until {@code ExtensionRegistry.refresh(...)} publishes the newer version.
 *
 * @author kongweiguang
 */
public final class SkillsExtension implements AgentExtension {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillsExtension.class);
    public static final String SECTION_NAME = "ja.skills";
    public static final String READ_SKILL_TOOL_NAME = "read_skill";
    public static final int PROMPT_ORDER = 100;
    /** Maximum rendered length of the {@code <available_skills>} directory prompt in characters. */
    static final int MAX_DIRECTORY_CHARS = 16_384;

    private static final String DIRECTORY_HEADER =
            "The following skills provide specialized instructions for specific tasks.\n"
                    + "Use read_skill with a skill name to load its complete guide only when the task matches.\n\n"
                    + "<available_skills>\n";
    private static final String DIRECTORY_FOOTER = "</available_skills>";

    private final SkillCatalog catalog;
    private final SkillCatalogResolver resolver;
    private final ResourceOwnership ownership;
    private final Object reloadLock = new Object();
    private final AtomicReference<ExtensionSnapshot> snapshotRef;
    private final CopyOnWriteArrayList<ListenerRegistration> snapshotListeners =
            new CopyOnWriteArrayList<>();

    /**
     * Creates a {@link ResourceOwnership#BORROWED} extension over an externally managed catalog.
     */
    public SkillsExtension(SkillCatalog catalog) {
        this(catalog, ResourceOwnership.BORROWED);
    }

    /**
     * Creates an extension over an existing reloadable catalog with explicit resource ownership.
     *
     * <p>The initial immutable snapshot starts at version {@code 0} and binds both the directory
     * prompt section and the {@code read_skill} tool to the same catalog view.
     */
    public SkillsExtension(SkillCatalog catalog, ResourceOwnership ownership) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.resolver = null;
        this.ownership = Objects.requireNonNull(ownership, "ownership");
        this.snapshotRef = new AtomicReference<>(buildSnapshot(0L, catalog.currentSnapshot()));
    }

    /**
     * Creates a {@link ResourceOwnership#OWNED} extension and catalog directly from source
     * strategies.
     */
    public SkillsExtension(SkillSource... sources) {
        this(new SkillCatalog(sources), ResourceOwnership.OWNED);
    }

    /**
     * Creates an extension and catalog from source strategies with explicit resource ownership.
     */
    public SkillsExtension(ResourceOwnership ownership, SkillSource... sources) {
        this(new SkillCatalog(sources), ownership);
    }

    /** Internal constructor for multi-tenant extensions driven by a {@link SkillCatalogResolver}. */
    private SkillsExtension(SkillCatalogResolver resolver, ResourceOwnership ownership) {
        this.catalog = null;
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.ownership = Objects.requireNonNull(ownership, "ownership");
        this.snapshotRef = new AtomicReference<>(buildScopedSnapshot(0L));
    }

    /**
     * Creates a tenant-scoped extension with {@link ResourceOwnership#BORROWED} ownership.
     *
     * <p>No skills are placed in the global stable system prompt. Instead, a dynamic
     * {@link ContextContributor} injects each session's visible directory per turn and
     * {@code read_skill} resolves the same tenant catalog on every invocation.
     */
    public static SkillsExtension scoped(SkillCatalogResolver resolver) {
        return scoped(resolver, ResourceOwnership.BORROWED);
    }

    /**
     * Creates a tenant-scoped extension with explicit resource ownership semantics.
     *
     * @param resolver non-null resolver returning a non-null catalog per session
     * @param ownership lifecycle ownership for runtime shutdown
     */
    public static SkillsExtension scoped(
            SkillCatalogResolver resolver, ResourceOwnership ownership) {
        return new SkillsExtension(resolver, ownership);
    }

    /** Returns the stable extension name. */
    @Override
    public String name() {
        return SECTION_NAME;
    }

    /** Returns the configured lifecycle ownership semantics for runtime shutdown. */
    @Override
    public ResourceOwnership ownership() {
        return ownership;
    }

    /** Returns the current immutable versioned snapshot lock-free. */
    @Override
    public ExtensionSnapshot snapshot() {
        return snapshotRef.get();
    }

    /**
     * Registers a listener invoked after {@link #reload()} publishes a newer snapshot.
     *
     * <p>Each call wraps the callback in a distinct identity holder so registering the same
     * {@link Runnable} twice and closing one handle removes only that registration.
     *
     * @param listener non-null callback triggered on snapshot changes
     * @return close handle that unregisters this listener safely
     */
    @Override
    public AutoCloseable onSnapshotChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        ListenerRegistration registration = new ListenerRegistration(listener);
        snapshotListeners.add(registration);
        return () -> snapshotListeners.remove(registration);
    }

    /**
     * Releases retained snapshot listener references so closed extensions cannot keep registries
     * or callbacks alive after shutdown.
     */
    @Override
    public void close() {
        snapshotListeners.clear();
    }

    /**
     * Reloads the underlying catalog in single-tenant mode or monotonically advances the snapshot
     * version in scoped mode while retaining the resolver (each tenant catalog refreshes on its
     * own schedule).
     *
     * <p>Serialization via {@code reloadLock} guarantees monotonic version bumps and prevents an
     * older concurrent reload from overwriting a newer catalog view. Registered snapshot listeners
     * are notified outside {@code reloadLock} with per-listener exception isolation so callbacks
     * can safely inspect {@link #snapshot()} or trigger downstream refreshes without deadlocking.
     *
     * @return the newly published immutable snapshot
     */
    public ExtensionSnapshot reload() {
        ExtensionSnapshot next;
        synchronized (reloadLock) {
            long nextVersion = snapshotRef.get().version() + 1L;
            next = resolver != null
                    ? buildScopedSnapshot(nextVersion)
                    : buildSnapshot(nextVersion, catalog.reloadAndSnapshot());
            snapshotRef.set(next);
        }
        notifySnapshotChanged();
        return next;
    }

    /** Notifies all registered snapshot listeners without letting one failure block the rest. */
    private void notifySnapshotChanged() {
        for (ListenerRegistration registration : snapshotListeners) {
            try {
                registration.listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("Snapshot change listener failed for extension {}", SECTION_NAME, error);
            }
        }
    }

    /** Resolves a tenant catalog and fails closed if the resolver returns {@code null}. */
    static SkillCatalog requireCatalog(SkillCatalogResolver resolver, SessionKey sessionKey) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        SkillCatalog resolved = resolver.resolve(sessionKey);
        if (resolved == null) {
            throw new SkillSourceException(
                    "SkillCatalogResolver returned null for tenant '" + sessionKey.tenantId() + "'");
        }
        return resolved;
    }

    /** Builds one self-consistent snapshot pairing the directory prompt and {@code read_skill}. */
    private ExtensionSnapshot buildSnapshot(long version, SkillCatalog.Snapshot catalogSnapshot) {
        AgentTool readSkillTool = new ReadSkillTool(catalog, catalogSnapshot);
        List<PromptSection> promptSections = buildPromptSections(catalogSnapshot);
        return new ExtensionSnapshot(SECTION_NAME, version, List.of(readSkillTool), promptSections);
    }

    /**
     * Builds a scoped snapshot keeping global prompt sections empty so no tenant's skills can ever
     * leak into another tenant's cached system prompt prefix.
     */
    private ExtensionSnapshot buildScopedSnapshot(long version) {
        AgentTool readSkillTool = new ReadSkillTool(resolver);
        ContextContributor contributor = (turnContext, cancellation) -> {
            try {
                Objects.requireNonNull(turnContext, "turnContext");
                if (cancellation != null) {
                    cancellation.throwIfCancelled();
                }
                SkillCatalog tenantCatalog = requireCatalog(resolver, turnContext.sessionKey());
                SkillCatalog.Snapshot tenantSnapshot = tenantCatalog.currentSnapshot();
                List<SkillDescriptor> visible = tenantCatalog.visibleForModel(tenantSnapshot);
                if (visible.isEmpty()) {
                    return CompletableFuture.completedFuture(List.of());
                }
                String content = renderDirectoryPrompt(visible);
                // Double the capped character count (clamped to int) so aggressive token estimators
                // never truncate the closed <available_skills> XML wrapper mid-tag.
                int maxTokens = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, content.length() * 2L));
                return CompletableFuture.completedFuture(List.of(new ContextContribution(
                        SECTION_NAME,
                        content,
                        PROMPT_ORDER,
                        maxTokens,
                        turnContext.sessionKey().tenantId())));
            } catch (RuntimeException error) {
                return CompletableFuture.failedFuture(error);
            }
        };
        return new ExtensionSnapshot(
                SECTION_NAME,
                version,
                List.of(readSkillTool),
                List.of(),
                List.of(contributor));
    }

    /** Renders the static directory prompt section for single-tenant mode. */
    private List<PromptSection> buildPromptSections(SkillCatalog.Snapshot catalogSnapshot) {
        List<SkillDescriptor> visible = catalog.visibleForModel(catalogSnapshot);
        if (visible.isEmpty()) {
            return List.of();
        }
        return List.of(new PromptSection(SECTION_NAME, PROMPT_ORDER, renderDirectoryPrompt(visible)));
    }

    /**
     * Renders only visible names and descriptions in deterministic name order; complete Markdown
     * bodies stay behind {@code read_skill}.
     *
     * <p>XML escaping prevents description text from forging additional prompt elements, and
     * deterministic ordering preserves prompt-cache prefix stability.
     */
    static String renderDirectoryPrompt(List<SkillDescriptor> visible) {
        return renderDirectoryPrompt(visible, MAX_DIRECTORY_CHARS);
    }

    /**
     * Renders visible skill entries up to {@code maxChars}, truncating only on whole
     * {@code <skill>...</skill>} element boundaries so the closing wrapper is never severed.
     */
    static String renderDirectoryPrompt(List<SkillDescriptor> visible, int maxChars) {
        StringBuilder content = new StringBuilder(DIRECTORY_HEADER);
        int omitted = 0;
        for (int index = 0; index < visible.size(); index++) {
            String entry = renderSkillEntry(visible.get(index));
            if (content.length() + entry.length() + DIRECTORY_FOOTER.length() > maxChars) {
                omitted = visible.size() - index;
                break;
            }
            content.append(entry);
        }
        if (omitted > 0) {
            String comment = "  <!-- " + omitted + " additional skills omitted -->\n";
            if (content.length() + comment.length() + DIRECTORY_FOOTER.length() <= maxChars) {
                content.append(comment);
            }
        }
        content.append(DIRECTORY_FOOTER);
        return content.toString();
    }

    /** Renders a single escaped {@code <skill>} XML element with trailing newline. */
    private static String renderSkillEntry(SkillDescriptor descriptor) {
        return "  <skill>\n"
                + "    <name>" + escapeXml(descriptor.name()) + "</name>\n"
                + "    <description>" + escapeXml(descriptor.description()) + "</description>\n"
                + "  </skill>\n";
    }

    /** Escapes untrusted directory metadata before placing it in the XML-shaped prompt directory. */
    private static String escapeXml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    /**
     * Unique identity wrapper around a snapshot listener so duplicate registrations remain
     * independently removable on close.
     */
    private static final class ListenerRegistration {
        private final Runnable listener;

        private ListenerRegistration(Runnable listener) {
            this.listener = listener;
        }
    }
}
