/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.base64;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.capabilities;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.document;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.image;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.limits;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.png;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Tests byte-budget boundaries, overflow detection, and cumulative request accounting across
 * messages.
 *
 * @author kongweiguang
 */
class AttachmentBudgetTest {
    /** Verifies the exact decoded-byte limit is accepted for policy and reader paths. */
    @Test
    void acceptsExactDecodedByteBoundary() {
        byte[] pngBytes = png(1, 1);
        AttachmentLimits policyLimits = limits(
                pngBytes.length, pngBytes.length, 8, 16, "image/png");
        AttachmentPolicy policy = new AttachmentPolicy(policyLimits);
        ImageContent image = image(pngBytes, "image/png");

        AttachmentUsage usage = policy.validate(
                List.of(new UserMessage(List.of(TextContent.of("image"), image))),
                ModelCapabilities.anthropicOfficialDefaults());
        assertEquals(1, usage.count());
        assertEquals(pngBytes.length, usage.decodedBytes());
        assertEquals(base64(pngBytes).length(), usage.encodedBytes());

        AttachmentReader reader = new AttachmentReader(policyLimits);
        ImageContent read = reader.readImage(new ByteArrayInputStream(pngBytes), "image/png");
        assertEquals(base64(pngBytes), read.base64Data());
    }

    /** Verifies one byte over the file budget fails with A0702 on both policy and reader paths. */
    @Test
    void rejectsOneByteOverFileBudget() {
        byte[] pngBytes = png(1, 1);
        AttachmentLimits tooSmall = limits(
                pngBytes.length - 1, pngBytes.length - 1, 8, 16, "image/png");
        ImageContent image = image(pngBytes, "image/png");

        JaException policyError = assertThrows(
                JaException.class,
                () -> new AttachmentPolicy(tooSmall).validate(image));
        assertErrorCode(policyError, JaErrorCode.ATTACHMENT_TOO_LARGE);

        JaException readerError = assertThrows(
                JaException.class,
                () -> new AttachmentReader(tooSmall)
                        .readImage(new ByteArrayInputStream(pngBytes), "image/png"));
        assertErrorCode(readerError, JaErrorCode.ATTACHMENT_TOO_LARGE);
    }

    /** Verifies cumulative decoded bytes across three messages respect the exact request budget. */
    @Test
    void accumulatesCumulativeBudgetAcrossThreeMessages() {
        byte[] textBytes = "0123456789".getBytes(StandardCharsets.UTF_8);
        AttachmentLimits exactLimits = limits(10, 30, 8, 16, "text/plain");
        ModelCapabilities caps = capabilities(
                Set.of(MediaModality.TEXT, MediaModality.TEXT_DOCUMENT),
                Set.of("text/plain"),
                AttachmentLimits.defaults());
        List<Message> messages = threeTextMessages(textBytes);

        AttachmentUsage usage = new AttachmentPolicy(exactLimits).validate(messages, caps);
        assertEquals(3, usage.count());
        assertEquals(30, usage.decodedBytes());
        assertEquals(base64(textBytes).length() * 3L, usage.encodedBytes());

        AttachmentLimits overflowLimits = limits(10, 29, 8, 16, "text/plain");
        JaException error = assertThrows(
                JaException.class,
                () -> new AttachmentPolicy(overflowLimits).validate(messages, caps));
        assertErrorCode(error, JaErrorCode.ATTACHMENT_TOO_LARGE);
    }

    /** Verifies Math.addExact overflow is converted into a budget error rather than wrapping. */
    @Test
    void protectsCumulativeAccumulationFromOverflow() {
        assertEquals(Long.MAX_VALUE, AttachmentPolicy.checkedAdd(Long.MAX_VALUE, 0L));
        assertEquals(7L, AttachmentPolicy.checkedAdd(3L, 4L));
        JaException overflow = assertThrows(
                JaException.class,
                () -> AttachmentPolicy.checkedAdd(Long.MAX_VALUE, 1L));
        assertErrorCode(overflow, JaErrorCode.ATTACHMENT_TOO_LARGE);

        AttachmentLimits hugeLimits = new AttachmentLimits(
                Long.MAX_VALUE,
                Long.MAX_VALUE,
                8,
                16,
                Set.of("text/plain"));
        byte[] textBytes = "abc".getBytes(StandardCharsets.UTF_8);
        AttachmentUsage usage = new AttachmentPolicy(hugeLimits).validate(
                List.of(new UserMessage(List.of(document(textBytes, "text/plain", "a.txt")))),
                capabilities(
                        Set.of(MediaModality.TEXT, MediaModality.TEXT_DOCUMENT),
                        Set.of("text/plain"),
                        AttachmentLimits.defaults()));
        assertEquals(1, usage.count());
        assertEquals(3, usage.decodedBytes());
        assertEquals(4, usage.encodedBytes());

        AttachmentReader reader = new AttachmentReader(hugeLimits);
        assertEquals(
                "abc",
                new String(
                        java.util.Base64.getDecoder().decode(
                                reader.readDocument(
                                                new ByteArrayInputStream(textBytes),
                                                "a.txt",
                                                "text/plain")
                                        .base64Data()),
                        StandardCharsets.UTF_8));
    }

    /** Verifies AttachmentUsage rejects negative accounting values. */
    @Test
    void rejectsNegativeUsageValues() {
        AttachmentUsage zero = new AttachmentUsage(0, 0L, 0L);
        assertEquals(0, zero.count());
        assertInvalidArgument(() -> new AttachmentUsage(-1, 0L, 0L));
        assertInvalidArgument(() -> new AttachmentUsage(0, -1L, 0L));
        assertInvalidArgument(() -> new AttachmentUsage(0, 0L, -1L));
    }

    /** Builds three messages of mixed types each carrying one text document attachment. */
    private static List<Message> threeTextMessages(byte[] textBytes) {
        io.github.kongweiguang.ja.ai.domain.model.DocumentContent document =
                document(textBytes, "text/plain", "notes.txt");
        return List.of(
                new UserMessage(List.of(TextContent.of("first"), document)),
                new io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage(
                        "call-1",
                        "reader",
                        List.of(TextContent.of("second"), document),
                        false,
                        Instant.now(),
                        Duration.ZERO),
                new UserMessage(List.of(TextContent.of("third"), document)));
    }

    /** Asserts the action fails with ATTACHMENT_TOO_LARGE / A0702. */
    private static void assertErrorCode(JaException error, JaErrorCode expected) {
        assertEquals(expected, error.errorCode());
        assertEquals(expected.code(), error.code());
    }

    /** Asserts the action fails with INVALID_ARGUMENT for impossible negative usage. */
    private static void assertInvalidArgument(org.junit.jupiter.api.function.Executable action) {
        JaException error = assertThrows(JaException.class, action);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
    }
}
