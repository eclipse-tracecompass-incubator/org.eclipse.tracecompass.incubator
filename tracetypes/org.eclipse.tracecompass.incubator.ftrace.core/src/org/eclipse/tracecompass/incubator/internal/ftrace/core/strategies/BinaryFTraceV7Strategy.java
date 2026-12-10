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

package org.eclipse.tracecompass.incubator.internal.ftrace.core.strategies;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

import org.eclipse.jdt.annotation.NonNull;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.event.BinaryFTraceConstants;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceHeaderInfo;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceVersion;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceVersionHeader;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.parser.BinaryFTraceV7Parser;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.trace.BinaryFTrace;
import org.eclipse.tracecompass.tmf.core.event.ITmfEvent;
import org.eclipse.tracecompass.tmf.core.exceptions.TmfTraceException;
import org.eclipse.tracecompass.tmf.core.trace.ITmfContext;
import org.eclipse.tracecompass.tmf.core.trace.location.ITmfLocation;

/**
 * An implementation of {@link IBinaryFTraceStrategy} for FTrace v7, the file
 * format written by trace-cmd 3.x. A v7 file is made of sections that can be
 * zstd compressed.
 *
 * The file is read in place: {@link BinaryFTraceV7Parser} presents it with the
 * version 6 layout and the chunks of compressed CPU data are decompressed when
 * they are read. The events are then read by the {@link BinaryFTraceV6Strategy}.
 * Nothing is written to the disk.
 *
 * @author Matthew Khouzam
 */
public class BinaryFTraceV7Strategy implements IBinaryFTraceStrategy {

    private final BinaryFTraceV6Strategy fDelegate;

    /**
     * Constructor
     *
     * @param trace
     *            The {@link BinaryFTrace} that represents the trace to parse
     */
    public BinaryFTraceV7Strategy(@NonNull BinaryFTrace trace) {
        fDelegate = new BinaryFTraceV6Strategy(trace);
    }

    /**
     * Validate whether a trace is of the Binary FTrace v7 format
     *
     * @param versionHeader
     *            A {@link BinaryFTraceVersionHeader} object that contains the
     *            magic values and FTrace version
     * @return True if the trace is a Binary FTrace trace and the version is v7
     */
    public static boolean validate(BinaryFTraceVersionHeader versionHeader) {
        boolean isValidMagicValue = Arrays.equals(BinaryFTraceConstants.MAGIC_VALUES, versionHeader.getMagicValues());
        boolean isSupportedVersion = versionHeader.getFTraceVersion().equals(BinaryFTraceVersion.V7);
        return isValidMagicValue && isSupportedVersion;
    }

    @Override
    public void initTrace(String path) throws TmfTraceException {
        try {
            fDelegate.initTrace(BinaryFTraceV7Parser.parse(new File(path).toPath()));
        } catch (IOException e) {
            throw new TmfTraceException("Cannot read the version 7 FTrace file " + path + ": " + e.getMessage(), e); //$NON-NLS-1$ //$NON-NLS-2$
        }
    }

    @Override
    public ITmfEvent getNext(ITmfContext context) {
        return fDelegate.getNext(context);
    }

    @Override
    public ITmfContext seekEvent(ITmfLocation location) {
        return fDelegate.seekEvent(location);
    }

    @Override
    public ITmfContext createIterator() throws IOException {
        return fDelegate.createIterator();
    }

    @Override
    public @Nullable BinaryFTraceHeaderInfo getHeaderInfo() {
        return fDelegate.getHeaderInfo();
    }

    @Override
    public void dispose() {
        fDelegate.dispose();
    }
}
