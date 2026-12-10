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
package org.eclipse.tracecompass.incubator.internal.ftrace.core.analysis.function;

import java.util.Objects;

import org.eclipse.jdt.annotation.NonNull;
import org.eclipse.tracecompass.analysis.profiling.core.callstack2.CallStackHostUtils.IHostIdResolver;
import org.eclipse.tracecompass.analysis.profiling.core.callstack2.CallStackHostUtils.TraceHostIdResolver;
import org.eclipse.tracecompass.analysis.profiling.core.instrumented.InstrumentedCallStackAnalysis;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.trace.BinaryFTrace;
import org.eclipse.tracecompass.tmf.core.statesystem.ITmfStateProvider;
import org.eclipse.tracecompass.tmf.core.trace.ITmfTrace;

/**
 * Call stack analysis of the binary ftrace traces that contain events of the
 * "function" tracer. The call stacks are filled in by sampling, see
 * {@link FtraceFunctionSampler}.
 *
 * @author Matthew Khouzam
 */
public class FtraceFunctionCallstackAnalysis extends InstrumentedCallStackAnalysis {

    /** The id of the analysis */
    public static final @NonNull String ID = "org.eclipse.tracecompass.incubator.ftrace.analysis.function.callstack"; //$NON-NLS-1$

    @Override
    public @NonNull String getId() {
        return ID;
    }

    @Override
    public boolean canExecute(@NonNull ITmfTrace trace) {
        return trace instanceof BinaryFTrace && ((BinaryFTrace) trace).hasEventType(FtraceFunctionSamplingStateProvider.FUNCTION_EVENT) && super.canExecute(trace);
    }

    /**
     * The call stacks are samples, they must not use the host model of the
     * trace: it gets the CPU time of the threads from the kernel analysis,
     * which is meaningless for samples and fails if the trace does not have
     * the scheduling events. An empty host ID has no such providers.
     */
    @Override
    protected @NonNull TraceHostIdResolver getCallStackHostResolver(ITmfTrace trace) {
        return new TraceHostIdResolver(null);
    }

    /**
     * Used by the call graph (and so the flame graph) to get the CPU time of
     * the functions, see {@link #getCallStackHostResolver(ITmfTrace)}.
     */
    @Override
    public @NonNull IHostIdResolver getHostIdResolver() {
        return new TraceHostIdResolver(null);
    }

    @Override
    protected @NonNull ITmfStateProvider createStateProvider() {
        return new FtraceFunctionSamplingStateProvider(Objects.requireNonNull(getTrace()));
    }
}
