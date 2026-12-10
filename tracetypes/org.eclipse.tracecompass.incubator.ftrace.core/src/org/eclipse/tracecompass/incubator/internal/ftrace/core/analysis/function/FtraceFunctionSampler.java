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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Rebuilds the call stack of the threads from the samples given by the ftrace
 * "function" tracer.
 *
 * The function tracer only records the entry of the functions: each event has
 * the function that is called and the function that called it, but there is
 * no event when a function returns. Each event is thus used as a sample of
 * the stack of its thread: the callee is on top of its caller, and all the
 * functions that were above that caller have returned.
 *
 * @author Matthew Khouzam
 */
public final class FtraceFunctionSampler {

    private final Map<Long, List<String>> fStacks = new HashMap<>();

    /**
     * Add a sample for a thread
     *
     * @param tid
     *            The thread id
     * @param caller
     *            The name of the function that called the function
     * @param callee
     *            The name of the function that was called
     * @param pushed
     *            Output parameter, cleared then filled with the names of the
     *            functions to push on the stack, once the pops are done
     * @return The number of functions to pop from the stack of the thread
     */
    public int sample(long tid, String caller, String callee, List<String> pushed) {
        pushed.clear();
        List<String> stack = fStacks.computeIfAbsent(tid, k -> new ArrayList<>());

        int callerIndex = stack.lastIndexOf(caller);
        int pops;
        if (callerIndex >= 0) {
            // Everything above the caller has returned
            pops = stack.size() - 1 - callerIndex;
        } else {
            // The caller is unknown, start over from it
            pops = stack.size();
            pushed.add(caller);
        }
        stack.subList(stack.size() - pops, stack.size()).clear();
        stack.addAll(pushed);
        stack.add(callee);
        pushed.add(callee);
        return pops;
    }

    /**
     * Get the current stack of a thread, the bottom of the stack first
     *
     * @param tid
     *            The thread id
     * @return a copy of the stack
     */
    public List<String> getStack(long tid) {
        List<String> stack = fStacks.get(tid);
        return stack == null ? new ArrayList<>() : new ArrayList<>(stack);
    }
}
