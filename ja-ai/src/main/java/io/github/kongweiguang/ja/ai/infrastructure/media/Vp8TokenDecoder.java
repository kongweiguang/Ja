/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.media;

import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.B_PRED;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.CATEGORY_BASE;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.CATEGORY_PROBS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.COEFF_BANDS;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.COEFF_TREE;
import static io.github.kongweiguang.ja.ai.infrastructure.media.Vp8Probabilities.DCT_EOB;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Arrays;

/**
 * Bounded RFC 6386 residual-token decoder with cross-macroblock coefficient contexts.
 *
 * @author kongweiguang
 */
final class Vp8TokenDecoder {
    private final byte[] data;
    private final int[] partitionStarts;
    private final int[] partitionSizes;
    private final byte[] coeffProbs;
    private final int mbCols;
    private final int mbRows;
    private final int[] yModes;
    private final boolean[] skipped;

    private final boolean[] aboveY2;
    private final boolean[] aboveY;
    private final boolean[] aboveU;
    private final boolean[] aboveV;
    private boolean leftY2;
    private final boolean[] leftY = new boolean[4];
    private final boolean[] leftU = new boolean[2];
    private final boolean[] leftV = new boolean[2];

    /** Creates validation-scoped token state from the completed keyframe header and mode partition. */
    private Vp8TokenDecoder(
            byte[] data,
            int[] partitionStarts,
            int[] partitionSizes,
            byte[] coeffProbs,
            int mbCols,
            int mbRows,
            int[] yModes,
            boolean[] skipped) {
        this.data = data;
        this.partitionStarts = partitionStarts;
        this.partitionSizes = partitionSizes;
        this.coeffProbs = coeffProbs.clone();
        this.mbCols = mbCols;
        this.mbRows = mbRows;
        this.yModes = yModes;
        this.skipped = skipped;
        this.aboveY2 = new boolean[mbCols];
        this.aboveY = new boolean[Math.multiplyExact(mbCols, 4)];
        this.aboveU = new boolean[Math.multiplyExact(mbCols, 2)];
        this.aboveV = new boolean[Math.multiplyExact(mbCols, 2)];
    }

    /** Decodes every residual token using the exact partition selected by each macroblock row. */
    static void decode(
            byte[] data,
            int[] partitionStarts,
            int[] partitionSizes,
            byte[] coeffProbs,
            int mbCols,
            int mbRows,
            int[] yModes,
            boolean[] skipped) {
        new Vp8TokenDecoder(
                data, partitionStarts, partitionSizes, coeffProbs,
                mbCols, mbRows, yModes, skipped).decodePartitions();
    }

    /** Creates one bounded boolean reader per token partition and decodes rows in raster order. */
    private void decodePartitions() {
        Vp8BoolDecoder[] tokenDecoders = new Vp8BoolDecoder[partitionStarts.length];
        for (int index = 0; index < partitionStarts.length; index++) {
            tokenDecoders[index] = new Vp8BoolDecoder(
                    data, partitionStarts[index], partitionSizes[index]);
        }
        for (int row = 0; row < mbRows; row++) {
            resetTokenRow();
            Vp8BoolDecoder tokens = tokenDecoders[row % partitionStarts.length];
            for (int column = 0; column < mbCols; column++) {
                int macroblock = row * mbCols + column;
                if (skipped[macroblock]) {
                    skipMacroblockTokens(column, yModes[macroblock] != B_PRED);
                } else {
                    decodeMacroblockTokens(tokens, column, yModes[macroblock]);
                }
            }
        }
    }

    /** Clears left-edge coefficient predictors at each macroblock row while retaining above rows. */
    private void resetTokenRow() {
        leftY2 = false;
        Arrays.fill(leftY, false);
        Arrays.fill(leftU, false);
        Arrays.fill(leftV, false);
    }

    /** Applies the coefficient-context state transitions required for a skipped macroblock. */
    private void skipMacroblockTokens(int column, boolean hasY2) {
        if (hasY2) {
            aboveY2[column] = false;
            leftY2 = false;
        }
        Arrays.fill(aboveY, column * 4, column * 4 + 4, false);
        Arrays.fill(aboveU, column * 2, column * 2 + 2, false);
        Arrays.fill(aboveV, column * 2, column * 2 + 2, false);
        Arrays.fill(leftY, false);
        Arrays.fill(leftU, false);
        Arrays.fill(leftV, false);
    }

