/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.infrastructure;

import io.github.kongweiguang.ja.skills.domain.SkillDescriptor;
import io.github.kongweiguang.ja.skills.domain.SkillDiagnostic;
import io.github.kongweiguang.ja.skills.domain.SkillDocument;
import io.github.kongweiguang.ja.skills.domain.SkillSource;
import io.github.kongweiguang.ja.skills.domain.SkillValidationException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Thread-safe programmatic skill source for tests, embedded instructions, and application composition.
 *
 * @author kongweiguang
 */
public final class InMemorySkillSource implements SkillSource {
    private final String sourceId;
    private final int priority;
    private final ConcurrentMap<String, SkillDocument> documents = new ConcurrentHashMap<>();

    /** Creates a zero-priority source from varargs. */
    public InMemorySkillSource(String sourceId, SkillDocument... documents) {
        this(sourceId, 0, Arrays.asList(Objects.requireNonNull(documents, "documents")));
    }

    /** Creates a zero-priority source from a collection. */
    public InMemorySkillSource(String sourceId, Collection<SkillDocument> documents) {
        this(sourceId, 0, documents);
    }

    /** Creates a source with explicit collision priority and initial documents. */
    public InMemorySkillSource(String sourceId, int priority, Collection<SkillDocument> documents) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new SkillValidationException("Skill sourceId is required");
        }
        this.sourceId = sourceId;
        this.priority = priority;
        Objects.requireNonNull(documents, "documents").forEach(this::register);
    }

    /** Adds or replaces one embedded document; callers must reload an existing catalog to change its directory. */
    public InMemorySkillSource register(SkillDocument document) {
        Objects.requireNonNull(document, "document");
        documents.put(document.descriptor().name(), document);
        return this;
    }

    /** Returns the stable source identity. */
    @Override
    public String sourceId() {
        return sourceId;
    }

    /** Returns the configured collision priority. */
    @Override
    public int priority() {
        return priority;
    }

    /** Returns an immutable name-sorted descriptor snapshot without loading additional content. */
    @Override
    public List<SkillDescriptor> list(List<SkillDiagnostic> diagnostics) {
        Objects.requireNonNull(diagnostics, "diagnostics");
        return documents.values().stream()
                .map(SkillDocument::descriptor)
                .sorted(Comparator.comparing(SkillDescriptor::name))
                .toList();
    }

    /** Returns the current immutable document for a validated name. */
    @Override
    public Optional<SkillDocument> load(String name) {
        return Optional.ofNullable(documents.get(SkillDescriptor.requireValidName(name)));
    }
}
