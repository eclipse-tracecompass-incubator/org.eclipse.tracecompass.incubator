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

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.compression.ZstdDecoder;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.event.BinaryFTraceConstants;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceHeaderInfo;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceVersion;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceVersionHeader;
import org.eclipse.tracecompass.tmf.core.exceptions.TmfTraceException;

/**
 * Parses a version 7 binary FTrace file (as written by trace-cmd 3.x) by
 * presenting it as a version 6 file, without converting it on the disk.
 *
 * Version 7 files are made of typed sections that can be compressed. The
 * content of the header sections (header page, event formats, kallsyms,
 * printk, command lines) is the same as in version 6, but each section is
 * preceded by a section descriptor and may be compressed. The per-CPU trace
 * pages are also stored as a list of compressed chunks. This class gathers
 * the header sections in a version 6 header and describes the chunks of each
 * CPU in a {@link BinaryFTraceV7Mapping}, that decompresses the chunks when
 * they are read. The existing version 6 parser and iterators can then be
 * reused as is.
 *
 * <pre>
 * Version 7 file:
 *   magic(10) "7\0" endian(1) longSize(1) pageSize(4)
 *   compressionName\0 compressionVersion\0 firstOptionsOffset(8)
 *   section*
 *
 * Section:
 *   id(2) flags(2) stringId(4) size(8) data(size)
 *   flags bit 0: data is compressed, as chunks of
 *   compressedSize(4) uncompressedSize(4) zstdData
 *
 * CPU data (offset and size given by the BUFFER option):
 *   chunkCount(4) chunk*   (when the buffer section is compressed)
 * </pre>
 *
 * @author Matthew Khouzam
 */
public final class BinaryFTraceV7Parser extends AbstractBinaryFTraceFileParser {

    private static final int SECTION_OPTIONS = 0;
    private static final int SECTION_BUFFER = 3;
    private static final int SECTION_HEADERS = 16;
    private static final int SECTION_FTRACE_EVENTS = 17;
    private static final int SECTION_EVENT_FORMATS = 18;
    private static final int SECTION_KALLSYMS = 19;
    private static final int SECTION_PRINTK = 20;
    private static final int SECTION_CMDLINES = 21;

    private static final int OPTION_DONE = 0;
    private static final int OPTION_BUFFER = 3;
    private static final int OPTION_CPUCOUNT = 8;
    /** Options below this value are carried to the version 6 file */
    private static final int FIRST_SECTION_OFFSET_OPTION = 16;

    private static final int SECTION_HEADER_SIZE = 16;
    private static final int FLAG_COMPRESSED = 1;

    private final BinaryFTraceFileMapping fMapping;
    private final BinaryFTraceByteBuffer fBuffer;
    private final long fFileLength;
    private ByteOrder fOrder = ByteOrder.LITTLE_ENDIAN;
    private int fLongSize;
    private int fPageSize;

    private static final class Section {
        final int fId;
        final int fFlags;
        final long fDataOffset;
        final long fSize;

        Section(int id, int flags, long dataOffset, long size) {
            fId = id;
            fFlags = flags;
            fDataOffset = dataOffset;
            fSize = size;
        }

        boolean isCompressed() {
            return (fFlags & FLAG_COMPRESSED) != 0;
        }
    }

    private static final class Option {
        final int fType;
        final byte[] fData;

        Option(int type, byte[] data) {
            fType = type;
            fData = data;
        }
    }

    private static final class CpuData {
        final int fCpu;
        final long fOffset;
        final long fSize;
        long fDecompressedSize;
        final List<long[]> fChunks = new ArrayList<>();

        CpuData(int cpu, long offset, long size) {
            fCpu = cpu;
            fOffset = offset;
            fSize = size;
        }
    }

    private BinaryFTraceV7Parser(Path source) throws IOException {
        fMapping = new BinaryFTraceFileMapping(source.toString());
        fBuffer = new BinaryFTraceByteBuffer(fMapping);
        fFileLength = fMapping.length();
    }

