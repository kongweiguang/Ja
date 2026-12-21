/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable attachment byte and count budget shared by runtime policy and model capabilities.
 *
 * <p>Counts may be zero for a "no attachments" policy; byte caps stay positive so the record never
 * represents an unbounded or accidentally negative limit. Intersections always preserve the
 * invariant that per-request bounds dominate per-file and per-message bounds.
 *
 * @author kongweiguang
 * @param maxFileBytes maximum decoded bytes for one attachment
 * @param maxRequestBytes maximum decoded bytes across one request
 * @param maxAttachmentsPerMessage maximum attachments in one message
 * @param maxAttachmentsPerRequest maximum attachments across one request
 * @param allowedMimeTypes normalized lowercase MIME allow-list
 */
public record AttachmentLimits(
        long maxFileBytes,
        long maxRequestBytes,
        int maxAttachmentsPerMessage,
        int maxAttachmentsPerRequest,
        Set<String> allowedMimeTypes) {
    /** Default single-file cap: 10 MiB. */
    public static final long DEFAULT_MAX_FILE_BYTES = 10L * 1024 * 1024;
    /** Default request-wide cap: 25 MiB. */
    public static final long DEFAULT_MAX_REQUEST_BYTES = 25L * 1024 * 1024;
    /** Default per-message count cap. */
    public static final int DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE = 8;
    /** Default per-request count cap. */
    public static final int DEFAULT_MAX_ATTACHMENTS_PER_REQUEST = 16;

    /** Image MIME types accepted by the Phase 8 built-in reader and provider adapters. */
    public static final Set<String> DEFAULT_IMAGE_MIME_TYPES = Set.of(
            "image/png",
            "image/jpeg",
            "image/webp",
            "image/gif");

    /** Document MIME types supported by {@link DocumentContent}. */
    public static final Set<String> DEFAULT_DOCUMENT_MIME_TYPES = Set.of(
            "application/pdf",
            "text/plain",
            "text/markdown",
            "text/csv",
            "application/json");

    /** Validates bounds and snapshots the normalized MIME allow-list immutably. */
    public AttachmentLimits {
        if (maxFileBytes <= 0) {
            throw JaException.invalidArgument("maxFileBytes must be positive");
        }
        if (maxRequestBytes < maxFileBytes) {
            throw JaException.invalidArgument("maxRequestBytes must be at least maxFileBytes");
        }
        if (maxAttachmentsPerMessage < 0) {
            throw JaException.invalidArgument("maxAttachmentsPerMessage must not be negative");
        }
        if (maxAttachmentsPerRequest < maxAttachmentsPerMessage) {
            throw JaException.invalidArgument(
                    "maxAttachmentsPerRequest must be at least maxAttachmentsPerMessage");
        }
        Objects.requireNonNull(allowedMimeTypes, "allowedMimeTypes");
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String mimeType : allowedMimeTypes) {
            if (mimeType == null || mimeType.isBlank()) {
                throw JaException.invalidArgument("allowed MIME types must not be blank");
            }
            normalized.add(mimeType.strip().toLowerCase(Locale.ROOT));
        }
        allowedMimeTypes = Collections.unmodifiableSet(normalized);
    }

    /** Returns the framework-recommended budget covering all supported image and document types. */
    public static AttachmentLimits defaults() {
        LinkedHashSet<String> mimeTypes = new LinkedHashSet<>(DEFAULT_IMAGE_MIME_TYPES);
        mimeTypes.addAll(DEFAULT_DOCUMENT_MIME_TYPES);
        return new AttachmentLimits(
                DEFAULT_MAX_FILE_BYTES,
                DEFAULT_MAX_REQUEST_BYTES,
                DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE,
                DEFAULT_MAX_ATTACHMENTS_PER_REQUEST,
                mimeTypes);
    }

    /** Returns a policy that permits no attachments at all while keeping valid positive byte caps. */
    public static AttachmentLimits none() {
        return new AttachmentLimits(
                DEFAULT_MAX_FILE_BYTES,
                DEFAULT_MAX_REQUEST_BYTES,
                0,
                0,
                Set.of());
    }

    /**
     * Narrows this budget by another budget without ever producing an invalid record.
     *
     * <p>The per-request byte and count bounds are computed first, then per-file and per-message
     * bounds are capped by them so the dominating invariants hold even for unusual operands.
     */
    public AttachmentLimits intersect(AttachmentLimits other) {
        Objects.requireNonNull(other, "other");
        long requestBytes = Math.min(maxRequestBytes, other.maxRequestBytes);
        long fileBytes = Math.min(Math.min(maxFileBytes, other.maxFileBytes), requestBytes);
        int requestCount = Math.min(maxAttachmentsPerRequest, other.maxAttachmentsPerRequest);
        int messageCount = Math.min(
                Math.min(maxAttachmentsPerMessage, other.maxAttachmentsPerMessage),
                requestCount);
        LinkedHashSet<String> mimeTypes = new LinkedHashSet<>();
        for (String mimeType : allowedMimeTypes) {
            if (other.allowedMimeTypes.contains(mimeType)) {
                mimeTypes.add(mimeType);
            }
        }
        return new AttachmentLimits(fileBytes, requestBytes, messageCount, requestCount, mimeTypes);
    }
}
