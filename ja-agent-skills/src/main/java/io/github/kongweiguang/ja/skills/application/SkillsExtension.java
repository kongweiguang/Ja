/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.application;

import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillSource;
import java.util.List;
import java.util.Objects;

/**
 * Bridges the skill catalog into Ja as a concise directory prompt and one on-demand reading tool.
 *
 * @author kongweiguang
 */
public final class SkillsExtension implements AgentExtension {
    public static final String SECTION_NAME = "ja.skills";
    public static final String READ_SKILL_TOOL_NAME = "read_skill";
    public static final int PROMPT_ORDER = 100;

    private final SkillCatalog catalog;
    private final AgentTool readSkillTool;

    /** Creates an extension over an existing reloadable catalog. */
    public SkillsExtension(SkillCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        readSkillTool = new ReadSkillTool(catalog);
    }

    /** Creates an extension and catalog directly from source strategies. */
    public SkillsExtension(SkillSource... sources) {
        this(new SkillCatalog(sources));
    }

    /** Returns the stable extension identity. */
    @Override
    public String id() {
        return SECTION_NAME;
    }

    /** Returns the single read-only, parallel-safe, non-prunable skill reader. */
    @Override
    public List<AgentTool> tools() {
        return List.of(readSkillTool);
    }

    /**
     * Renders only visible names and descriptions; complete Markdown bodies stay behind {@code read_skill}.
     *
     * <p>XML escaping prevents description text from forging additional prompt elements.
     */
    @Override
    public List<PromptSection> promptSections() {
        List<SkillDescriptor> visible = catalog.visibleForModel();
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
