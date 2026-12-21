/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.application.media;

import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.base64;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.minimalPdf;
import static io.github.kongweiguang.ja.ai.application.media.MediaTestFixtures.pdfWithPages;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Tests PDF header, trailer, startxref, encryption, and page-count validation.
 *
 * @author kongweiguang
 */
class AttachmentMalformedPdfTest {
    private final AttachmentReader reader = AttachmentReader.withDefaults();
    private final AttachmentPolicy policy = AttachmentPolicy.withDefaults();

    /** Verifies a minimal valid PDF is accepted by both reader and policy. */
    @Test
    void acceptsValidMinimalPdf() {
        byte[] pdfBytes = minimalPdf();
        DocumentContent document = reader.readDocument(
                new ByteArrayInputStream(pdfBytes), "report.pdf", "application/pdf");
        assertEquals("application/pdf", document.mimeType());
        assertEquals("report.pdf", document.fileName());
        assertEquals(MediaModality.PDF, document.modality());
        assertEquals(base64(pdfBytes), document.base64Data());
        policy.validate(document);

        byte[] pdf20 = new String(pdfBytes, StandardCharsets.UTF_8)
                .replace("%PDF-1.7", "%PDF-2.0")
                .getBytes(StandardCharsets.UTF_8);
        reader.readDocument(new ByteArrayInputStream(pdf20), "report-v2.pdf", "application/pdf");
    }

    /** Verifies missing, out-of-window, or malformed PDF headers are rejected. */
    @Test
    void rejectsMissingOrMisplacedPdfHeader() {
        String valid = new String(minimalPdf(), StandardCharsets.UTF_8);
        byte[] missingHeader = valid.replace("%PDF-1.7\n", "PDF-1.7\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] misplacedHeader = ("123456789" + valid)
                .getBytes(StandardCharsets.UTF_8);
        byte[] emptyHeader = valid.replace("%PDF-1.7", "%PDF-3.0")
                .getBytes(StandardCharsets.UTF_8);

        assertInvalidPdf(missingHeader);
        assertInvalidPdf(misplacedHeader);
        assertInvalidPdf(emptyHeader);
    }

    /** Verifies missing %%EOF and startxref markers are rejected. */
    @Test
    void rejectsMissingEofAndStartxref() {
        String valid = new String(minimalPdf(), StandardCharsets.UTF_8);
        byte[] missingEof = valid.replace("%%EOF", "")
                .getBytes(StandardCharsets.UTF_8);
        byte[] missingStartxref = valid.replace("startxref", "")
                .getBytes(StandardCharsets.UTF_8);

        assertInvalidPdf(missingEof);
        assertInvalidPdf(missingStartxref);
    }

    /** Verifies encrypted PDFs are rejected even when header and trailer are intact. */
    @Test
    void rejectsEncryptedPdfWithoutLeakingPayload() {
        String valid = new String(minimalPdf(), StandardCharsets.UTF_8);
        String encrypted = valid.replace(
                "startxref",
                "4 0 obj\n<< /Filter /Standard /Encrypt 5 0 R >>\nendobj\nstartxref");
        byte[] encryptedBytes = encrypted.getBytes(StandardCharsets.UTF_8);
        JaException error = assertThrows(
                JaException.class,
                () -> reader.readDocument(
                        new ByteArrayInputStream(encryptedBytes),
                        "encrypted.pdf",
                        "application/pdf"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertFalse(error.getMessage().contains(base64(encryptedBytes)));

        DocumentContent document = new DocumentContent(
                base64(encryptedBytes), "application/pdf", "encrypted.pdf");
        JaException policyError = assertThrows(
                JaException.class,
                () -> policy.validate(document));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, policyError.errorCode());
    }

    /** Verifies the PDF page cap accepts 500 pages and rejects 501 pages with A0702. */
    @Test
    void capsPdfPageCountAtSafeMaximum() {
        byte[] atLimit = pdfWithPages(500);
        reader.readDocument(new ByteArrayInputStream(atLimit), "large.pdf", "application/pdf");

        byte[] overLimit = pdfWithPages(501);
        JaException error = assertThrows(
                JaException.class,
                () -> reader.readDocument(
                        new ByteArrayInputStream(overLimit),
                        "too-large.pdf",
                        "application/pdf"));
        assertEquals(JaErrorCode.ATTACHMENT_TOO_LARGE, error.errorCode());
        assertEquals("A0702", error.code());
        assertFalse(error.getMessage().contains(base64(overLimit)));
    }

    /** Proves token-only PDFs, broken xref offsets, and non-xref objects are rejected. */
    @Test
    void rejectsBareTokenOnlyAndBrokenXrefPdfs() {
        assertInvalidPdf("%PDF-1.7\nstartxref\n0\n%%EOF\n"
                .getBytes(StandardCharsets.US_ASCII));
        assertInvalidPdf("%PDF-1.7\nstartxref\n999999\n%%EOF\n"
                .getBytes(StandardCharsets.US_ASCII));
        assertInvalidPdf(("%PDF-1.7\n"
                        + "1 0 obj\n<< /Type /Catalog /Pages 2 0 R /Root 1 0 R >>\nendobj\n"
                        + "2 0 obj\n<< /Type /Pages /Count 1 >>\nendobj\n"
                        + "startxref\n9\n%%EOF\n")
                .getBytes(StandardCharsets.US_ASCII));
        assertInvalidPdf(("%PDF-1.7\n"
                        + "xref\n0 1\n0000000000 65535 f \n"
                        + "startxref\n9\n%%EOF\n")
                .getBytes(StandardCharsets.US_ASCII));
        assertInvalidPdf(("%PDF-1.7\n"
                        + "1 0 obj\n<< /Type /Catalog >>\nendobj\n"
                        + "startxref\n9\n%%EOF\n")
                .getBytes(StandardCharsets.US_ASCII));
    }

    /** Asserts PDF bytes fail with INVALID_ATTACHMENT / A0701. */
    private void assertInvalidPdf(byte[] bytes) {
        JaException error = assertThrows(
                JaException.class,
                () -> reader.readDocument(
                        new ByteArrayInputStream(bytes), "report.pdf", "application/pdf"));
        assertEquals(JaErrorCode.INVALID_ATTACHMENT, error.errorCode());
        assertEquals("A0701", error.code());
    }
}
