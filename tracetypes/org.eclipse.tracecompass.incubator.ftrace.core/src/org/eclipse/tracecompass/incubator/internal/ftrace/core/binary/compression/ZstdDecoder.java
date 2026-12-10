/*******************************************************************************
 * Copyright (c) 2026 Ericsson
 *
 * All rights reserved. This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0 which
 * accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/

package org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.compression;

import java.io.IOException;
import java.util.Arrays;

/**
 * A minimal, dependency-free Zstandard (RFC 8878) decompressor. It is used to
 * read the compressed sections of version 7 binary FTrace (trace-cmd) files.
 *
 * It supports regular and skippable frames, raw/RLE/compressed blocks, Huffman
 * and FSE coded data and repeat offsets. It does not support dictionaries and
 * it does not verify content checksums.
 *
 * The decoder works on in-memory buffers; the caller must know the size of
 * the decompressed data (trace-cmd stores it next to each compressed chunk).
 *
 * @author Matthew Khouzam
 */
public final class ZstdDecoder {

    private static final int FRAME_MAGIC = 0xFD2FB528;
    private static final int SKIPPABLE_MAGIC_MASK = 0xFFFFFFF0;
    private static final int SKIPPABLE_MAGIC = 0x184D2A50;

    private static final int BLOCK_RAW = 0;
    private static final int BLOCK_RLE = 1;
    private static final int BLOCK_COMPRESSED = 2;

    private static final int LITERALS_RAW = 0;
    private static final int LITERALS_RLE = 1;
    private static final int LITERALS_COMPRESSED = 2;
    private static final int LITERALS_TREELESS = 3;

    private static final int MODE_PREDEFINED = 0;
    private static final int MODE_RLE = 1;
    private static final int MODE_FSE = 2;
    private static final int MODE_REPEAT = 3;

    private static final int MAX_HUFFMAN_BITS = 11;
    private static final int MAX_FSE_LOG = 9;

    private static final short[] LL_DEFAULT = { 4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1 };
    private static final short[] ML_DEFAULT = { 1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1 };
    private static final short[] OF_DEFAULT = { 1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1 };