    /**
     * Parse the header of a version 7 binary FTrace file. The events are read
     * from the file, the chunks of CPU data are decompressed when needed.
     *
     * @param source
     *            The version 7 file
     * @return The header information of the trace
     * @throws IOException
     *             If the source cannot be read or is not a supported version 7
     *             FTrace file
     */
    public static BinaryFTraceHeaderInfo parse(Path source) throws IOException {
        try {
            BinaryFTraceV7Parser parser = new BinaryFTraceV7Parser(source);
            return BinaryFTraceFileParser.parse(source.toString(), parser.createMapping());
        } catch (TmfTraceException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private BinaryFTraceV7Mapping createMapping() throws IOException {
        long firstSectionOffset = readFileHeader();

        List<Section> sections = readSections(firstSectionOffset);
        byte[] headers = null;
        byte[] ftraceEvents = null;
        byte[] eventFormats = null;
        byte[] kallsyms = null;
        byte[] printk = null;
        byte[] cmdlines = null;
        List<Option> options = new ArrayList<>();
        for (Section section : sections) {
            switch (section.fId) {
            case SECTION_HEADERS:
                headers = readSection(section);
                break;
            case SECTION_FTRACE_EVENTS:
                ftraceEvents = readSection(section);
                break;
            case SECTION_EVENT_FORMATS:
                eventFormats = readSection(section);
                break;
            case SECTION_KALLSYMS:
                kallsyms = readSection(section);
                break;
            case SECTION_PRINTK:
                printk = readSection(section);
                break;
            case SECTION_CMDLINES:
                cmdlines = readSection(section);
                break;
            case SECTION_OPTIONS:
                options.addAll(parseOptions(readSection(section)));
                break;
            default:
                break;
            }
        }
        if (headers == null || ftraceEvents == null || eventFormats == null || kallsyms == null || printk == null || cmdlines == null) {
            throw new IOException("Incomplete version 7 FTrace file: missing header sections"); //$NON-NLS-1$
        }

        List<CpuData> cpus = null;
        boolean bufferCompressed = false;
        long cpuCountOption = -1;
        for (Option option : options) {
            if (option.fType == OPTION_CPUCOUNT && option.fData.length >= 4) {
                cpuCountOption = ByteBuffer.wrap(option.fData).order(fOrder).getInt() & 0xFFFFFFFFL;
            } else if (option.fType == OPTION_BUFFER && cpus == null) {
                BufferOption buffer = parseBufferOption(option.fData);
                if (buffer.fName.isEmpty()) {
                    cpus = buffer.fCpus;
                    bufferCompressed = isCompressedBufferSection(sections, buffer.fSectionOffset);
                }
            }
        }
        if (cpus == null) {
            throw new IOException("No top level trace buffer found in the version 7 FTrace file"); //$NON-NLS-1$
        }
        for (CpuData cpu : cpus) {
            cpu.fDecompressedSize = bufferCompressed ? loadChunks(cpu) : cpu.fSize;
        }

        int maxCpu = -1;
        for (CpuData cpu : cpus) {
            maxCpu = Math.max(maxCpu, cpu.fCpu);
        }
        int cpuCount = (int) Math.max(maxCpu + 1, Math.max(cpuCountOption, 0));

        ByteArrayOutputStream header = new ByteArrayOutputStream(headers.length + ftraceEvents.length + eventFormats.length + kallsyms.length + printk.length + cmdlines.length + 4096);
        header.write(BinaryFTraceConstants.MAGIC_VALUES);
        header.write("6\0".getBytes(StandardCharsets.US_ASCII)); //$NON-NLS-1$
        header.write(fOrder == ByteOrder.LITTLE_ENDIAN ? 0 : 1);
        header.write(fLongSize);
        header.write(intBytes(fPageSize));
        header.write(headers);
        header.write(ftraceEvents);
        header.write(eventFormats);
        header.write(kallsyms);
        header.write(printk);
        header.write(cmdlines);
        header.write(intBytes(cpuCount));
        writeName(header, BinaryFTraceConstants.OPTIONS_SECTION_NAME);
        for (Option option : options) {
            if (option.fType > OPTION_DONE && option.fType != OPTION_BUFFER && option.fType < FIRST_SECTION_OFFSET_OPTION) {
                header.write(shortBytes(option.fType));
                header.write(intBytes(option.fData.length));
                header.write(option.fData);
            }
        }
        header.write(shortBytes(OPTION_DONE));
        writeName(header, BinaryFTraceConstants.FLYRECORD_SECTION_NAME);

        long headerLength = header.size() + (long) cpuCount * 16;
        long dataStart = alignUp(headerLength, fPageSize);
        List<BinaryFTraceV7Mapping.CpuRegion> regions = new ArrayList<>();
        long[] cpuOffset = new long[cpuCount];
        long[] cpuSize = new long[cpuCount];
        long next = dataStart;
        long maxChunkSize = 0;
        for (int i = 0; i < cpuCount; i++) {
            cpuOffset[i] = next;
            for (CpuData cpu : cpus) {
                if (cpu.fCpu == i) {
                    cpuSize[i] = cpu.fDecompressedSize;
                    if (bufferCompressed) {
                        for (long[] chunk : cpu.fChunks) {
                            maxChunkSize = Math.max(maxChunkSize, chunk[2]);
                        }
                        regions.add(new BinaryFTraceV7Mapping.CpuRegion(next, cpu.fDecompressedSize, cpu.fChunks));
                    } else {
                        regions.add(new BinaryFTraceV7Mapping.CpuRegion(next, cpu.fSize, cpu.fOffset));
                    }
                }
            }
            next += alignUp(cpuSize[i], fPageSize);
        }
        for (int i = 0; i < cpuCount; i++) {
            header.write(longBytes(cpuOffset[i]));
            header.write(longBytes(cpuSize[i]));
        }
        writePadding(header, dataStart - header.size());
        return new BinaryFTraceV7Mapping(fMapping, header.toByteArray(), regions, next, maxChunkSize, fOrder);
    }

    // ------------------------------------------------------------------
    // File structure
    // ------------------------------------------------------------------

    /**
     * @return the offset of the first section
     */
    private long readFileHeader() throws IOException {
        try {
            BinaryFTraceByteBuffer buffer = fBuffer;
            buffer.movePointerToOffset(0);
            byte[] magic = buffer.getNextBytes(BinaryFTraceConstants.MAGIC_VALUES.length);
            BinaryFTraceVersionHeader versionHeader = getMagicValuesAndFtraceVersion(magic, buffer.getNextString());
            if (!Arrays.equals(magic, BinaryFTraceConstants.MAGIC_VALUES) || !versionHeader.getFTraceVersion().equals(BinaryFTraceVersion.V7)) {
                throw new IOException("Not a version 7 binary FTrace file"); //$NON-NLS-1$
            }
            fOrder = getFileEndianess(buffer);
            // File content from now on has the specified endianess
            fMapping.order(fOrder);
            fLongSize = getLongValueSize(buffer);
            fPageSize = getHostPageSize(buffer);
            if (fPageSize <= 0 || (fPageSize & (fPageSize - 1)) != 0) {
                throw new IOException("Invalid page size: " + fPageSize); //$NON-NLS-1$
            }
            String compression = buffer.getNextString();
            buffer.getNextString(); // compression version
            if (!"zstd".equals(compression) && !"none".equals(compression)) { //$NON-NLS-1$ //$NON-NLS-2$
                throw new IOException("Unsupported compression: " + compression); //$NON-NLS-1$
            }
            buffer.getNextLong(); // offset of the first options section
            return buffer.getCurrentOffset();
        } catch (TmfTraceException | IndexOutOfBoundsException e) {
            throw new IOException("Cannot parse the version 7 FTrace file header", e); //$NON-NLS-1$
        }
    }

    private List<Section> readSections(long start) throws IOException {
        List<Section> sections = new ArrayList<>();
        long pos = start;
        while (pos + SECTION_HEADER_SIZE <= fFileLength) {
            fBuffer.movePointerToOffset(pos);
            int id = fBuffer.getNextShort() & 0xFFFF;
            int flags = fBuffer.getNextShort() & 0xFFFF;
            fBuffer.getNextInt(); // string id
            long size = fBuffer.getNextLong();
            long dataOffset = pos + SECTION_HEADER_SIZE;
            if (size < 0 || dataOffset + size > fFileLength) {
                throw new IOException("Invalid section size at offset " + pos); //$NON-NLS-1$
            }
            sections.add(new Section(id, flags, dataOffset, size));
            pos = dataOffset + size;
        }
        return sections;
    }

    private byte[] readSection(Section section) throws IOException {
        if (!section.isCompressed()) {
            fBuffer.movePointerToOffset(section.fDataOffset);
            return fBuffer.getNextBytes(Math.toIntExact(section.fSize));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long pos = section.fDataOffset;
        long end = section.fDataOffset + section.fSize;
        while (pos + 8 <= end) {
            fBuffer.movePointerToOffset(pos);
            int compressedSize = fBuffer.getNextInt();
            int size = fBuffer.getNextInt();
            out.write(readChunk(pos + 8, compressedSize, size));
            pos += 8 + (long) compressedSize;
        }
        return out.toByteArray();
    }

    private byte[] readChunk(long offset, int compressedSize, int size) throws IOException {
        if (offset + compressedSize > fFileLength) {
            throw new IOException("Invalid compressed chunk size at offset " + offset); //$NON-NLS-1$
        }
        fBuffer.movePointerToOffset(offset);
        byte[] compressed = fBuffer.getNextBytes(compressedSize);
        return ZstdDecoder.decompress(compressed, 0, compressedSize, size);
    }

    private List<Option> parseOptions(byte[] data) {
        List<Option> options = new ArrayList<>();
        ByteBuffer buffer = ByteBuffer.wrap(data).order(fOrder);
        while (buffer.remaining() >= 2) {
            int type = buffer.getShort() & 0xFFFF;
            if (type == OPTION_DONE || buffer.remaining() < 4) {
                break;
            }
            int size = buffer.getInt();
            if (size < 0 || size > buffer.remaining()) {
                break;
            }
            byte[] content = new byte[size];
            buffer.get(content);
            options.add(new Option(type, content));
        }
        return options;
    }

    // ------------------------------------------------------------------
    // Buffers (per-CPU data)
    // ------------------------------------------------------------------

    private static final class BufferOption {
        String fName;
        long fSectionOffset;
        List<CpuData> fCpus = new ArrayList<>();
    }

    /**
     * Layout: sectionOffset(8) name\0 clock\0 pageSize(4) cpuCount(4)
     * {cpu(4) offset(8) size(8)}*
     */
    private BufferOption parseBufferOption(byte[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data).order(fOrder);
        BufferOption option = new BufferOption();
        try {
            option.fSectionOffset = buffer.getLong();
            option.fName = readString(buffer);
            readString(buffer); // trace clock
            buffer.getInt(); // page size
            int count = buffer.getInt();
            for (int i = 0; i < count; i++) {
                int cpu = buffer.getInt();
                long offset = buffer.getLong();
                long size = buffer.getLong();
                if (offset < 0 || size < 0 || offset + size > fFileLength) {
                    throw new IOException("Invalid CPU data location for CPU " + cpu); //$NON-NLS-1$
                }
                option.fCpus.add(new CpuData(cpu, offset, size));
            }
        } catch (BufferUnderflowException e) {
            throw new IOException("Truncated buffer option", e); //$NON-NLS-1$
        }
        return option;
    }

    private static boolean isCompressedBufferSection(List<Section> sections, long sectionOffset) {
        for (Section section : sections) {
            if (section.fDataOffset - SECTION_HEADER_SIZE == sectionOffset && section.fId == SECTION_BUFFER) {
                return section.isCompressed();
            }
        }
        return false;
    }

    /**
     * Find the chunks of a CPU
     *
     * @return the decompressed size of the data
     */
    private long loadChunks(CpuData cpu) throws IOException {
        long[] result = { 0 };
        forEachChunk(cpu, (pos, compressedSize, size) -> {
            cpu.fChunks.add(new long[] { pos + 8, compressedSize, size });
            result[0] += size;
        });
        return result[0];
    }

    @FunctionalInterface
    private interface ChunkVisitor {
        void visit(long position, int compressedSize, int size) throws IOException;
    }

    /**
     * CPU data layout: chunkCount(4) {compressedSize(4) size(4) data}*
     */
    private void forEachChunk(CpuData cpu, ChunkVisitor visitor) throws IOException {
        if (cpu.fSize == 0) {
            return;
        }
        fBuffer.movePointerToOffset(cpu.fOffset);
        long chunkCount = fBuffer.getNextInt() & 0xFFFFFFFFL;
        long pos = cpu.fOffset + 4;
        long end = cpu.fOffset + cpu.fSize;
        for (long i = 0; i < chunkCount; i++) {
            if (pos + 8 > end) {
                throw new EOFException("Truncated compressed CPU data for CPU " + cpu.fCpu); //$NON-NLS-1$
            }
            fBuffer.movePointerToOffset(pos);
            int compressedSize = fBuffer.getNextInt();
            int size = fBuffer.getNextInt();
            if (compressedSize < 0 || pos + 8 + compressedSize > end) {
                throw new EOFException("Truncated compressed CPU data for CPU " + cpu.fCpu); //$NON-NLS-1$
            }
            visitor.visit(pos, compressedSize, size);
            pos += 8 + (long) compressedSize;
        }
    }

    // ------------------------------------------------------------------
    // Low level helpers
    // ------------------------------------------------------------------

    private static String readString(ByteBuffer buffer) {
        StringBuilder sb = new StringBuilder();
        byte b = buffer.get();
        while (b != 0) {
            sb.append((char) (b & 0xFF));
            b = buffer.get();
        }
        return sb.toString();
    }

    private static void writeName(ByteArrayOutputStream out, String name) throws IOException {
        byte[] bytes = name.getBytes(StandardCharsets.US_ASCII);
        out.write(bytes);
        for (int i = bytes.length; i < BinaryFTraceHeaderElementSize.TRACE_DATA_HEADER_SIZE; i++) {
            out.write(0);
        }
    }

    private static void writePadding(OutputStream out, long length) throws IOException {
        byte[] zeros = new byte[(int) Math.min(Math.max(length, 0), 1 << 16)];
        long remaining = length;
        while (remaining > 0) {
            int n = (int) Math.min(remaining, zeros.length);
            out.write(zeros, 0, n);
            remaining -= n;
        }
    }

    private static long alignUp(long value, int alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }

    private byte[] shortBytes(int value) {
        return ByteBuffer.allocate(2).order(fOrder).putShort((short) value).array();
    }

    private byte[] intBytes(int value) {
        return ByteBuffer.allocate(4).order(fOrder).putInt(value).array();
    }

    private byte[] longBytes(long value) {
        return ByteBuffer.allocate(8).order(fOrder).putLong(value).array();
    }
}
