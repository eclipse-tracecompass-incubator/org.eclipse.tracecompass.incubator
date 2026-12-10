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

package org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.parser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.compression.ZstdDecoder;

/**
 * A view of a version 7 binary FTrace file that looks like a version 6 file,
 * without writing anything to the disk.
 *
 * The virtual file is made of the header sections, that are small and kept in
 * memory, followed by the data of each CPU. The data of a CPU is stored as a
 * list of zstd compressed chunks in the version 7 file, these chunks are
 * decompressed when they are read and kept in a small cache. The existing
 * version 6 parser and iterators can then read the virtual file as is.
 *
 * @author Matthew Khouzam
 */
final class BinaryFTraceV7Mapping extends BinaryFTraceFileMapping {

    /** Memory budget of the decompressed chunks kept in memory */
    private static final long CACHE_BUDGET = 64L << 20;

    /**
     * The data of a CPU
     */
    static final class CpuRegion {
        /** Start of the region in the virtual file */
        final long fStart;
        /** Size of the data of the region in the virtual file */
        final long fSize;
        /** Whether the data is a list of compressed chunks */
        final boolean fCompressed;
        /**
         * Offset of the data in the version 7 file. Used for uncompressed
         * data only
         */
        final long fRawOffset;
        /** Start of each chunk, relative to the start of the region */
        final long[] fChunkStart;
        /** Offset of the compressed data of each chunk in the file */
        final long[] fChunkFileOffset;
        final int[] fChunkCompressedSize;
        final int[] fChunkSize;

        CpuRegion(long start, long size, long rawOffset) {
            fStart = start;
            fSize = size;
            fCompressed = false;
            fRawOffset = rawOffset;
            fChunkStart = new long[0];
            fChunkFileOffset = new long[0];
            fChunkCompressedSize = new int[0];
            fChunkSize = new int[0];
        }

        CpuRegion(long start, long size, List<long[]> chunks) {
            fStart = start;
            fSize = size;
            fCompressed = true;
            fRawOffset = 0;
            int n = chunks.size();
            fChunkStart = new long[n];
            fChunkFileOffset = new long[n];
            fChunkCompressedSize = new int[n];
            fChunkSize = new int[n];
            long position = 0;
            for (int i = 0; i < n; i++) {
                long[] chunk = chunks.get(i);
                fChunkStart[i] = position;
                fChunkFileOffset[i] = chunk[0];
                fChunkCompressedSize[i] = (int) chunk[1];
                fChunkSize[i] = (int) chunk[2];
                position += chunk[2];
            }
        }
    }

    /** A decompressed chunk, identified by the key of the chunk */
    private static final class Held {
        final long fKey;
        final byte[] fData;

        Held(long key, byte[] data) {
            fKey = key;
            fData = data;
        }
    }

    private final BinaryFTraceFileMapping fRaw;
    private final byte[] fHeader;
    private final CpuRegion[] fRegions;
    private final long fCacheBudget;
    private ByteOrder fOrder = ByteOrder.LITTLE_ENDIAN;

    private final Map<Long, byte[]> fCache = new LinkedHashMap<>(16, 0.75f, true);
    private long fCacheSize;
    private volatile Held fLast = new Held(-1, new byte[0]);

    /**
     * Constructor
     *
     * @param raw
     *            the mapping of the version 7 file
     * @param header
     *            the header of the virtual file, padded to the start of the
     *            data
     * @param regions
     *            the data of the CPUs, sorted by start
     * @param length
     *            the length of the virtual file
     * @param maxChunkSize
     *            the size of the biggest chunk
     * @param order
     *            the byte order of the file
     */
    BinaryFTraceV7Mapping(BinaryFTraceFileMapping raw, byte[] header, List<CpuRegion> regions, long length, long maxChunkSize, ByteOrder order) {
        super(length);
        fRaw = raw;
        fHeader = header;
        fRegions = regions.toArray(new CpuRegion[0]);
        // Every CPU is read at the same time when the events are merged
        fCacheBudget = Math.max(CACHE_BUDGET, 2 * maxChunkSize * fRegions.length);
        fOrder = order;
    }

    @Override
    public void order(ByteOrder endianess) {
        fOrder = endianess;
    }

    @Override
    public void get(long index, byte[] dst) {
        copy(index, dst, dst.length);
    }

