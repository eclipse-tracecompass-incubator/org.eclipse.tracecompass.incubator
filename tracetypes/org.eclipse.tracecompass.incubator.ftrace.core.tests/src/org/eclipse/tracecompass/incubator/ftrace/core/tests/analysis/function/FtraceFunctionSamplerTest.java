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
import static org.junit.Assert.assertNull;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.eclipse.tracecompass.incubator.internal.ftrace.core.analysis.function.FtraceFunctionSampler;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.analysis.function.FtraceSymbolTable;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.event.BinaryFTraceEvent;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceFunctionAddressNameMapping;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceFunctionType;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceHeaderInfo;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.iterator.BinaryFTraceReader;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.parser.BinaryFTraceV7Parser;
import org.junit.Test;

/**
 * Tests for the sampling of the function tracer events
 */
public class FtraceFunctionSamplerTest {

    private static final String TRACE_V7 = "res/trace-v7.dat";
    private static final long TID = 79603;

    private static void add(java.util.Map<String, BinaryFTraceFunctionAddressNameMapping> map, String address, String name) {
        map.put(address, new BinaryFTraceFunctionAddressNameMapping(address, BinaryFTraceFunctionType.UNKNOWN, name));
    }

    /**
     * Test the resolution of addresses, including kernel (unsigned) ones
     */
    @Test
    public void testSymbolTable() {
        java.util.Map<String, BinaryFTraceFunctionAddressNameMapping> map = new java.util.HashMap<>();
        add(map, "0000000000001000", "low");
        add(map, "0000000000002000", "mid");
        add(map, "ffffffffa0000000", "kernel_start");
        add(map, "ffffffffa0000100", "kernel_next");
        FtraceSymbolTable table = FtraceSymbolTable.fromMapping(map);

        assertEquals(4, table.size());
        assertNull(table.resolve(0xfff));
        assertEquals("low", table.resolve(0x1000));
        assertEquals("low", table.resolve(0x1fff));
        assertEquals("mid", table.resolve(0x2001));
        assertEquals("mid", table.resolve(0x7fffffffffffffffL));
        assertEquals("kernel_start", table.resolve(0xffffffffa00000ffL));
        assertEquals("kernel_next", table.resolve(0xffffffffa0000100L));
        assertEquals("kernel_next", table.resolve(-1L));
        assertEquals("0xfff", table.resolveOrHex(0xfff));
    }

    /**
     * Test that the module of the symbols of the kernel modules, that follows a
     * tab in kallsyms, does not leave control characters in the names
     */
    @Test
    public void testSymbolNameWithModule() {
        java.util.Map<String, BinaryFTraceFunctionAddressNameMapping> map = new java.util.HashMap<>();
        add(map, "ffffffffc0001000", "bpf_trampoline_1\t[bpf]");
        FtraceSymbolTable table = FtraceSymbolTable.fromMapping(map);
        assertEquals("bpf_trampoline_1 [bpf]", table.resolve(0xffffffffc0001000L));
    }

    /**
     * Test the stack rebuilt from samples
     */
    @Test
    public void testSampler() {
        FtraceFunctionSampler sampler = new FtraceFunctionSampler();
        List<String> pushed = new ArrayList<>();

        // Unknown caller: start from it
        assertEquals(0, sampler.sample(1, "main", "a", pushed));
        assertEquals(Arrays.asList("main", "a"), pushed);

        // a calls b
        assertEquals(0, sampler.sample(1, "a", "b", pushed));
        assertEquals(Collections.singletonList("b"), pushed);
        assertEquals(Arrays.asList("main", "a", "b"), sampler.getStack(1));

        // b returned, a calls c
        assertEquals(1, sampler.sample(1, "a", "c", pushed));
        assertEquals(Collections.singletonList("c"), pushed);
        assertEquals(Arrays.asList("main", "a", "c"), sampler.getStack(1));

        // a and c returned, main calls d
        assertEquals(2, sampler.sample(1, "main", "d", pushed));
        assertEquals(Arrays.asList("main", "d"), sampler.getStack(1));

        // Another thread is independent
        assertEquals(0, sampler.sample(2, "x", "y", pushed));
        assertEquals(Arrays.asList("main", "d"), sampler.getStack(1));
        assertEquals(Arrays.asList("x", "y"), sampler.getStack(2));

        // Unrelated caller, for example after an interrupt: start over
        assertEquals(2, sampler.sample(1, "irq", "handler", pushed));
        assertEquals(Arrays.asList("irq", "handler"), pushed);
        assertEquals(Arrays.asList("irq", "handler"), sampler.getStack(1));
    }

    /**
     * Test the sampling of the events of the version 7 trace. Without the
     * exit events, the stack of a thread has to follow the calls shown by
     * trace-cmd report: do_syscall_64 calls __x64_sys_execve that calls
     * do_getname (getname_flags, its sibling, has returned) that calls
     * kmem_cache_alloc_noprof etc.
     *
     * @throws Exception
     *             if the trace cannot be read
     */
    @Test
    public void testSamplingTrace() throws Exception {
        BinaryFTraceHeaderInfo header = BinaryFTraceV7Parser.parse(new File(TRACE_V7).toPath());
        FtraceSymbolTable symbols = FtraceSymbolTable.fromMapping(header.getFunctionMapping());
        FtraceFunctionSampler sampler = new FtraceFunctionSampler();
        List<String> pushed = new ArrayList<>();
        List<String> stackAtWalk = null;
        try (BinaryFTraceReader reader = new BinaryFTraceReader(header)) {
            while (reader.hasMoreEvents()) {
                BinaryFTraceEvent event = reader.getTopStream().getCurrentEvent();
                reader.advance();
                Object pid = event == null ? null : event.getFields().get("common_pid");
                if (event == null || !(pid instanceof Number) || ((Number) pid).longValue() != TID) {
                    continue;
                }
                long ip = toLong(event.getFields().get("ip"));
                long parentIp = toLong(event.getFields().get("parent_ip"));
                sampler.sample(TID, symbols.resolveOrHex(parentIp), symbols.resolveOrHex(ip), pushed);
                if (stackAtWalk == null && "arch_stack_walk".equals(symbols.resolve(ip))) {
                    stackAtWalk = sampler.getStack(TID);
                }
            }
        }
        List<String> expectedTail = Arrays.asList("do_syscall_64", "__x64_sys_execve", "do_getname", "kmem_cache_alloc_noprof", "__kfence_alloc", "stack_trace_save", "arch_stack_walk");
        List<String> stack = stackAtWalk;
        assertEquals(expectedTail, stack == null ? null : stack.subList(stack.size() - expectedTail.size(), stack.size()));
    }

    private static long toLong(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : Long.parseUnsignedLong((String) value);
    }
}
