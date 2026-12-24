/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for model capability presets, attachment limits, capability intersections, and
 * ModelRef defaults that must stay stable for later provider and runtime waves.
 *
 * @author kongweiguang
 */
class ModelCapabilitiesTest {
    /** Verifies each named preset exposes the exact protocol and media declaration contract. */
    @Test
    void presetsExposeExpectedFlagsAndMediaSets() {
        ModelCapabilities textOnly = ModelCapabilities.textOnly();
        assertFalse(textOnly.tools());
        assertFalse(textOnly.nativeJsonSchema());
        assertFalse(textOnly.nativeJsonSchemaWithTools());
        assertFalse(textOnly.namedToolChoice());
        assertEquals(Set.of(MediaModality.TEXT), textOnly.inputModalities());
        assertEquals(Set.of(), textOnly.allowedMimeTypes());
        assertEquals(AttachmentLimits.none(), textOnly.attachmentLimits());
        assertTrue(textOnly.supportsModality(MediaModality.TEXT));
        assertFalse(textOnly.supportsModality(MediaModality.IMAGE));
        assertFalse(textOnly.supportsMimeType("image/png"));

        ModelCapabilities builderDefaults = ModelCapabilities.builderDefaults();
        assertTrue(builderDefaults.tools());
        assertFalse(builderDefaults.nativeJsonSchema());
        assertFalse(builderDefaults.nativeJsonSchemaWithTools());
        assertTrue(builderDefaults.namedToolChoice());
        assertEquals(Set.of(MediaModality.TEXT), builderDefaults.inputModalities());
        assertEquals(Set.of(), builderDefaults.allowedMimeTypes());
        assertEquals(AttachmentLimits.defaults(), builderDefaults.attachmentLimits());

        ModelCapabilities openAi = ModelCapabilities.openAiOfficialDefaults();
        assertTrue(openAi.tools());
        assertTrue(openAi.nativeJsonSchema());
        assertTrue(openAi.nativeJsonSchemaWithTools());
        assertTrue(openAi.namedToolChoice());
        assertEquals(
                Set.of(MediaModality.TEXT, MediaModality.IMAGE, MediaModality.PDF),
                openAi.inputModalities());
        assertFalse(openAi.supportsModality(MediaModality.TEXT_DOCUMENT));
        assertTrue(openAi.supportsMimeType("image/png"));
        assertTrue(openAi.supportsMimeType("IMAGE/PNG"));
        assertTrue(openAi.supportsMimeType("application/pdf"));
        assertFalse(openAi.supportsMimeType("text/plain"));
        assertFalse(openAi.supportsMimeType(null));
        assertFalse(openAi.supportsMimeType("  "));
        assertFalse(openAi.supportsMimeType("application/zip"));
        assertEquals(AttachmentLimits.defaults(), openAi.attachmentLimits());

        ModelCapabilities anthropic = ModelCapabilities.anthropicOfficialDefaults();
        assertTrue(anthropic.tools());
        assertFalse(anthropic.nativeJsonSchema());
        assertFalse(anthropic.nativeJsonSchemaWithTools());
        assertTrue(anthropic.namedToolChoice());
        assertEquals(
                Set.of(
                        MediaModality.TEXT,
                        MediaModality.IMAGE,
                        MediaModality.PDF,
                        MediaModality.TEXT_DOCUMENT),
                anthropic.inputModalities());
        assertTrue(anthropic.supportsMimeType("application/pdf"));
        assertTrue(anthropic.supportsMimeType("text/markdown"));
        assertTrue(anthropic.supportsMimeType("application/json"));
        assertEquals(AttachmentLimits.defaults(), anthropic.attachmentLimits());

        ModelCapabilities gemini = ModelCapabilities.geminiOfficialDefaults();
        assertTrue(gemini.tools());
        assertTrue(gemini.nativeJsonSchema());
        assertTrue(gemini.nativeJsonSchemaWithTools());
        assertTrue(gemini.namedToolChoice());
        assertEquals(
                Set.of(
                        MediaModality.TEXT,
                        MediaModality.IMAGE,
                        MediaModality.PDF,
                        MediaModality.TEXT_DOCUMENT),
                gemini.inputModalities());
        assertTrue(gemini.supportsMimeType("image/png"));
        assertTrue(gemini.supportsMimeType("application/pdf"));
        assertTrue(gemini.supportsMimeType("text/plain"));
        assertTrue(gemini.supportsMimeType("text/markdown"));
        assertEquals(AttachmentLimits.defaults(), gemini.attachmentLimits());

        ModelCapabilities conservative = ModelCapabilities.conservative();
        assertTrue(conservative.tools());
        assertFalse(conservative.nativeJsonSchema());
        assertFalse(conservative.nativeJsonSchemaWithTools());
        assertTrue(conservative.namedToolChoice());
        assertEquals(Set.of(MediaModality.TEXT), conservative.inputModalities());
        assertEquals(Set.of(), conservative.allowedMimeTypes());
        assertFalse(conservative.supportsMimeType("image/png"));
        assertFalse(conservative.supportsMimeType("application/pdf"));
        assertEquals(AttachmentLimits.defaults(), conservative.attachmentLimits());
    }