    @Override
    public byte getByte(long index) {
        if (index < fHeader.length) {
            return fHeader[(int) index];
        }
        int region = findRegion(index);
        if (region >= 0) {
            CpuRegion r = fRegions[region];
            long relative = index - r.fStart;
            if (relative < r.fSize) {
                if (!r.fCompressed) {
                    return fRaw.getByte(r.fRawOffset + relative);
                }
                int chunk = findChunk(r, relative);
                return getChunk(region, chunk)[(int) (relative - r.fChunkStart[chunk])];
            }
        }
        return 0;
    }

    @Override
    public int getInt(long index) {
        return wrap(index, Integer.BYTES).getInt();
    }

    @Override
    public double getDouble(long index) {
        return wrap(index, Double.BYTES).getDouble();
    }

    @Override
    public long getLong(long index) {
        return wrap(index, Long.BYTES).getLong();
    }

    @Override
    public short getShort(long index) {
        return wrap(index, Short.BYTES).getShort();
    }

    private ByteBuffer wrap(long index, int size) {
        byte[] bytes = new byte[size];
        copy(index, bytes, size);
        return ByteBuffer.wrap(bytes).order(fOrder);
    }

    /**
     * Copy bytes of the virtual file. What is not backed by data, the padding
     * of the pages, is read as zeros.
     */
    private void copy(long start, byte[] dst, int length) {
        long index = start;
        int done = 0;
        while (done < length) {
            int count;
            if (index < fHeader.length) {
                count = (int) Math.min(length - done, fHeader.length - index);
                System.arraycopy(fHeader, (int) index, dst, done, count);
            } else {
                int region = findRegion(index);
                CpuRegion r = region < 0 ? null : fRegions[region];
                long relative = r == null ? -1 : index - r.fStart;
                if (r == null || relative >= r.fSize) {
                    // Padding up to the next region, or to the end
                    long limit = region + 1 < fRegions.length ? fRegions[region + 1].fStart : Long.MAX_VALUE;
                    if (r != null && region + 1 >= fRegions.length) {
                        limit = length();
                    }
                    count = (int) Math.min(length - done, Math.max(1, limit - index));
                    Arrays.fill(dst, done, done + count, (byte) 0);
                } else if (!r.fCompressed) {
                    count = (int) Math.min(length - done, r.fSize - relative);
                    byte[] piece = new byte[count];
                    fRaw.get(r.fRawOffset + relative, piece);
                    System.arraycopy(piece, 0, dst, done, count);
                } else {
                    int chunk = findChunk(r, relative);
                    long inChunk = relative - r.fChunkStart[chunk];
                    byte[] data = getChunk(region, chunk);
                    count = (int) Math.min(length - done, data.length - inChunk);
                    System.arraycopy(data, (int) inChunk, dst, done, count);
                }
            }
            done += count;
            index += count;
        }
    }

    /**
     * @return the index of the last region that starts at or before the
     *         index, or -1
     */
    private int findRegion(long index) {
        int low = 0;
        int high = fRegions.length - 1;
        int found = -1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            if (fRegions[mid].fStart <= index) {
                found = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return found;
    }

    private static int findChunk(CpuRegion region, long relative) {
        int index = Arrays.binarySearch(region.fChunkStart, relative);
        return index >= 0 ? index : -index - 2;
    }

    private byte[] getChunk(int region, int chunk) {
        long key = ((long) region << 32) | chunk;
        Held last = fLast;
        if (last.fKey == key) {
            return last.fData;
        }
        byte[] data;
        synchronized (fCache) {
            data = fCache.get(key);
        }
        if (data == null) {
            data = decompress(fRegions[region], chunk);
            synchronized (fCache) {
                if (fCache.put(key, data) == null) {
                    fCacheSize += data.length;
                }
                Iterator<Map.Entry<Long, byte[]>> it = fCache.entrySet().iterator();
                while (fCacheSize > fCacheBudget && fCache.size() > 1 && it.hasNext()) {
                    Map.Entry<Long, byte[]> eldest = it.next();
                    if (eldest.getKey() != key) {
                        fCacheSize -= eldest.getValue().length;
                        it.remove();
                    }
                }
            }
        }
        fLast = new Held(key, data);
        return data;
    }

    private byte[] decompress(CpuRegion region, int chunk) {
        int compressedSize = region.fChunkCompressedSize[chunk];
        byte[] compressed = new byte[compressedSize];
        fRaw.get(region.fChunkFileOffset[chunk], compressed);
        try {
            return ZstdDecoder.decompress(compressed, 0, compressedSize, region.fChunkSize[chunk]);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot decompress the FTrace data", e); //$NON-NLS-1$
        }
    }
}
