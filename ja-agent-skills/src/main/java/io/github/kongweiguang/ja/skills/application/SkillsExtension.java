/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.application;

import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.domain.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillSource;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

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
    public static final String SECTION_NAME = "ja.skills";
    public static final String READ_SKILL_TOOL_NAME = "read_skill";
    public static final int PROMPT_ORDER = 100;

    private final SkillCatalog catalog;
    private final ResourceOwnership ownership;
    private final Object reloadLock = new Object();
    private final AtomicReference<ExtensionSnapshot> snapshotRef;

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
     * Reloads {@link SkillCatalog} and atomically swaps in a new immutable snapshot with a
     * strictly incremented version.
     *
     * <p>Serialization via {@code reloadLock} guarantees monotonic version bumps and prevents an
     * older concurrent reload from overwriting a newer catalog view.
     *
     * @return the newly published immutable snapshot
     */
    public ExtensionSnapshot reload() {
        synchronized (reloadLock) {
            SkillCatalog.Snapshot nextCatalog = catalog.reloadAndSnapshot();
            long nextVersion = snapshotRef.get().version() + 1L;
            ExtensionSnapshot next = buildSnapshot(nextVersion, nextCatalog);
            snapshotRef.set(next);
            return next;
        }
    }

    /** Builds one self-consistent snapshot pairing the directory prompt and {@code read_skill}. */
    private ExtensionSnapshot buildSnapshot(long version, SkillCatalog.Snapshot catalogSnapshot) {
        AgentTool readSkillTool = new ReadSkillTool(catalog, catalogSnapshot);
        List<PromptSection> promptSections = buildPromptSections(catalogSnapshot);
        return new ExtensionSnapshot(SECTION_NAME, version, List.of(readSkillTool), promptSections);
    }

    /**
     * Renders only visible names and descriptions in deterministic name order; complete Markdown
     * bodies stay behind {@code read_skill}.
     *
     * <p>XML escaping prevents description text from forging additional prompt elements, and
     * deterministic ordering preserves prompt-cache prefix stability.
     */
    private List<PromptSection> buildPromptSections(SkillCatalog.Snapshot catalogSnapshot) {
        List<SkillDescriptor> visible = catalog.visibleForModel(catalogSnapshot);
        if (visible.isEmpty()) {
            return List.of();
        }
        StringBuilder content = new StringBuilder()
                .append("The following skills provide specialized instructions for specific tasks.\n")
                .append("Use read_skill with a skill name to load its complete guide only when the task matches.\n\n")
                .append("<available_skills>\n");
        for (SkillDescriptor descriptor : visible) {
            content.append("  <skill>\n")
                    .append("    <name>").append(escapeXml(descriptor.name())).append("</name>\n")
                    .append("    <description>").append(escapeXml(descriptor.description()))
                    .append("</description>\n")
                    .append("  </skill>\n");
        }
        content.append("</available_skills>");
        return List.of(new PromptSection(SECTION_NAME, PROMPT_ORDER, content.toString()));
    }

    /** Escapes untrusted directory metadata before placing it in the XML-shaped prompt directory. */
    private static String escapeXml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
