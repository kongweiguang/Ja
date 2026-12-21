/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

/**
 * Common contract for inline binary attachments carried as strict base64 text.
 *
 * <p>Keeping the payload and MIME type behind one sealed interface lets capability checks stay
 * protocol-neutral while preserving the concrete modality for provider request mapping.
 *
 * @author kongweiguang
 */
public sealed interface AttachmentContent extends ContentBlock permits ImageContent, DocumentContent {
    /**
     * Returns the base64 payload without a data-URL prefix.
     *
     * @return strict base64 payload
     */
    String base64Data();

    /**
     * Returns the normalized lowercase MIME type of the attachment.
     *
     * @return MIME type such as image/png or application/pdf
     */
    String mimeType();

    /**
     * Returns the modality used for model capability negotiation.
     *
     * @return attachment modality
     */
    MediaModality modality();
}
