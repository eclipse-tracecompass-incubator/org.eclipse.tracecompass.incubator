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

package org.eclipse.tracecompass.incubator.ftrace.core.tests.trace;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import org.eclipse.core.runtime.IStatus;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.compression.ZstdDecoder;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.event.BinaryFTraceEvent;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceHeaderInfo;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceVersion;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.iterator.BinaryFTraceReader;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.parser.BinaryFTraceV7Parser;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.trace.BinaryFTrace;
import org.junit.Test;

/**
 * Tests for version 7 (zstd compressed) binary ftrace files
 */
public class BinaryFTraceV7Test {

    private static final String TRACE_V7 = "res/trace-v7.dat";
    private static final int EXPECTED_EVENT_COUNT = 43311;

    /** zstd -19 of ("hello ftrace " * 40) followed by the bytes 0..255 */
    private static final String ZSTD_FRAME = "28b52ffd0468ad0800d41068656c6c6f2066747261636520000102030405060708090a0b0c0d0e0f"
            + "101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
            + "404142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f606162636465666768696a6b6c6d6e6f"
            + "707172737475767778797a7b7c7d7e7f808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f"
            + "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebfc0c1c2c3c4c5c6c7c8c9cacbcccdcecf"
            + "d0d1d2d3d4d5d6d7d8d9dadbdcdddedfe0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
            + "0100f8a0ce2f7d40b1dc";

    /**
     * Test the zstd decoder with a small compressed frame
     *
     * @throws IOException
     *             if the frame cannot be decoded
     */
    @Test
    public void testZstdDecoder() throws IOException {
        byte[] compressed = HexFormat.of().parseHex(ZSTD_FRAME);
        byte[] expected = new byte[776];
        byte[] text = "hello ftrace ".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 40; i++) {
            System.arraycopy(text, 0, expected, i * text.length, text.length);
        }
        for (int i = 0; i < 256; i++) {
            expected[520 + i] = (byte) i;
        }
        assertArrayEquals(expected, ZstdDecoder.decompress(compressed, 0, compressed.length, expected.length));
    }

    /**
     * Test that a wrong decompressed size or corrupted data are rejected
     */
    @Test
    public void testZstdDecoderErrors() {
        byte[] compressed = HexFormat.of().parseHex(ZSTD_FRAME);
        assertThrowsIOException(() -> ZstdDecoder.decompress(compressed, 0, compressed.length, 100));
        byte[] corrupted = Arrays.copyOf(compressed, compressed.length);
        corrupted[0] = 0;
        assertThrowsIOException(() -> ZstdDecoder.decompress(corrupted, 0, corrupted.length, 776));
    }

    private interface IoAction {
        void run() throws IOException;
    }

    private static void assertThrowsIOException(IoAction action) {
        try {
            action.run();
        } catch (IOException e) {
            return;
        }
        throw new AssertionError("Expected an IOException");
    }

    /**
     * Test that the version 7 trace is validated as a binary ftrace trace
     */
    @Test
    public void testValidate() {
        BinaryFTrace trace = new BinaryFTrace();
        File file = new File(TRACE_V7);
        assertTrue(file.exists());
        IStatus status = trace.validate(null, file.getAbsolutePath());
        assertTrue(status.getMessage(), status.isOK());
        trace.dispose();
    }

    /**
     * Test the parsing of all the events of the version 7 trace
     *
     * @throws Exception
     *             if the parsing fails
     */
    @Test
    public void testParseAndRead() throws Exception {
        BinaryFTraceHeaderInfo header = BinaryFTraceV7Parser.parse(new File(TRACE_V7).toPath());
        assertEquals(BinaryFTraceVersion.V6, header.getVersion());
        assertEquals(16, header.getCpus().size());
        assertFalse(header.getFTraceEventFormats().isEmpty());

        int count = 0;
        long last = Long.MIN_VALUE;
        try (BinaryFTraceReader reader = new BinaryFTraceReader(header)) {
            while (reader.hasMoreEvents()) {
                BinaryFTraceEvent event = reader.getTopStream().getCurrentEvent();
                assertNotNull(event);
                assertTrue("Events must be sorted", event.getTimeSinceBoot() >= last);
                last = event.getTimeSinceBoot();
                assertEquals("function", event.getFields().get("name"));
                count++;
                reader.advance();
            }
        }
        assertEquals(EXPECTED_EVENT_COUNT, count);
    }
}
