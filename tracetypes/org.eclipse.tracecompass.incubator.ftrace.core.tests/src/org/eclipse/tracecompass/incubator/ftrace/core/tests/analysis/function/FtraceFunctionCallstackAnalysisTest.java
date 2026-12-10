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

package org.eclipse.tracecompass.incubator.ftrace.core.tests.analysis.function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.tracecompass.analysis.profiling.core.base.ICallStackElement;
import org.eclipse.tracecompass.analysis.profiling.core.callgraph.CallGraph;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.analysis.function.FtraceFunctionCallstackAnalysis;
import org.eclipse.tracecompass.internal.analysis.profiling.core.flamegraph.FlameGraphDataProviderFactory;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.event.GenericFtraceEvent;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.trace.BinaryFTrace;
import org.eclipse.tracecompass.statesystem.core.ITmfStateSystem;
import org.eclipse.tracecompass.tmf.core.analysis.IAnalysisModule;
import org.eclipse.tracecompass.tmf.core.dataprovider.DataProviderParameterUtils;
import org.eclipse.tracecompass.tmf.core.model.timegraph.ITimeGraphDataProvider;
import org.eclipse.tracecompass.tmf.core.model.timegraph.ITimeGraphEntryModel;
import org.eclipse.tracecompass.tmf.core.model.timegraph.ITimeGraphRowModel;
import org.eclipse.tracecompass.tmf.core.model.timegraph.ITimeGraphState;
import org.eclipse.tracecompass.tmf.core.model.timegraph.TimeGraphModel;
import org.eclipse.tracecompass.tmf.core.model.tree.ITmfTreeDataModel;
import org.eclipse.tracecompass.tmf.core.model.tree.ITmfTreeDataProvider;
import org.eclipse.tracecompass.tmf.core.model.tree.TmfTreeModel;
import org.eclipse.tracecompass.tmf.core.response.ITmfResponse;
import org.eclipse.tracecompass.tmf.core.response.TmfModelResponse;
import org.eclipse.tracecompass.tmf.core.signal.TmfTraceOpenedSignal;
import org.eclipse.tracecompass.tmf.core.trace.TmfTraceManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Integration tests of the sampled function call stack analysis on a real
 * trace, down to the flame graph data provider
 */
public class FtraceFunctionCallstackAnalysisTest {

    private static final String TRACE_V7 = "res/trace-v7.dat";

    private BinaryFTrace fTrace;

    /**
     * Open the trace the way the UI does, so that its analyses are created
     *
     * @throws Exception
     *             if the trace cannot be opened
     */
    @Before
    public void setUp() throws Exception {
        BinaryFTrace trace = new BinaryFTrace();
        String path = new File(TRACE_V7).getAbsolutePath();
        assertTrue(trace.validate(null, path).isOK());
        trace.initTrace(null, path, GenericFtraceEvent.class, "trace-v7.dat", "org.eclipse.tracecompass.incubator.ftrace.core.bin"); //$NON-NLS-1$ //$NON-NLS-2$
        trace.traceOpened(new TmfTraceOpenedSignal(this, trace, null));
        fTrace = trace;
    }

    /**
     * Dispose the trace and delete its supplementary files
     */
    @After
    public void tearDown() {
        BinaryFTrace trace = fTrace;
        if (trace != null) {
            File suppDir = new File(TmfTraceManager.getSupplementaryFileDir(trace));
            trace.dispose();
            File[] files = suppDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    file.delete();
                }
            }
        }
    }

    private FtraceFunctionCallstackAnalysis getModule() {
        IAnalysisModule module = fTrace.getAnalysisModule(FtraceFunctionCallstackAnalysis.ID);
        assertTrue("The analysis must be available for the trace", module instanceof FtraceFunctionCallstackAnalysis); //$NON-NLS-1$
        FtraceFunctionCallstackAnalysis csModule = (FtraceFunctionCallstackAnalysis) module;
        csModule.schedule();
        assertTrue(csModule.waitForCompletion());
        return csModule;
    }

    /**
     * Test that the state system has the call stacks of the threads
     */
    @Test
    public void testStateSystem() {
        ITmfStateSystem ss = getModule().getStateSystem();
        assertNotNull(ss);
        List<Integer> callStacks = ss.getQuarks("Processes", "*", "*", "CallStack"); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$
        assertEquals(16, callStacks.size());
    }

    /**
     * Test that the call graph, that feeds the flame graph, is not empty
     */
    @Test
    public void testCallGraph() {
        CallGraph callGraph = getModule().getCallGraph();
        assertFalse(callGraph.getElements().isEmpty());
        int callSites = 0;
        Deque<ICallStackElement> elements = new ArrayDeque<>(callGraph.getElements());
        while (!elements.isEmpty()) {
            ICallStackElement element = elements.pop();
            elements.addAll(element.getChildrenElements());
            callSites += callGraph.getCallingContextTree(element).size();
        }
        assertTrue("The call graph must have call sites, got " + callSites, callSites > 0); //$NON-NLS-1$
    }

    /**
     * Test the flame graph data provider, as used by the flame graph view
     */
    @Test
    public void testFlameGraphDataProvider() {
        getModule();
        ITmfTreeDataProvider<?> provider = new FlameGraphDataProviderFactory().createProvider(fTrace, FtraceFunctionCallstackAnalysis.ID);
        assertNotNull("No flame graph data provider for the analysis", provider); //$NON-NLS-1$
        TmfModelResponse<?> response = provider.fetchTree(Collections.emptyMap(), null);
        assertEquals(response.getStatusMessage(), ITmfResponse.Status.COMPLETED, response.getStatus());
        TmfTreeModel<?> model = (TmfTreeModel<?>) response.getModel();
        assertNotNull(model);
        // The trace entry, plus at least one entry per thread
        assertTrue("The flame graph is empty: " + model.getEntries().size() + " entries", model.getEntries().size() > 16); //$NON-NLS-1$ //$NON-NLS-2$

        // The boxes of the flame graph, as requested by the view
        List<Long> ids = new ArrayList<>();
        long end = 0;
        for (Object entry : model.getEntries()) {
            ITmfTreeDataModel treeEntry = (ITmfTreeDataModel) entry;
            ids.add(treeEntry.getId());
            if (entry instanceof ITimeGraphEntryModel) {
                end = Math.max(end, ((ITimeGraphEntryModel) entry).getEndTime());
            }
        }
        assertTrue("The flame graph entries have no duration", end > 0); //$NON-NLS-1$
        List<Long> times = new ArrayList<>();
        for (int i = 0; i <= 1000; i++) {
            times.add(end * i / 1000);
        }
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(DataProviderParameterUtils.REQUESTED_TIME_KEY, times);
        parameters.put(DataProviderParameterUtils.REQUESTED_ITEMS_KEY, ids);
        assertTrue(provider instanceof ITimeGraphDataProvider);
        TmfModelResponse<TimeGraphModel> rows = ((ITimeGraphDataProvider<?>) provider).fetchRowModel(parameters, null);
        assertEquals(rows.getStatusMessage(), ITmfResponse.Status.COMPLETED, rows.getStatus());
        TimeGraphModel rowModel = rows.getModel();
        assertNotNull(rowModel);
        int states = 0;
        for (ITimeGraphRowModel row : rowModel.getRows()) {
            for (ITimeGraphState state : row.getStates()) {
                if (state.getValue() != Integer.MIN_VALUE || state.getLabel() != null) {
                    states++;
                }
            }
        }
        assertTrue("The flame graph has no boxes, rows: " + rowModel.getRows().size(), states > 0); //$NON-NLS-1$
    }
}