    /** Verifies defensive copies, MIME normalization, and the mandatory text modality invariant. */
    @Test
    void constructorDefensivelyCopiesAndNormalizesCapabilitySets() {
        LinkedHashSet<MediaModality> modalities = new LinkedHashSet<>();
        modalities.add(MediaModality.IMAGE);
        LinkedHashSet<String> mimeTypes = new LinkedHashSet<>();
        mimeTypes.add(" IMAGE/PNG ");
        mimeTypes.add("Application/JSON");

        ModelCapabilities capabilities = new ModelCapabilities(
                true,
                true,
                false,
                true,
                modalities,
                mimeTypes,
                AttachmentLimits.defaults());
        modalities.add(MediaModality.PDF);
        mimeTypes.add("text/plain");

        assertTrue(capabilities.inputModalities().contains(MediaModality.TEXT));
        assertTrue(capabilities.inputModalities().contains(MediaModality.IMAGE));
        assertFalse(capabilities.inputModalities().contains(MediaModality.PDF));
        assertEquals(Set.of("image/png", "application/json"), capabilities.allowedMimeTypes());
        assertTrue(capabilities.supportsMimeType("IMAGE/PNG"));
        assertTrue(capabilities.supportsModality(MediaModality.TEXT));
        assertFalse(capabilities.supportsModality(null));
        assertThrows(
                UnsupportedOperationException.class,
                () -> capabilities.inputModalities().add(MediaModality.PDF));
        assertThrows(
                UnsupportedOperationException.class,
                () -> capabilities.allowedMimeTypes().add("text/plain"));
        assertThrows(
                JaException.class,
                () -> new ModelCapabilities(
                        true,
                        false,
                        false,
                        false,
                        Set.of(MediaModality.TEXT),
                        Set.of(" "),
                        AttachmentLimits.none()));
    }

    /** Verifies intersections only tighten booleans, sets, and attachment limits. */
    @Test
    void intersectNarrowsEveryCapabilityDimension() {
        ModelCapabilities left = ModelCapabilities.openAiOfficialDefaults();
        ModelCapabilities right = new ModelCapabilities(
                false,
                true,
                true,
                false,
                Set.of(MediaModality.TEXT, MediaModality.IMAGE),
                Set.of("IMAGE/PNG", "text/plain"),
                new AttachmentLimits(
                        1_000,
                        2_000,
                        3,
                        5,
                        Set.of("image/png")));

        ModelCapabilities narrowed = left.intersect(right);

        assertFalse(narrowed.tools());
        assertTrue(narrowed.nativeJsonSchema());
        assertTrue(narrowed.nativeJsonSchemaWithTools());
        assertFalse(narrowed.namedToolChoice());
        assertEquals(
                Set.of(MediaModality.TEXT, MediaModality.IMAGE),
                narrowed.inputModalities());
        assertEquals(Set.of("image/png"), narrowed.allowedMimeTypes());
        assertEquals(1_000, narrowed.attachmentLimits().maxFileBytes());
        assertEquals(2_000, narrowed.attachmentLimits().maxRequestBytes());
        assertEquals(3, narrowed.attachmentLimits().maxAttachmentsPerMessage());
        assertEquals(5, narrowed.attachmentLimits().maxAttachmentsPerRequest());
        assertEquals(Set.of("image/png"), narrowed.attachmentLimits().allowedMimeTypes());

        ModelCapabilities conservativeIntersection =
                ModelCapabilities.openAiOfficialDefaults()
                        .intersect(ModelCapabilities.conservative());
        assertEquals(Set.of(MediaModality.TEXT), conservativeIntersection.inputModalities());
        assertEquals(Set.of(), conservativeIntersection.allowedMimeTypes());
        assertFalse(conservativeIntersection.nativeJsonSchema());
        assertFalse(conservativeIntersection.supportsMimeType("image/png"));
    }

