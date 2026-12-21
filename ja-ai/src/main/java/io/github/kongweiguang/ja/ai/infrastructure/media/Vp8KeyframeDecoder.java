/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.media;

import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.BMODE_TREE;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.B_PRED;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.COEFF_PROBABILITY_COUNT;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.COEFF_UPDATE_PROBS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.DEFAULT_COEFF_PROBS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.KF_BMODE_PROBS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.KF_YMODE_PROBS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.KF_YMODE_TREE;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.UV_MODE_PROBS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.UV_MODE_TREE;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.YMODE_TO_BMODE;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Arrays;

/**
 * Bounded RFC 6386 lossy VP8 key-frame header and macroblock prediction-mode validator.
 *
 * <p>After this class establishes exact partition bounds and decodes Partition 0, {@link
 * Vp8TokenDecoder} validates every residual token with the resulting modes and updated probabilities.
 *
 * @author kongweiguang
 */
final class Vp8KeyframeDecoder {
    private final byte[] data;
    private final int tokenRegionStart;
    private final int tokenRegionSize;
    private final int mbCols;
    private final int mbRows;
    private final Vp8BoolDecoder header;
    private final byte[] coeffProbs = DEFAULT_COEFF_PROBS.clone();
    private final int[] segmentProbs = {255, 255, 255};
    private int[] partitionStarts;
    private int[] partitionSizes;
    private int partitionCount;
    private boolean updateSegmentMap;
    private boolean mbNoSkipCoeff;
    private int probSkipFalse;
    private int[] yModes;
    private boolean[] skipped;

    /** Creates one validation-scoped decoder; no mutable decoding state is shared between images. */
    private Vp8KeyframeDecoder(
            byte[] data,
            int headerStart,
            int headerSize,
            int tokenRegionSize,
            int width,
            int height) {
        this.data = data;
        this.header = new Vp8BoolDecoder(data, headerStart, headerSize);
        this.tokenRegionStart = headerStart + headerSize;
        this.tokenRegionSize = tokenRegionSize;
        this.mbCols = (width + 15) / 16;
        this.mbRows = (height + 15) / 16;
    }

    /**
     * Validates all compressed partitions for one key frame whose uncompressed tag and dimensions
     * have already been checked by {@link MediaFormatInspector}.
     */
    static void validate(
            byte[] data,
            int headerStart,
            int headerSize,
            int tokenRegionSize,
            int width,
            int height) {
        Vp8KeyframeDecoder decoder = new Vp8KeyframeDecoder(
                data, headerStart, headerSize, tokenRegionSize, width, height);
        decoder.parseHeader();
        decoder.parseMacroblockModes();
        Vp8TokenDecoder.decode(
                data, decoder.partitionStarts, decoder.partitionSizes, decoder.coeffProbs,
                decoder.mbCols, decoder.mbRows, decoder.yModes, decoder.skipped);
    }

    /** Parses RFC 6386 section 9 header fields and establishes exact token partition bounds. */
    private void parseHeader() {
        int colorSpace = header.readLiteral(1);
        if (colorSpace != 0) {
            throw error("reserved color space is invalid");
        }
        header.readLiteral(1); // clamping_type
        parseSegmentationHeader();
        parseLoopFilterHeader();

        partitionCount = 1 << header.readLiteral(2);
        parseTokenPartitionBounds();

        header.readLiteral(7); // base_q0
        for (int index = 0; index < 5; index++) {
            if (header.readBit(128) != 0) {
                header.readSigned(4);
            }
        }
        header.readBit(128); // refresh_entropy_probs
        parseCoeffProbabilityUpdates();

        mbNoSkipCoeff = header.readBit(128) != 0;
        if (mbNoSkipCoeff) {
            probSkipFalse = header.readLiteral(8);
        }
    }

    /** Parses segment feature updates and the three optional segment-map probabilities. */
    private void parseSegmentationHeader() {
        if (header.readBit(128) == 0) {
            return;
        }
        updateSegmentMap = header.readBit(128) != 0;
        if (header.readBit(128) != 0) {
            header.readBit(128); // segment_feature_mode
            for (int segment = 0; segment < 4; segment++) {
                if (header.readBit(128) != 0) {
                    header.readSigned(7);
                }
            }
            for (int segment = 0; segment < 4; segment++) {
                if (header.readBit(128) != 0) {
                    header.readSigned(6);
                }
            }
        }
        if (updateSegmentMap) {
            for (int index = 0; index < segmentProbs.length; index++) {
                if (header.readBit(128) != 0) {
                    segmentProbs[index] = header.readLiteral(8);
                }
            }
        }
    }

