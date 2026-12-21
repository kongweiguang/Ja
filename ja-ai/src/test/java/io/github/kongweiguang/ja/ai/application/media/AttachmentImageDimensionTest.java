/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.gif;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.jpeg;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.png;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossless;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.webpLossy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.io.ByteArrayInputStream;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Tests image dimension bounds, decompression-bomb rejection, and truncated image structures.
 *
 * @author kongweiguang
 */
class AttachmentImageDimensionTest {
    private final AttachmentReader reader = AttachmentReader.withDefaults();

    /** Verifies zero width or height is rejected for PNG, JPEG, GIF, and WebP. */
    @Test
    void rejectsZeroWidthOrHeight() {
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(0, 1)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(1, 0)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(0, 0)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(jpeg(0, 1)), "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(jpeg(1, 0)), "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(gif(0, 1)), "image/gif"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(gif(1, 0)), "image/gif"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(webpLossy(0, 1)), "image/webp"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(webpLossy(1, 0)), "image/webp"));
    }

    /** Verifies decompression-bomb dimensions and the 64 million pixel cap are enforced. */
    @Test
    void rejectsDecompressionBombDimensions() {
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(100_000, 100_000)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(16_384, 16_384)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(8_000, 8_001)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(png(16_385, 1)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(gif(20_000, 1)), "image/gif"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(jpeg(8_000, 8_001)), "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(webpLossless(16_384, 16_384)), "image/webp"));

        reader.readImage(new ByteArrayInputStream(png(8_000, 8_000)), "image/png");
        reader.readImage(new ByteArrayInputStream(png(16_384, 1)), "image/png");
        reader.readImage(new ByteArrayInputStream(jpeg(4_096, 4_096)), "image/jpeg");
        reader.readImage(new ByteArrayInputStream(gif(16_384, 1)), "image/gif");
        reader.readImage(new ByteArrayInputStream(webpLossless(16_384, 1)), "image/webp");
    }

    /** Verifies truncated PNG, JPEG, GIF, and WebP structures are rejected. */
    @Test
    void rejectsTruncatedImages() {
        byte[] pngBytes = png(2, 2);
        byte[] jpegBytes = jpeg(2, 2);
        byte[] gifBytes = gif(2, 2);
        byte[] webpBytes = webpLossless(2, 2);

        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(pngBytes, 20)), "image/png"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(jpegBytes, jpegBytes.length - 1)),
                "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(jpegBytes, 12)), "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(gifBytes, 9)), "image/gif"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(gifBytes, 6)), "image/gif"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(webpBytes, webpBytes.length - 1)),
                "image/webp"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(webpBytes, 16)), "image/webp"));
    }

    /** Proves JPEG fakes without a complete frame, scan header, or EOI are rejected. */
    @Test
    void rejectsJpegFakesWithoutCompleteScanAndEndMarker() {
        byte[] valid = jpeg(2, 2);
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(valid, 15)), "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(Arrays.copyOf(valid, valid.length - 2)),
                "image/jpeg"));
        assertInvalid(() -> reader.readImage(
                new ByteArrayInputStream(new byte[] {
                    (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9
                }),
                "image/jpeg"));
    }

    /** Asserts the action fails with INVALID_ATTACHMENT / A0701. */
    private static void assertInvalid(org.junit.jupiter.api.function.Executable action) {
        JaException error = assertThrows(JaException.class, action);
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
    }
}