    /** Verifies defaults, zero-attachment policy, validation, normalization, and intersection. */
    @Test
    void attachmentLimitsValidateDefaultsNoneAndIntersection() {
        AttachmentLimits defaults = AttachmentLimits.defaults();
        assertEquals(10L * 1024 * 1024, defaults.maxFileBytes());
        assertEquals(25L * 1024 * 1024, defaults.maxRequestBytes());
        assertEquals(8, defaults.maxAttachmentsPerMessage());
        assertEquals(16, defaults.maxAttachmentsPerRequest());
        assertEquals(9, defaults.allowedMimeTypes().size());
        assertTrue(defaults.allowedMimeTypes().containsAll(AttachmentLimits.DEFAULT_IMAGE_MIME_TYPES));
        assertTrue(defaults.allowedMimeTypes()
                .containsAll(AttachmentLimits.DEFAULT_DOCUMENT_MIME_TYPES));
        assertThrows(
                UnsupportedOperationException.class,
                () -> defaults.allowedMimeTypes().add("text/html"));

        AttachmentLimits none = AttachmentLimits.none();
        assertEquals(0, none.maxAttachmentsPerMessage());
        assertEquals(0, none.maxAttachmentsPerRequest());
        assertEquals(Set.of(), none.allowedMimeTypes());
        assertTrue(none.maxFileBytes() > 0);
        assertTrue(none.maxRequestBytes() >= none.maxFileBytes());

        assertThrows(
                JaException.class,
                () -> new AttachmentLimits(0, 10, 1, 1, Set.of()));
        assertThrows(
                JaException.class,
                () -> new AttachmentLimits(20, 10, 1, 1, Set.of()));
        assertThrows(
                JaException.class,
                () -> new AttachmentLimits(10, 10, -1, 1, Set.of()));
        assertThrows(
                JaException.class,
                () -> new AttachmentLimits(10, 10, 2, 1, Set.of()));
        JaException blankMime = assertThrows(
                JaException.class,
                () -> new AttachmentLimits(10, 10, 1, 1, Set.of("image/png", " ")));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, blankMime.errorCode());

        AttachmentLimits first = new AttachmentLimits(
                100,
                500,
                5,
                10,
                Set.of("image/png", "text/plain", "application/pdf"));
        AttachmentLimits second = new AttachmentLimits(
                80,
                90,
                4,
                12,
                Set.of("IMAGE/PNG", "APPLICATION/PDF"));
        AttachmentLimits intersected = first.intersect(second);

