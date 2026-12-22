/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Protocol-neutral capability declaration used by structured-output and multimodal policies.
 *
 * <p>Capabilities intentionally separate protocol features from media support so runtime policy can
 * intersect provider, model, and application limits monotonically. The constructor always keeps
 * {@link MediaModality#TEXT} in the modality set because every Ja model route must accept text;
 * callers cannot accidentally describe an impossible text-free endpoint.
 *
 * @author kongweiguang
 * @param tools whether native tool calling is available
 * @param nativeJsonSchema whether native JSON Schema response format is available without tools
 * @param nativeJsonSchemaWithTools whether native JSON Schema survives tool attachment
 * @param namedToolChoice whether a specific named tool can be forced
 * @param inputModalities accepted input modalities, always containing TEXT
 * @param allowedMimeTypes normalized lowercase MIME allow-list for attachments
 * @param attachmentLimits byte and count bounds enforced for this model
 */
public record ModelCapabilities(
        boolean tools,
        boolean nativeJsonSchema,
        boolean nativeJsonSchemaWithTools,
        boolean namedToolChoice,
        Set<MediaModality> inputModalities,
        Set<String> allowedMimeTypes,
        AttachmentLimits attachmentLimits) {
    private static final Set<String> OPENAI_OFFICIAL_MIME_TYPES = union(
            AttachmentLimits.DEFAULT_IMAGE_MIME_TYPES,
            Set.of("application/pdf"));
    private static final Set<String> ANTHROPIC_OFFICIAL_MIME_TYPES = union(
            AttachmentLimits.DEFAULT_IMAGE_MIME_TYPES,
            AttachmentLimits.DEFAULT_DOCUMENT_MIME_TYPES);
    private static final Set<String> GEMINI_OFFICIAL_MIME_TYPES = union(
            AttachmentLimits.DEFAULT_IMAGE_MIME_TYPES,
            AttachmentLimits.DEFAULT_DOCUMENT_MIME_TYPES);

    /** Defensively snapshots modality and MIME sets and requires an explicit attachment budget. */
    public ModelCapabilities {
        Objects.requireNonNull(inputModalities, "inputModalities");
        Objects.requireNonNull(allowedMimeTypes, "allowedMimeTypes");
        Objects.requireNonNull(attachmentLimits, "attachmentLimits");
        LinkedHashSet<MediaModality> modalities = new LinkedHashSet<>();
        for (MediaModality modality : inputModalities) {
            modalities.add(Objects.requireNonNull(modality, "modality"));
        }
        modalities.add(MediaModality.TEXT);
        inputModalities = Collections.unmodifiableSet(modalities);

        LinkedHashSet<String> mimeTypes = new LinkedHashSet<>();
        for (String mimeType : allowedMimeTypes) {
            if (mimeType == null || mimeType.isBlank()) {
                throw JaException.invalidArgument("allowed MIME types must not be blank");
            }
            mimeTypes.add(mimeType.strip().toLowerCase(Locale.ROOT));
        }
        allowedMimeTypes = Collections.unmodifiableSet(mimeTypes);
    }

    /** Declares a text-only model with no tools, no structured schema, and no attachments. */
    public static ModelCapabilities textOnly() {
        return new ModelCapabilities(
                false,
                false,
                false,
                false,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.none());
    }

    /** Declares the conservative builder default: tools enabled, schema native only via fallback. */
    public static ModelCapabilities builderDefaults() {
        return new ModelCapabilities(
                true,
                false,
                false,
                true,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.defaults());
    }

    /** Declares OpenAI official protocol capabilities including native schema, images, and PDF. */
    public static ModelCapabilities openAiOfficialDefaults() {
        return new ModelCapabilities(
                true,
                true,
                true,
                true,
                Set.of(MediaModality.TEXT, MediaModality.IMAGE, MediaModality.PDF),
                OPENAI_OFFICIAL_MIME_TYPES,
                AttachmentLimits.defaults());
    }

    /** Declares Anthropic official protocol capabilities with native documents but no native schema. */
    public static ModelCapabilities anthropicOfficialDefaults() {
        return new ModelCapabilities(
                true,
                false,
                false,
                true,
                Set.of(
                        MediaModality.TEXT,
                        MediaModality.IMAGE,
                        MediaModality.PDF,
                        MediaModality.TEXT_DOCUMENT),
                ANTHROPIC_OFFICIAL_MIME_TYPES,
                AttachmentLimits.defaults());
    }

    /** Declares Google Gemini official protocol capabilities including native schema and documents. */
    public static ModelCapabilities geminiOfficialDefaults() {
        return new ModelCapabilities(
                true,
                true,
                true,
                true,
                Set.of(
                        MediaModality.TEXT,
                        MediaModality.IMAGE,
                        MediaModality.PDF,
                        MediaModality.TEXT_DOCUMENT),
                GEMINI_OFFICIAL_MIME_TYPES,
                AttachmentLimits.defaults());
    }

    /** Declares a conservative OpenAI-compatible endpoint: text and tools only until configured. */
    public static ModelCapabilities openAiCompatibleConservative() {
        return new ModelCapabilities(
                true,
                false,
                false,
                true,
                Set.of(MediaModality.TEXT),
                Set.of(),
                AttachmentLimits.defaults());
    }

    /** Intersects two declarations so runtime policy can only narrow capabilities. */
    public ModelCapabilities intersect(ModelCapabilities other) {
        Objects.requireNonNull(other, "other");
        LinkedHashSet<MediaModality> modalities = new LinkedHashSet<>();
        for (MediaModality modality : inputModalities) {
            if (other.inputModalities.contains(modality)) {
                modalities.add(modality);
            }
        }
        LinkedHashSet<String> mimeTypes = new LinkedHashSet<>();
        for (String mimeType : allowedMimeTypes) {
            if (other.allowedMimeTypes.contains(mimeType)) {
                mimeTypes.add(mimeType);
            }
        }
        return new ModelCapabilities(
                tools && other.tools,
                nativeJsonSchema && other.nativeJsonSchema,
                nativeJsonSchemaWithTools && other.nativeJsonSchemaWithTools,
                namedToolChoice && other.namedToolChoice,
                modalities,
                mimeTypes,
                attachmentLimits.intersect(other.attachmentLimits));
    }

    /** Returns whether the model accepts the supplied modality. */
    public boolean supportsModality(MediaModality modality) {
        return modality != null && inputModalities.contains(modality);
    }

    /** Returns whether the model accepts the supplied MIME type, normalized case-insensitively. */
    public boolean supportsMimeType(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return false;
        }
        return allowedMimeTypes.contains(mimeType.strip().toLowerCase(Locale.ROOT));
    }

    /** Builds an immutable union used only for static preset MIME declarations. */
    private static Set<String> union(Set<String> first, Set<String> second) {
        LinkedHashSet<String> combined = new LinkedHashSet<>(first);
        combined.addAll(second);
        return Collections.unmodifiableSet(combined);
    }
}