    private static final int[] LL_BASE = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40, 48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536 };
    private static final int[] LL_BITS = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
    private static final int[] ML_BASE = { 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539 };
    private static final int[] ML_BITS = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };

    private final byte[] fSrc;
    private final byte[] fDst;
    private int fDstPos;

    // Per-frame state
    private final int[] fRepeat = new int[3];
    private HuffmanTable fHuffman;
    private FseTable fLlTable;
    private FseTable fOfTable;
    private FseTable fMlTable;
    private byte[] fLiterals = new byte[0];

    private ZstdDecoder(byte[] src, byte[] dst) {
        fSrc = src;
        fDst = dst;
    }

    /**
     * Decompress one or more concatenated Zstandard frames.
     *
     * @param src
     *            The buffer containing the compressed data
     * @param offset
     *            The offset of the compressed data in the buffer
     * @param length
     *            The length of the compressed data
     * @param decompressedSize
     *            The exact size of the decompressed data
     * @return A new array of decompressedSize bytes
     * @throws IOException
     *             If the data is corrupted, unsupported or does not decompress
     *             to exactly the expected size
     */
    public static byte[] decompress(byte[] src, int offset, int length, int decompressedSize) throws IOException {
        byte[] dst = new byte[decompressedSize];
        byte[] data = src;
        if (offset != 0 || length != src.length) {
            data = new byte[length];
            System.arraycopy(src, offset, data, 0, length);
        }
        ZstdDecoder decoder = new ZstdDecoder(data, dst);
        try {
            decoder.decode();
        } catch (ArrayIndexOutOfBoundsException | NegativeArraySizeException e) {
            throw new IOException("Corrupted zstd data", e); //$NON-NLS-1$
        }
        if (decoder.fDstPos != decompressedSize) {
            throw new IOException("Unexpected zstd decompressed size: " + decoder.fDstPos + " instead of " + decompressedSize); //$NON-NLS-1$ //$NON-NLS-2$
        }
        return dst;
    }

    private void decode() throws IOException {
        int pos = 0;
        while (pos < fSrc.length) {
            int magic = readLE32(fSrc, pos);
            if ((magic & SKIPPABLE_MAGIC_MASK) == SKIPPABLE_MAGIC) {
                pos += 8 + readLE32(fSrc, pos + 4);
            } else if (magic == FRAME_MAGIC) {
                pos = decodeFrame(pos + 4);
            } else {
                throw new IOException("Invalid zstd magic number"); //$NON-NLS-1$
            }
        }
    }

    private int decodeFrame(int start) throws IOException {
        int pos = start;
        int descriptor = fSrc[pos++] & 0xFF;
        int fcsFlag = descriptor >> 6;
        boolean singleSegment = (descriptor & 0x20) != 0;
        boolean checksum = (descriptor & 0x04) != 0;
        int dictFlag = descriptor & 0x03;
        if ((descriptor & 0x08) != 0) {
            throw new IOException("Reserved zstd bit set"); //$NON-NLS-1$
        }
        if (!singleSegment) {
            pos++; // Window descriptor, the whole output is the window
        }
        if (dictFlag != 0) {
            throw new IOException("Zstd dictionaries are not supported"); //$NON-NLS-1$
        }
        int fcsSize = fcsFlag == 0 ? (singleSegment ? 1 : 0) : (1 << fcsFlag);
        pos += fcsSize;

        fRepeat[0] = 1;
        fRepeat[1] = 4;
        fRepeat[2] = 8;
        fHuffman = null;
        fLlTable = null;
        fOfTable = null;
        fMlTable = null;

        boolean last;
        do {
            int header = (fSrc[pos] & 0xFF) | ((fSrc[pos + 1] & 0xFF) << 8) | ((fSrc[pos + 2] & 0xFF) << 16);
            pos += 3;
            last = (header & 1) != 0;
            int type = (header >> 1) & 3;
            int size = header >>> 3;
            switch (type) {
            case BLOCK_RAW:
                System.arraycopy(fSrc, pos, fDst, fDstPos, size);
                fDstPos += size;
                pos += size;
                break;
            case BLOCK_RLE:
                Arrays.fill(fDst, fDstPos, fDstPos + size, fSrc[pos]);
                fDstPos += size;
                pos++;
                break;
            case BLOCK_COMPRESSED:
                decodeCompressedBlock(pos, size);
                pos += size;
                break;
            default:
                throw new IOException("Reserved zstd block type"); //$NON-NLS-1$
            }
        } while (!last);
        if (checksum) {
            pos += 4;
        }
        return pos;
    }

    // ------------------------------------------------------------------
    // Compressed blocks
    // ------------------------------------------------------------------

    private void decodeCompressedBlock(int start, int size) throws IOException {
        int end = start + size;
        int pos = decodeLiterals(start, end);
        decodeSequences(pos, end);
    }

    private int decodeLiterals(int start, int blockEnd) throws IOException {
        int pos = start;
        int b0 = fSrc[pos] & 0xFF;
        int type = b0 & 3;
        int sizeFormat = (b0 >> 2) & 3;

        if (type == LITERALS_RAW || type == LITERALS_RLE) {
            int regen;
            switch (sizeFormat) {
            case 1:
                regen = (b0 >> 4) | ((fSrc[pos + 1] & 0xFF) << 4);
                pos += 2;
                break;
            case 3:
                regen = (b0 >> 4) | ((fSrc[pos + 1] & 0xFF) << 4) | ((fSrc[pos + 2] & 0xFF) << 12);
                pos += 3;
                break;
            default:
                regen = b0 >> 3;
                pos += 1;
                break;
            }
            fLiterals = new byte[regen];
            if (type == LITERALS_RAW) {
                System.arraycopy(fSrc, pos, fLiterals, 0, regen);
                pos += regen;
            } else {
                Arrays.fill(fLiterals, fSrc[pos]);
                pos++;
            }
            return pos;
        }

        // Compressed or treeless
        int regen;
        int comp;
        boolean fourStreams = sizeFormat != 0;
        long h;
        switch (sizeFormat) {
        case 2:
            h = readLE(fSrc, pos, 4);
            regen = (int) ((h >> 4) & 0x3FFF);
            comp = (int) ((h >> 18) & 0x3FFF);
            pos += 4;
            break;
        case 3:
            h = readLE(fSrc, pos, 5);
            regen = (int) ((h >> 4) & 0x3FFFF);
            comp = (int) ((h >> 22) & 0x3FFFF);
            pos += 5;
            break;
        default:
            h = readLE(fSrc, pos, 3);
            regen = (int) ((h >> 4) & 0x3FF);
            comp = (int) ((h >> 14) & 0x3FF);
            pos += 3;
            break;
        }
        int litEnd = pos + comp;
        if (litEnd > blockEnd) {
            throw new IOException("Zstd literals overflow the block"); //$NON-NLS-1$
        }
        if (type == LITERALS_COMPRESSED) {
            HuffmanTable table = new HuffmanTable();
            pos = table.read(fSrc, pos);
            fHuffman = table;
        } else if (type == LITERALS_TREELESS && fHuffman == null) {
            throw new IOException("Zstd treeless literals without a previous Huffman table"); //$NON-NLS-1$
        }
        fLiterals = new byte[regen];
        if (!fourStreams) {
            fHuffman.decodeStream(fSrc, pos, litEnd, fLiterals, 0, regen);
        } else {
            int s1 = (fSrc[pos] & 0xFF) | ((fSrc[pos + 1] & 0xFF) << 8);
            int s2 = (fSrc[pos + 2] & 0xFF) | ((fSrc[pos + 3] & 0xFF) << 8);
            int s3 = (fSrc[pos + 4] & 0xFF) | ((fSrc[pos + 5] & 0xFF) << 8);
            pos += 6;
            int seg = (regen + 3) / 4;
            int p1 = pos;
            int p2 = p1 + s1;
            int p3 = p2 + s2;
            int p4 = p3 + s3;
            if (p4 > litEnd) {
                throw new IOException("Invalid zstd literal stream sizes"); //$NON-NLS-1$
            }
            fHuffman.decodeStream(fSrc, p1, p2, fLiterals, 0, seg);
            fHuffman.decodeStream(fSrc, p2, p3, fLiterals, seg, seg);
            fHuffman.decodeStream(fSrc, p3, p4, fLiterals, 2 * seg, seg);
            fHuffman.decodeStream(fSrc, p4, litEnd, fLiterals, 3 * seg, regen - 3 * seg);
        }
        return litEnd;
    }

    private void decodeSequences(int start, int end) throws IOException {
        int pos = start;
        int nbSeq = fSrc[pos++] & 0xFF;
        if (nbSeq == 0) {
            copyLiterals(0, fLiterals.length);
            return;
        }
        if (nbSeq >= 128) {
            if (nbSeq < 255) {
                nbSeq = ((nbSeq - 128) << 8) + (fSrc[pos++] & 0xFF);
            } else {
                nbSeq = (fSrc[pos] & 0xFF) + ((fSrc[pos + 1] & 0xFF) << 8) + 0x7F00;
                pos += 2;
            }
        }
        int modes = fSrc[pos++] & 0xFF;

        int[] posHolder = { pos };
        fLlTable = readTable((modes >> 6) & 3, LL_DEFAULT, 6, 35, fLlTable, posHolder);
        fOfTable = readTable((modes >> 4) & 3, OF_DEFAULT, 5, 31, fOfTable, posHolder);
        fMlTable = readTable((modes >> 2) & 3, ML_DEFAULT, 6, 52, fMlTable, posHolder);
        pos = posHolder[0];

        ReverseBitReader in = new ReverseBitReader(fSrc, pos, end);
        int llState = fLlTable.initState(in);
        int ofState = fOfTable.initState(in);
        int mlState = fMlTable.initState(in);

        int litPos = 0;
        for (int i = 0; i < nbSeq; i++) {
            int ofCode = fOfTable.symbol[ofState];
            int mlCode = fMlTable.symbol[mlState];
            int llCode = fLlTable.symbol[llState];
            if (mlCode >= ML_BASE.length || llCode >= LL_BASE.length || ofCode > 31) {
                throw new IOException("Invalid zstd sequence code"); //$NON-NLS-1$
            }

            int offsetValue = (int) ((1L << ofCode) + in.read(ofCode));
            int matchLength = ML_BASE[mlCode] + (int) in.read(ML_BITS[mlCode]);
            int literalLength = LL_BASE[llCode] + (int) in.read(LL_BITS[llCode]);

            int offset = resolveOffset(offsetValue, literalLength);

            if (litPos + literalLength > fLiterals.length) {
                throw new IOException("Zstd sequence overflows the literals"); //$NON-NLS-1$
            }
            copyLiterals(litPos, literalLength);
            litPos += literalLength;

            if (offset > fDstPos || offset <= 0) {
                throw new IOException("Invalid zstd match offset"); //$NON-NLS-1$
            }
            int from = fDstPos - offset;
            if (offset >= matchLength) {
                System.arraycopy(fDst, from, fDst, fDstPos, matchLength);
                fDstPos += matchLength;
            } else {
                for (int j = 0; j < matchLength; j++) {
                    fDst[fDstPos++] = fDst[from++];
                }
            }

            if (i < nbSeq - 1) {
                llState = fLlTable.nextState(llState, in);
                mlState = fMlTable.nextState(mlState, in);
                ofState = fOfTable.nextState(ofState, in);
            }
        }
        copyLiterals(litPos, fLiterals.length - litPos);
    }

    private void copyLiterals(int from, int count) throws IOException {
        if (fDstPos + count > fDst.length) {
            throw new IOException("Zstd output overflow"); //$NON-NLS-1$
        }
        System.arraycopy(fLiterals, from, fDst, fDstPos, count);
        fDstPos += count;
    }

    private int resolveOffset(int offsetValue, int literalLength) throws IOException {
        int offset;
        if (offsetValue > 3) {
            offset = offsetValue - 3;
        } else {
            int index = offsetValue - 1;
            if (literalLength == 0) {
                index++;
            }
            if (index == 0) {
                return fRepeat[0];
            }
            offset = index == 3 ? fRepeat[0] - 1 : fRepeat[index];
            if (offset <= 0) {
                throw new IOException("Invalid zstd repeat offset"); //$NON-NLS-1$
            }
            if (index == 1) {
                fRepeat[1] = fRepeat[0];
                fRepeat[0] = offset;
                return offset;
            }
        }
        fRepeat[2] = fRepeat[1];
        fRepeat[1] = fRepeat[0];
        fRepeat[0] = offset;
        return offset;
    }

    private FseTable readTable(int mode, short[] defaults, int defaultLog, int maxSymbol, FseTable previous, int[] pos) throws IOException {
        switch (mode) {
        case MODE_PREDEFINED:
            return FseTable.build(defaults, defaultLog);
        case MODE_RLE:
            return FseTable.rle(fSrc[pos[0]++] & 0xFF);
        case MODE_FSE:
            return FseTable.read(fSrc, pos, maxSymbol, MAX_FSE_LOG);
        case MODE_REPEAT:
            if (previous == null) {
                throw new IOException("Zstd repeat table without previous table"); //$NON-NLS-1$
            }
            return previous;
        default:
            throw new IOException("Invalid zstd table mode"); //$NON-NLS-1$
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static int readLE32(byte[] b, int pos) {
        return (b[pos] & 0xFF) | ((b[pos + 1] & 0xFF) << 8) | ((b[pos + 2] & 0xFF) << 16) | ((b[pos + 3] & 0xFF) << 24);
    }

    private static long readLE(byte[] b, int pos, int bytes) {
        long v = 0;
        for (int i = 0; i < bytes; i++) {
            v |= (long) (b[pos + i] & 0xFF) << (8 * i);
        }
        return v;
    }

    /**
     * Reads bits backwards, as done by all zstd entropy coded streams. The
     * highest set bit of the last byte is a sentinel. Reading past the
     * beginning of the stream yields zeroes.
     */
    private static final class ReverseBitReader {
        private final byte[] fBuf;
        private final int fStart;
        private int fPtr;
        private long fContainer;
        private int fAvail;
        private int fOverRead;

        ReverseBitReader(byte[] buf, int start, int end) throws IOException {
            fBuf = buf;
            fStart = start;
            if (end <= start) {
                throw new IOException("Empty zstd bitstream"); //$NON-NLS-1$
            }
            int last = buf[end - 1] & 0xFF;
            if (last == 0) {
                throw new IOException("Zstd bitstream without end mark"); //$NON-NLS-1$
            }
            int highest = 31 - Integer.numberOfLeadingZeros(last);
            fAvail = highest;
            fContainer = last & ((1 << highest) - 1);
            fPtr = end - 2;
        }

        private void refill() {
            while (fAvail <= 56 && fPtr >= fStart) {
                fContainer = (fContainer << 8) | (fBuf[fPtr--] & 0xFF);
                fAvail += 8;
            }
        }

        long peek(int n) {
            if (n == 0) {
                return 0;
            }
            refill();
            long mask = (1L << n) - 1;
            if (fAvail >= n) {
                return (fContainer >>> (fAvail - n)) & mask;
            }
            return (fContainer << (n - fAvail)) & mask;
        }

        void skip(int n) {
            if (n <= fAvail) {
                fAvail -= n;
            } else {
                fOverRead += n - fAvail;
                fAvail = 0;
            }
        }

        long read(int n) {
            long v = peek(n);
            skip(n);
            return v;
        }

        boolean overflowed() {
            return fOverRead > 0;
        }
    }

    /**
     * Reads bits forwards, used for FSE table descriptions.
     */
    private static final class ForwardBitReader {
        private final byte[] fBuf;
        private final int fStart;
        private int fBitPos;

        ForwardBitReader(byte[] buf, int start) {
            fBuf = buf;
            fStart = start;
        }

        int read(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int byteIdx = fStart + (fBitPos >> 3);
                int bit = byteIdx < fBuf.length ? (fBuf[byteIdx] >> (fBitPos & 7)) & 1 : 0;
                v |= bit << i;
                fBitPos++;
            }
            return v;
        }

        int bytesUsed() {
            return (fBitPos + 7) >> 3;
        }
    }

    /**
     * A Finite State Entropy decoding table.
     */
    private static final class FseTable {
        int accuracyLog;
        int[] symbol;
        int[] nbBits;
        int[] baseline;

        static FseTable rle(int sym) {
            FseTable t = new FseTable();
            t.accuracyLog = 0;
            t.symbol = new int[] { sym };
            t.nbBits = new int[] { 0 };
            t.baseline = new int[] { 0 };
            return t;
        }

        /**
         * Read a table description at pos[0] and advance pos[0] past it.
         */
        static FseTable read(byte[] src, int[] pos, int maxSymbol, int maxLog) throws IOException {
            ForwardBitReader br = new ForwardBitReader(src, pos[0]);
            int accLog = br.read(4) + 5;
            if (accLog > maxLog) {
                throw new IOException("Zstd FSE accuracy log too large"); //$NON-NLS-1$
            }
            short[] counts = new short[maxSymbol + 1];
            int remaining = (1 << accLog) + 1;
            int threshold = 1 << accLog;
            int nbBits = accLog + 1;
            int sym = 0;
            boolean previousZero = false;
            while (remaining > 1 && sym <= maxSymbol) {
                if (previousZero) {
                    int repeat;
                    do {
                        repeat = br.read(2);
                        sym += repeat;
                    } while (repeat == 3);
                    if (sym > maxSymbol) {
                        throw new IOException("Zstd FSE symbol overflow"); //$NON-NLS-1$
                    }
                }
                int max = (2 * threshold - 1) - remaining;
                int count;
                int low = br.read(nbBits - 1);
                if (low < max) {
                    count = low;
                } else {
                    count = low | (br.read(1) << (nbBits - 1));
                    if (count >= threshold) {
                        count -= max;
                    }
                }
                count--;
                remaining -= count < 0 ? -count : count;
                counts[sym++] = (short) count;
                previousZero = count == 0;
                while (remaining < threshold) {
                    nbBits--;
                    threshold >>= 1;
                }
            }
            if (remaining != 1) {
                throw new IOException("Corrupted zstd FSE table"); //$NON-NLS-1$
            }
            pos[0] += br.bytesUsed();
            short[] used = new short[sym];
            System.arraycopy(counts, 0, used, 0, sym);
            return build(used, accLog);
        }

        static FseTable build(short[] counts, int accLog) throws IOException {
            int size = 1 << accLog;
            FseTable t = new FseTable();
            t.accuracyLog = accLog;
            t.symbol = new int[size];
            t.nbBits = new int[size];
            t.baseline = new int[size];
            int[] next = new int[counts.length];

            int high = size - 1;
            for (int s = 0; s < counts.length; s++) {
                if (counts[s] == -1) {
                    t.symbol[high--] = s;
                    next[s] = 1;
                } else {
                    next[s] = counts[s];
                }
            }
            int step = (size >> 1) + (size >> 3) + 3;
            int mask = size - 1;
            int p = 0;
            for (int s = 0; s < counts.length; s++) {
                for (int i = 0; i < counts[s]; i++) {
                    t.symbol[p] = s;
                    do {
                        p = (p + step) & mask;
                    } while (p > high);
                }
            }
            if (p != 0) {
                throw new IOException("Corrupted zstd FSE distribution"); //$NON-NLS-1$
            }
            for (int u = 0; u < size; u++) {
                int s = t.symbol[u];
                int ns = next[s]++;
                int bits = accLog - (31 - Integer.numberOfLeadingZeros(ns));
                t.nbBits[u] = bits;
                t.baseline[u] = (ns << bits) - size;
            }
            return t;
        }

        int initState(ReverseBitReader in) {
            return (int) in.read(accuracyLog);
        }

        int nextState(int state, ReverseBitReader in) {
            return baseline[state] + (int) in.read(nbBits[state]);
        }
    }

    /**
     * A Huffman decoding table for literals.
     */
    private static final class HuffmanTable {
        private int fMaxBits;
        private byte[] fSymbols;
        private byte[] fLengths;

        /**
         * Read the tree description at pos.
         *
         * @return the position following the tree description
         */
        int read(byte[] src, int start) throws IOException {
            int pos = start;
            int header = src[pos++] & 0xFF;
            int[] weights = new int[256];
            int numWeights;
            if (header >= 128) {
                numWeights = header - 127;
                for (int i = 0; i < numWeights; i++) {
                    int b = src[pos + (i >> 1)] & 0xFF;
                    weights[i] = (i & 1) == 0 ? b >> 4 : b & 0xF;
                }
                pos += (numWeights + 1) >> 1;
            } else {
                int end = pos + header;
                int[] holder = { pos };
                FseTable table = FseTable.read(src, holder, 12, 6);
                numWeights = decodeWeights(src, holder[0], end, table, weights);
                pos = end;
            }
            if (numWeights > 255) {
                throw new IOException("Too many zstd Huffman weights"); //$NON-NLS-1$
            }
            int sum = 0;
            for (int i = 0; i < numWeights; i++) {
                if (weights[i] > 0) {
                    sum += 1 << (weights[i] - 1);
                }
            }
            if (sum == 0) {
                throw new IOException("Empty zstd Huffman tree"); //$NON-NLS-1$
            }
            fMaxBits = 32 - Integer.numberOfLeadingZeros(sum);
            if (fMaxBits > MAX_HUFFMAN_BITS) {
                throw new IOException("Zstd Huffman tree too deep"); //$NON-NLS-1$
            }
            int rest = (1 << fMaxBits) - sum;
            if (rest == 0 || (rest & (rest - 1)) != 0) {
                throw new IOException("Invalid zstd Huffman weights"); //$NON-NLS-1$
            }
            weights[numWeights] = 32 - Integer.numberOfLeadingZeros(rest);
            int numSymbols = numWeights + 1;

            int size = 1 << fMaxBits;
            fSymbols = new byte[size];
            fLengths = new byte[size];
            int p = 0;
            for (int w = 1; w <= fMaxBits; w++) {
                for (int s = 0; s < numSymbols; s++) {
                    if (weights[s] == w) {
                        int n = 1 << (w - 1);
                        byte bits = (byte) (fMaxBits + 1 - w);
                        for (int i = 0; i < n; i++) {
                            fSymbols[p] = (byte) s;
                            fLengths[p] = bits;
                            p++;
                        }
                    }
                }
            }
            return pos;
        }

        private static int decodeWeights(byte[] src, int start, int end, FseTable table, int[] out) throws IOException {
            ReverseBitReader in = new ReverseBitReader(src, start, end);
            int s1 = table.initState(in);
            int s2 = table.initState(in);
            int n = 0;
            while (true) {
                if (n >= 255) {
                    throw new IOException("Too many zstd Huffman weights"); //$NON-NLS-1$
                }
                out[n++] = table.symbol[s1];
                s1 = table.nextState(s1, in);
                if (in.overflowed()) {
                    out[n++] = table.symbol[s2];
                    break;
                }
                if (n >= 255) {
                    throw new IOException("Too many zstd Huffman weights"); //$NON-NLS-1$
                }
                out[n++] = table.symbol[s2];
                s2 = table.nextState(s2, in);
                if (in.overflowed()) {
                    out[n++] = table.symbol[s1];
                    break;
                }
            }
            return n;
        }

        void decodeStream(byte[] src, int start, int end, byte[] out, int outPos, int count) throws IOException {
            ReverseBitReader in = new ReverseBitReader(src, start, end);
            int shiftBits = fMaxBits;
            for (int i = 0; i < count; i++) {
                int idx = (int) in.peek(shiftBits);
                out[outPos + i] = fSymbols[idx];
                in.skip(fLengths[idx]);
            }
        }
    }
}