    /** Decodes Y2/Y/U/V residue records for one non-skipped macroblock. */
    private void decodeMacroblockTokens(Vp8BoolDecoder tokens, int column, int yMode) {
        if (yMode != B_PRED) {
            int context = booleanContext(aboveY2[column], leftY2);
            boolean hasCoeffs = decodeBlock(tokens, 1, 0, context);
            aboveY2[column] = hasCoeffs;
            leftY2 = hasCoeffs;
        }
        decodeLumaTokens(tokens, column, yMode != B_PRED);
        decodeChromaTokens(tokens, column, aboveU, leftU);
        decodeChromaTokens(tokens, column, aboveV, leftV);
    }

    /** Decodes the 16 raster-ordered luma blocks and updates their neighbor contexts. */
    private void decodeLumaTokens(Vp8BoolDecoder tokens, int column, boolean hasY2) {
        int plane = hasY2 ? 0 : 3;
        int firstCoeff = hasY2 ? 1 : 0;
        boolean[] blocks = new boolean[16];
        for (int index = 0; index < 16; index++) {
            boolean above = index < 4
                    ? aboveY[column * 4 + index]
                    : blocks[index - 4];
            boolean left = index % 4 == 0
                    ? leftY[index / 4]
                    : blocks[index - 1];
            blocks[index] = decodeBlock(
                    tokens, plane, firstCoeff, booleanContext(above, left));
        }
        for (int index = 0; index < 4; index++) {
            aboveY[column * 4 + index] = blocks[12 + index];
            leftY[index] = blocks[index * 4 + 3];
        }
    }

    /** Decodes one 2x2 chroma plane and updates its above and left non-zero predictors. */
    private void decodeChromaTokens(
            Vp8BoolDecoder tokens,
            int column,
            boolean[] above,
            boolean[] left) {
        boolean[] blocks = new boolean[4];
        for (int index = 0; index < 4; index++) {
            boolean aboveBlock = index < 2
                    ? above[column * 2 + index]
                    : blocks[index - 2];
            boolean leftBlock = index % 2 == 0
                    ? left[index / 2]
                    : blocks[index - 1];
            blocks[index] = decodeBlock(
                    tokens, 2, 0, booleanContext(aboveBlock, leftBlock));
        }
        for (int index = 0; index < 2; index++) {
            above[column * 2 + index] = blocks[2 + index];
            left[index] = blocks[index * 2 + 1];
        }
    }

    /**
     * Traverses one complete 4x4 coefficient record, including EOB, zero run, category extra bits,
     * and sign bits. Only syntax and context state are retained; pixel reconstruction is unnecessary.
     */
    private boolean decodeBlock(
            Vp8BoolDecoder tokens,
            int plane,
            int firstCoeff,
            int initialContext) {
        int context = initialContext;
        boolean previousWasZero = false;
        boolean hasCoeffs = false;
        for (int coefficient = firstCoeff; coefficient < 16; coefficient++) {
            int probabilityOffset = coeffProbabilityOffset(
                    plane, COEFF_BANDS[coefficient], context);
            int token = tokens.readTree(
                    COEFF_TREE, coeffProbs, probabilityOffset, previousWasZero ? 2 : 0);
            if (token == DCT_EOB) {
                break;
            }
            if (token == 0) {
                context = 0;
                previousWasZero = true;
                continue;
            }
            int absoluteValue = readCoefficientValue(tokens, token);
            tokens.readBit(128); // coefficient sign
            hasCoeffs = true;
            context = absoluteValue == 1 ? 1 : 2;
            previousWasZero = false;
        }
        return hasCoeffs;
    }

    /** Reads a direct coefficient magnitude or the fixed-probability extra bits for categories 1-6. */
    private static int readCoefficientValue(Vp8BoolDecoder tokens, int token) {
        if (token >= 1 && token <= 4) {
            return token;
        }
        int category = token - 5;
        if (category < 0 || category >= CATEGORY_BASE.length) {
            throw error("coefficient token is invalid");
        }
        int value = 0;
        for (int probability : CATEGORY_PROBS[category]) {
            value = (value << 1) | tokens.readBit(probability);
        }
        return CATEGORY_BASE[category] + value;
    }

    /** Returns the flattened coefficient probability offset for plane, band, and context. */
    private static int coeffProbabilityOffset(int plane, int band, int context) {
        return ((plane * 8 + band) * 3 + context) * 11;
    }

    /** Converts two neighbor non-zero flags to the RFC coefficient context value zero through two. */
    private static int booleanContext(boolean above, boolean left) {
        return (above ? 1 : 0) + (left ? 1 : 0);
    }

    /** Builds a safe validation error without including attachment bytes. */
    private static JaException error(String detail) {
        return JaException.invalidAttachment("WebP VP8 " + detail);
    }
}
