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

import static org.eclipse.tracecompass.common.core.NonNullUtils.checkNotNull;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.jdt.annotation.NonNull;
import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.tracecompass.analysis.profiling.core.callstack.CallStackStateProvider;
import org.eclipse.tracecompass.analysis.profiling.core.instrumented.InstrumentedCallStackAnalysis;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.event.GenericFtraceEvent;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.event.GenericFtraceField;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.trace.BinaryFTrace;
import org.eclipse.tracecompass.statesystem.core.ITmfStateSystemBuilder;
import org.eclipse.tracecompass.statesystem.core.statevalue.ITmfStateValue;
import org.eclipse.tracecompass.statesystem.core.statevalue.TmfStateValue;
import org.eclipse.tracecompass.tmf.core.event.ITmfEvent;
import org.eclipse.tracecompass.tmf.core.trace.ITmfTrace;

/**
 * State provider that fills in the call stacks of the threads from the
 * "function" events of the ftrace function tracer, by sampling: see
 * {@link FtraceFunctionSampler}.
 *
 * @author Matthew Khouzam
 */
public class FtraceFunctionSamplingStateProvider extends CallStackStateProvider {

    /** Name of the event type of the function tracer */
    public static final String FUNCTION_EVENT = "function"; //$NON-NLS-1$
    private static final String IP_FIELD = "ip"; //$NON-NLS-1$
    private static final String PARENT_IP_FIELD = "parent_ip"; //$NON-NLS-1$

    private final FtraceSymbolTable fSymbols;
    private final FtraceFunctionSampler fSampler = new FtraceFunctionSampler();
    private final List<String> fPushed = new ArrayList<>();

    /**
     * Constructor
     *
     * @param trace
     *            the trace, it must be a {@link BinaryFTrace}
     */
    public FtraceFunctionSamplingStateProvider(@NonNull ITmfTrace trace) {
        super(trace);
        FtraceSymbolTable symbols = trace instanceof BinaryFTrace ? ((BinaryFTrace) trace).getSymbolTable() : null;
        fSymbols = symbols != null ? symbols : FtraceSymbolTable.fromMapping(java.util.Collections.emptyMap());
    }

    @Override
    public int getVersion() {
        return 2;
    }

    @Override
    public @NonNull CallStackStateProvider getNewInstance() {
        return new FtraceFunctionSamplingStateProvider(getTrace());
    }

    @Override
    protected void eventHandle(@NonNull ITmfEvent event) {
        if (!considerEvent(event)) {
            return;
        }
        Long ip = getAddress(event, IP_FIELD);
        Long parentIp = getAddress(event, PARENT_IP_FIELD);
        if (ip == null || parentIp == null) {
            return;
        }
        GenericFtraceField field = ((GenericFtraceEvent) event).getField();
        Integer pid = field.getPid();
        if (pid == null) {
            pid = UNKNOWN_PID;
        }
        Integer tid = field.getTid();
        long threadId = tid == null ? pid : tid;

        ITmfStateSystemBuilder ss = checkNotNull(getStateSystemBuilder());
        long timestamp = event.getTimestamp().toNanos();

        int processQuark = ss.getQuarkAbsoluteAndAdd(PROCESSES, Integer.toString(pid));
        ss.updateOngoingState(TmfStateValue.newValueInt(pid), processQuark);
        int threadQuark = ss.getQuarkRelativeAndAdd(processQuark, Long.toString(threadId));
        ss.updateOngoingState(TmfStateValue.newValueLong(threadId), threadQuark);
        int callStackQuark = ss.getQuarkRelativeAndAdd(threadQuark, InstrumentedCallStackAnalysis.CALL_STACK);

        int pops = fSampler.sample(threadId, fSymbols.resolveOrHex(parentIp), fSymbols.resolveOrHex(ip), fPushed);
        for (int i = 0; i < pops; i++) {
            ss.popAttribute(timestamp, callStackQuark);
        }
        for (String name : fPushed) {
            ss.pushAttribute(timestamp, name, callStackQuark);
        }
    }

    private static @Nullable Long getAddress(ITmfEvent event, @NonNull String fieldName) {
        Object value = event.getContent().getFieldValue(Object.class, fieldName);
        try {
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
            if (value instanceof String) {
                String text = ((String) value).trim();
                if (text.startsWith("0x")) { //$NON-NLS-1$
                    return Long.parseUnsignedLong(text.substring(2), 16);
                }
                return Long.parseUnsignedLong(text);
            }
        } catch (NumberFormatException e) {
            // Not an address
        }
        return null;
    }

    @Override
    protected boolean considerEvent(@NonNull ITmfEvent event) {
        return event instanceof GenericFtraceEvent && FUNCTION_EVENT.equals(event.getName());
    }

    @Override
    protected @Nullable ITmfStateValue functionEntry(@NonNull ITmfEvent event) {
        // Not used, eventHandle is overridden
        return null;
    }

    @Override
    protected @Nullable ITmfStateValue functionExit(@NonNull ITmfEvent event) {
        // The function tracer does not record the exits
        return null;
    }

    @Override
    protected int getProcessId(@NonNull ITmfEvent event) {
        if (event instanceof GenericFtraceEvent) {
            Integer pid = ((GenericFtraceEvent) event).getField().getPid();
            return pid == null ? UNKNOWN_PID : pid;
        }
        return UNKNOWN_PID;
    }

    @Override
    protected long getThreadId(@NonNull ITmfEvent event) {
        if (event instanceof GenericFtraceEvent) {
            GenericFtraceField field = ((GenericFtraceEvent) event).getField();
            Integer tid = field.getTid();
            return tid == null ? getProcessId(event) : tid;
        }
        return UNKNOWN_PID;
    }
}
