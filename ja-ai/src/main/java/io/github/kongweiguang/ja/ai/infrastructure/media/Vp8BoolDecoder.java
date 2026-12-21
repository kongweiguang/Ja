/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.media;

import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Bounded RFC 6386 section 7 boolean arithmetic decoder.
 *
 * <p>The decoder never reads outside its assigned partition. This is intentionally stricter than
 * decoders that pad an exhausted partition indefinitely with zero bytes: a validation failure must
 * not be hidden by fabricated input.
 *
 * @author kongweiguang
 */
final class Vp8BoolDecoder {
    private final byte[] data;
    private final int start;
    private final int end;
    private int position;
    private int range = 255;
    private int value;
    private int bitCount;

    /**
     * Creates a decoder over one exact byte range, accepting an empty range only until a bit is
     * requested so unused token partitions do not cause spurious allocations or reads.
     */
    Vp8BoolDecoder(byte[] data, int start, int size) {
        if (size < 0 || start < 0 || (long) start + size > data.length) {
            throw error("boolean partition is outside the VP8 chunk");
        }
        this.data = data;
        this.start = start;
        this.end = start + size;
        this.position = start;
        if (size > 0) {
            int first = data[start] & 0xFF;
            if (first == 0xFF) {
                throw error("boolean partition has an invalid initial value");
            }
            value = first << 8;
            position++;
            if (size > 1) {
                value |= data[start + 1] & 0xFF;
                position++;
            }
        }
    }

    /** Reads one boolean-coded bit with the supplied zero-probability byte. */
    int readBit(int probability) {
        if (position == start && end == start) {
            throw error("boolean partition is empty");
        }
        int split = 1 + (((range - 1) * probability) >> 8);
        int bigSplit = split << 8;
        int bit;
        if (value >= bigSplit) {
            range -= split;
            value -= bigSplit;
            bit = 1;
        } else {
            range = split;
            bit = 0;
        }
        while (range < 128) {
            range <<= 1;
            value <<= 1;
            bitCount++;
            if (bitCount == 8) {
                bitCount = 0;
                value |= nextByte();
            }
        }
        return bit;
    }

    /**
     * Walks an RFC 6386 section 8 tree from its root, or from node 2 when coefficient EOB is
     * forbidden after a zero. Probability entries correspond to half the current tree index.
     */
    int readTree(int[] tree, byte[] probabilities, int probabilityOffset, int startNode) {
        int node = startNode;
        while (true) {
            int probability = probabilities[probabilityOffset + (node >> 1)] & 0xFF;
            node = tree[node + readBit(probability)];
            if (node <= 0) {
                return -node;
            }
        }
    }

    /**
     * Reads an unsigned literal most-significant bit first, as required by RFC 6386 section 7.3.
     * LSB-first assembly desynchronizes every multi-bit header field and probability update.
     */
    int readLiteral(int bits) {
        if (bits < 0 || bits > 24) {
            throw new IllegalArgumentException("VP8 literal width is outside the supported range");
        }
        int value = 0;
        for (int index = 0; index < bits; index++) {
            value = (value << 1) | readBit(128);
        }
        return value;
    }

    /** Reads a sign-magnitude literal used by segmentation, filter, and quantizer deltas. */
    int readSigned(int bits) {
        int value = readLiteral(bits);
        return readBit(128) != 0 ? -value : value;
    }

    /** Returns the next bounded byte or rejects the partition instead of padding it with zero. */
    private int nextByte() {
        if (position >= end) {
            throw error("boolean partition is truncated");
        }
        return data[position++] & 0xFF;
    }

    /** Builds a safe validation error without including any attachment bytes. */
    private static JaException error(String detail) {
        return JaException.invalidAttachment("WebP VP8 " + detail);
    }
}