    /** Parses filter type, level, sharpness, and all optional reference/mode deltas. */
    private void parseLoopFilterHeader() {
        header.readBit(128); // filter_type
        header.readLiteral(6);
        header.readLiteral(3);
        if (header.readBit(128) != 0 && header.readBit(128) != 0) {
            for (int index = 0; index < 8; index++) {
                if (header.readBit(128) != 0) {
                    header.readSigned(6);
                }
            }
        }
    }

    /**
     * Reads the raw 24-bit little-endian size prefixes following Partition 0 and proves that every
     * declared token partition fits exactly inside the remaining VP8 chunk bytes.
     */
    private void parseTokenPartitionBounds() {
        int prefixBytes = (partitionCount - 1) * 3;
        if (prefixBytes > tokenRegionSize) {
            throw error("token partition size prefixes are truncated");
        }
        partitionStarts = new int[partitionCount];
        partitionSizes = new int[partitionCount];
        int sizePosition = tokenRegionStart;
        int partitionPosition = tokenRegionStart + prefixBytes;
        int remaining = tokenRegionSize - prefixBytes;
        for (int index = 0; index < partitionCount - 1; index++) {
            int size = readUInt24LE(data, sizePosition);
            sizePosition += 3;
            if (size > remaining) {
                throw error("token partition exceeds the VP8 chunk bounds");
            }
            partitionStarts[index] = partitionPosition;
            partitionSizes[index] = size;
            partitionPosition += size;
            remaining -= size;
        }
        partitionStarts[partitionCount - 1] = partitionPosition;
        partitionSizes[partitionCount - 1] = remaining;
    }

    /** Applies every conditional 8-bit coefficient probability update in RFC tree order. */
    private void parseCoeffProbabilityUpdates() {
        for (int index = 0; index < COEFF_PROBABILITY_COUNT; index++) {
            if (header.readBit(COEFF_UPDATE_PROBS[index] & 0xFF) != 0) {
                coeffProbs[index] = (byte) header.readLiteral(8);
            }
        }
    }

    /** Decodes every Partition 0 macroblock prediction record in raster order. */
    private void parseMacroblockModes() {
        int macroblockCount = Math.multiplyExact(mbCols, mbRows);
        yModes = new int[macroblockCount];
        skipped = new boolean[macroblockCount];
        int[] aboveBmodes = new int[Math.multiplyExact(mbCols, 4)];
        int[] leftBmodes = new int[4];
        int[] subblockModes = new int[16];

        for (int row = 0; row < mbRows; row++) {
            Arrays.fill(leftBmodes, 0);
            for (int column = 0; column < mbCols; column++) {
                int macroblock = row * mbCols + column;
                if (updateSegmentMap) {
                    readSegmentId();
                }
                skipped[macroblock] = mbNoSkipCoeff
                        && header.readBit(probSkipFalse) != 0;
                int yMode = header.readTree(KF_YMODE_TREE, KF_YMODE_PROBS, 0, 0);
                yModes[macroblock] = yMode;
                if (yMode == B_PRED) {
                    parseSubblockModes(column, aboveBmodes, leftBmodes, subblockModes);
                } else {
                    int bMode = YMODE_TO_BMODE[yMode];
                    Arrays.fill(leftBmodes, bMode);
                    Arrays.fill(aboveBmodes, column * 4, column * 4 + 4, bMode);
                }
                header.readTree(UV_MODE_TREE, UV_MODE_PROBS, 0, 0);
            }
        }
    }

    /** Reads one segment id using the segment map's three-context boolean tree. */
    private int readSegmentId() {
        if (header.readBit(segmentProbs[0]) == 0) {
            return header.readBit(segmentProbs[1]);
        }
        return header.readBit(segmentProbs[2]) + 2;
    }

    /** Decodes all 16 contextual 4x4 luma modes and advances above/left mode predictors. */
    private void parseSubblockModes(
            int column,
            int[] aboveBmodes,
            int[] leftBmodes,
            int[] subblockModes) {
        for (int index = 0; index < 16; index++) {
            int above = index < 4
                    ? aboveBmodes[column * 4 + index]
                    : subblockModes[index - 4];
            int left = index % 4 == 0
                    ? leftBmodes[index / 4]
                    : subblockModes[index - 1];
            int probabilityOffset = (above * 10 + left) * 9;
            subblockModes[index] = header.readTree(
                    BMODE_TREE, KF_BMODE_PROBS, probabilityOffset, 0);
        }
        for (int index = 0; index < 4; index++) {
            aboveBmodes[column * 4 + index] = subblockModes[12 + index];
            leftBmodes[index] = subblockModes[index * 4 + 3];
        }
    }

    /** Reads one bounded unsigned 24-bit little-endian partition size. */
    private static int readUInt24LE(byte[] data, int offset) {
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16);
    }

    /** Builds a safe validation error without including attachment bytes. */
    private static JaException error(String detail) {
        return JaException.invalidAttachment("WebP VP8 " + detail);
    }
}