        assertEquals(80, intersected.maxFileBytes());
        assertEquals(90, intersected.maxRequestBytes());
        assertEquals(4, intersected.maxAttachmentsPerMessage());
        assertEquals(10, intersected.maxAttachmentsPerRequest());
        assertEquals(
                Set.of("image/png", "application/pdf"),
                intersected.allowedMimeTypes());
        assertTrue(intersected.maxRequestBytes() >= intersected.maxFileBytes());
        assertTrue(intersected.maxAttachmentsPerRequest()
                >= intersected.maxAttachmentsPerMessage());
    }

    /** Verifies ModelRef factories, six-argument defaults, and copy helpers preserve capabilities. */
    @Test
    void modelRefFactoriesOverloadsAndCopiesPreserveCapabilities() {
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRef.openAi("gpt-test").capabilities());
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRef.openAiResponses("gpt-test").capabilities());
        assertEquals(
                ModelCapabilities.anthropicOfficialDefaults(),
                ModelRef.anthropic("claude-test").capabilities());
        ModelRef gemini = ModelRef.gemini("gemini-2.5-pro");
        assertEquals("google", gemini.provider());
        assertEquals("gemini-2.5-pro", gemini.model());
        assertEquals(ModelApi.GOOGLE_GEMINI, gemini.api());
        assertEquals("GEMINI_API_KEY", gemini.credentialId());
        assertEquals(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                        + "gemini-2.5-pro:streamGenerateContent?alt=sse"),
                gemini.endpoint());
        assertEquals(ModelCapabilities.geminiOfficialDefaults(), gemini.capabilities());
        ModelRef geminiCustom = ModelRef.gemini(
                "models/gemini-2.5-flash", URI.create("http://localhost:8080/v1beta/"));
        assertEquals("gemini-2.5-flash", geminiCustom.model());
        assertNull(geminiCustom.credentialId());
        assertEquals(
                URI.create("http://localhost:8080/v1beta/models/"
                        + "gemini-2.5-flash:streamGenerateContent?alt=sse"),
                geminiCustom.endpoint());
        ModelRef geminiExplicit = ModelRef.gemini(
                "gemini-2.5-flash",
                URI.create("http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertNull(geminiExplicit.credentialId());
        assertEquals(
                URI.create("http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                geminiExplicit.endpoint());
        assertEquals(
                ModelCapabilities.conservative(),
                ModelRef.openAi(
                                "model", "http://localhost:8080/v1", "credential")
                        .capabilities());
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRef.mock("mock-test").capabilities());

        URI endpoint = URI.create("http://localhost/v1/chat/completions");
        assertEquals(
                ModelCapabilities.conservative(),
                new ModelRef(
                                "p",
                                "m",
                                ModelApi.OPENAI_COMPLETIONS,
                                endpoint,
                                "cred",
                                CompatibilityProfile.standard())
                        .capabilities());
        assertEquals(
                ModelCapabilities.conservative(),
                new ModelRef(
                                "p",
                                "m",
                                ModelApi.OPENAI_RESPONSES,
                                endpoint,
                                "cred",
                                CompatibilityProfile.standard())
                        .capabilities());
        assertEquals(
                ModelCapabilities.conservative(),
                new ModelRef(
                                "p",
                                "m",
                                ModelApi.ANTHROPIC_MESSAGES,
                                endpoint,
                                "cred",
                                CompatibilityProfile.standard())
                        .capabilities());
        assertEquals(
                ModelCapabilities.conservative(),
                new ModelRef(
                                "p",
                                "m",
                                ModelApi.GOOGLE_GEMINI,
                                endpoint,
                                "cred",
                                CompatibilityProfile.standard())
                        .capabilities());
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                new ModelRef(
                                "p",
                                "m",
                                ModelApi.MOCK,
                                endpoint,
                                "cred",
                                CompatibilityProfile.standard())
                        .capabilities());
        assertEquals(
                ModelCapabilities.builderDefaults(),
                new ModelRef(
                                "p",
                                "m",
                                "custom-api",
                                endpoint,
                                "cred",
                                CompatibilityProfile.standard())
                        .capabilities());

        ModelRef base = ModelRef.openAi("gpt-test");
        ModelRef moved = base.withEndpoint(URI.create("http://localhost/custom"));
        assertNull(moved.credentialId());
        assertEquals(CompatibilityProfile.conservative(), moved.compatibility());
        assertEquals(ModelCapabilities.conservative(), moved.capabilities());
        assertTrue(moved.capabilities() != base.capabilities());
        ModelRef sameOrigin = base.withEndpoint(
                URI.create("https://api.openai.com:443/v1/chat/completions"));
        assertEquals(base.credentialId(), sameOrigin.credentialId());
        assertEquals(base.compatibility(), sameOrigin.compatibility());
        assertSame(base.capabilities(), sameOrigin.capabilities());
        ModelRef compatible = moved.withCompatibility(CompatibilityProfile.standard());
        assertEquals(moved.capabilities(), compatible.capabilities());
        assertSame(moved.capabilities(), compatible.capabilities());
        ModelRef provided = compatible.withProvider("custom-provider");
        assertEquals("custom-provider", provided.provider());
        assertEquals(compatible.endpoint(), provided.endpoint());
        assertEquals(compatible.credentialId(), provided.credentialId());
        assertEquals(compatible.compatibility(), provided.compatibility());
        assertSame(compatible.capabilities(), provided.capabilities());
        assertThrows(JaException.class, () -> compatible.withProvider("   "));
        assertThrows(NullPointerException.class, () -> compatible.withProvider(null));
        ModelCapabilities custom = ModelCapabilities.textOnly();
        ModelRef narrowed = compatible.withCapabilities(custom);
        assertSame(custom, narrowed.capabilities());
        assertEquals(moved.endpoint(), narrowed.endpoint());
    }

    /** Verifies the provider SPI default delegates to the model or falls back to text-only. */
    @Test
    void modelProviderCapabilitiesDefaultsToModelOrTextOnly() {
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation,
                    io.github.kongweiguang.ja.ai.stream.ModelEventSink sink) {
                throw new UnsupportedOperationException("not invoked by capability test");
            }
        };

        ModelRef model = ModelRef.mock("mock-test");
        assertSame(model.capabilities(), provider.capabilities(model));
        assertEquals(ModelCapabilities.textOnly(), provider.capabilities(null));
    }
}
