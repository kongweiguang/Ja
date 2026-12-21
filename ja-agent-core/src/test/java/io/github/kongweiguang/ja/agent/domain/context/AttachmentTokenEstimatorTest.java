/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies attachment token estimates use bounded modality budgets instead of base64 text length.
 *
 * @author kongweiguang
 */
class AttachmentTokenEstimatorTest {
    private static final int HUNDRED_KIB = 100 * 1024;
    private final DefaultTokenEstimator estimator = new DefaultTokenEstimator();

    /** Verifies a large image base64 payload is estimated as one bounded vision attachment. */
    @Test
    void imageUsesFixedVisionCostInsteadOfBase64TextLength() {
        String base64 = "A".repeat(HUNDRED_KIB);
        UserMessage message = new UserMessage(List.of(new ImageContent(base64, "image/png")));

        long tokens = estimator.estimate(message);

        assertEquals(4 + 2 + 1024L, tokens);
        assertTrue(tokens < 2_000L);
        assertTrue(tokens < estimator.estimateText(base64) / 10);
    }

    /** Verifies PDF budgets scale from decoded bytes and never from base64 text length. */
    @Test
    void pdfUsesDecodedSizeBudgetWithoutBase64Decoding() {
        String base64 = "A".repeat(HUNDRED_KIB);
        UserMessage message = new UserMessage(
                List.of(new DocumentContent(base64, "application/pdf", "report.pdf")));

        long tokens = estimator.estimate(message);

        assertEquals(4 + 2 + 256L, tokens);
        assertTrue(tokens < estimator.estimateText(base64) / 10);
    }

    /** Verifies text documents approximate decoded bytes and tolerate malformed base64 without decoding. */
    @Test
    void textDocumentUsesApproximateDecodedSizeAndFileNameOverhead() {
        String malformedBase64 = "!".repeat(HUNDRED_KIB);
        DocumentContent document = new DocumentContent(
                malformedBase64, "text/markdown", "notes.md");
        UserMessage message = new UserMessage(List.of(document));

        long tokens = estimator.estimate(message);

        long expectedBody = HUNDRED_KIB * 3L / 4L / 4L;
        long expected = 4 + 2 + expectedBody + estimator.estimateText("notes.md");
        assertEquals(expected, tokens);
        assertTrue(tokens < estimator.estimateText(malformedBase64));
    }

    /** Verifies tiny text documents retain the minimum floor plus file-name overhead. */
    @Test
    void tinyTextDocumentRespectsMinimumBudget() {
        DocumentContent tiny = new DocumentContent("YQ==", "text/plain", "a.txt");
        UserMessage message = new UserMessage(List.of(tiny));

        long tokens = estimator.estimate(message);

        assertEquals(4 + 2 + 16L + estimator.estimateText("a.txt"), tokens);
    }
}
