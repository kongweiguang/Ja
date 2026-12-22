/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.application;

import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillDiagnostic;
import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.domain.SkillSource;
import io.github.kongweiguang.ja.skills.domain.SkillSourceException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Composes open skill sources into one immutable, name-sorted directory with atomic reload snapshots.
 *
 * @author kongweiguang
 */
public final class SkillCatalog {
    private static final Logger LOGGER = LoggerFactory.getLogger(SkillCatalog.class);

    private final List<SkillSource> sources;
    private volatile Snapshot snapshot;

    /** Creates and initially loads a catalog from varargs sources. */
    public SkillCatalog(SkillSource... sources) {
        this(Arrays.asList(Objects.requireNonNull(sources, "sources")));
    }

    /** Creates and initially loads a catalog from any source collection. */
    public SkillCatalog(Collection<? extends SkillSource> sources) {
        this.sources = List.copyOf(Objects.requireNonNull(sources, "sources"));
        reload();
    }

    /**
     * Rebuilds the directory in descending priority order while preserving registration order for ties.
     *
     * <p>High-priority descriptors win collisions. Every loser and every failing source produces a diagnostic,
     * and the previous complete snapshot remains available if composition itself fails unexpectedly.
     *
     * @return this catalog for fluent reload composition
     */
    public synchronized SkillCatalog reload() {
        List<SkillSource> ordered = new ArrayList<>(sources);
        ordered.sort(Comparator.comparingInt(SkillSource::priority).reversed());
        Map<String, Binding> bindings = new TreeMap<>();
        List<SkillDiagnostic> diagnostics = new ArrayList<>();
        for (SkillSource source : ordered) {
            mergeSource(source, bindings, diagnostics);
        }
        snapshot = new Snapshot(
                bindings,
                bindings.values().stream().map(Binding::descriptor).toList(),
                diagnostics);
        return this;
    }

    /** Returns the immutable name-sorted directory snapshot. */
    public List<SkillDescriptor> descriptors() {
        return snapshot.descriptors;
    }

    /** Returns only descriptors eligible for automatic model prompt injection. */
    public List<SkillDescriptor> visibleForModel() {
        return visibleForModel(snapshot);
    }

    /** Loads a complete document from the source which won the current directory snapshot. */
    public Optional<SkillDocument> read(String name) {
        return read(snapshot, name);
    }

    /**
     * Returns the current immutable directory snapshot so extensions pair prompts and tools
     * against one consistent catalog version.
     */
    Snapshot currentSnapshot() {
        return snapshot;
    }

    /** Reloads all sources and returns the newly installed snapshot under the catalog monitor. */
    synchronized Snapshot reloadAndSnapshot() {
        reload();
        return snapshot;
    }

    /** Filters a captured snapshot to descriptors eligible for automatic model prompt injection. */
    List<SkillDescriptor> visibleForModel(Snapshot target) {
        Objects.requireNonNull(target, "target");
        return target.descriptors.stream()
                .filter(descriptor -> !descriptor.disableModelInvocation())
                .toList();
    }

    /** Loads a complete document from the source which won inside one captured snapshot. */
    Optional<SkillDocument> read(Snapshot target, String name) {
        Objects.requireNonNull(target, "target");
        String validName = SkillDescriptor.requireValidName(name);
        Binding binding = target.bindings.get(validName);
        if (binding == null) {
            return Optional.empty();
        }
        try {
            Optional<SkillDocument> document = binding.source.load(validName);
            if (document == null) {
                throw new SkillSourceException("Skill source returned null for '" + validName + "'");
            }
            if (document.isPresent()
                    && !document.get().descriptor().name().equals(validName)) {
                throw new SkillSourceException(
                        "Skill source returned a different name for '" + validName + "': "
                                + document.get().descriptor().name());
            }
            return document;
        } catch (SkillSourceException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new SkillSourceException(
                    "Failed to read skill '" + validName + "' from " + binding.descriptor.location()
                            + ": " + safeMessage(error),
                    error);
        }
    }

    /** Returns immutable diagnostics from the latest completed reload. */
    public List<SkillDiagnostic> diagnostics() {
        return snapshot.diagnostics;
    }

    /** Merges one source while containing source failures and preserving diagnostics emitted before failure. */
    private void mergeSource(
            SkillSource source, Map<String, Binding> bindings, List<SkillDiagnostic> diagnostics) {
        String sourceId = "unknown";
        List<SkillDiagnostic> sourceDiagnostics = new ArrayList<>();
        try {
            sourceId = diagnosticSourceId(source.sourceId());
            List<SkillDescriptor> descriptors = source.list(sourceDiagnostics);
            if (descriptors == null) {
                throw new SkillSourceException("Skill source returned a null descriptor list");
            }
            for (SkillDescriptor descriptor : descriptors) {
                if (descriptor == null) {
                    diagnostics.add(SkillDiagnostic.error(
                            sourceId, sourceId, "Skill source returned a null descriptor"));
                    continue;
                }
                Binding existing = bindings.get(descriptor.name());
                if (existing == null) {
                    bindings.put(descriptor.name(), new Binding(descriptor, source));
                } else {
                    diagnostics.add(SkillDiagnostic.warn(
                            diagnosticSourceId(descriptor.sourceId()),
                            descriptor.location(),
                            "Skill name '" + descriptor.name() + "' collision: "
                                    + existing.descriptor.sourceId() + " at " + existing.descriptor.location()
                                    + " wins over " + descriptor.sourceId() + " at " + descriptor.location()
                                    + " by priority or registration order"));
                }
            }
        } catch (RuntimeException error) {
            LOGGER.warn("Skill source {} failed during discovery", sourceId, error);
            diagnostics.add(SkillDiagnostic.error(
                    sourceId, sourceId, "Skill source discovery failed: " + safeMessage(error)));
        } finally {
            diagnostics.addAll(sourceDiagnostics);
        }
    }

    /** Returns a non-blank source identity suitable for a diagnostic. */
    private static String diagnosticSourceId(String sourceId) {
        return sourceId == null || sourceId.isBlank() ? "unknown" : sourceId;
    }

    /** Returns a concise non-null error detail suitable for diagnostics and model correction. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
    }

    /** Immutable catalog snapshot with separate sorted descriptors and fast name bindings. */
    record Snapshot(
            Map<String, Binding> bindings,
            List<SkillDescriptor> descriptors,
            List<SkillDiagnostic> diagnostics) {
        /** Takes defensive snapshots while preserving the sorted descriptor encounter order. */
        Snapshot {
            descriptors = List.copyOf(descriptors);
            bindings = Map.copyOf(bindings);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /** Associates a winning descriptor with its originating strategy. */
    private record Binding(SkillDescriptor descriptor, SkillSource source) {
    }
}
