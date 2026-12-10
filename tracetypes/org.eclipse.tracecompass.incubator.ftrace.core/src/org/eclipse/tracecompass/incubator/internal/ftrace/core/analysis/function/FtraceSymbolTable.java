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

import java.util.Arrays;
import java.util.Map;

import org.eclipse.jdt.annotation.Nullable;
import org.eclipse.tracecompass.incubator.internal.ftrace.core.binary.header.BinaryFTraceFunctionAddressNameMapping;

/**
 * A table of kernel symbols (as found in the kallsyms section of a binary
 * FTrace file) that resolves an address to the symbol that contains it.
 *
 * @author Matthew Khouzam
 */
public final class FtraceSymbolTable {

    private static final int HEX_RADIX = 16;

    /**
     * Addresses with the sign bit flipped, so that the unsigned ordering of
     * the addresses is the signed ordering of this array.
     */
    private final long[] fKeys;
    private final String[] fNames;

    private FtraceSymbolTable(long[] keys, String[] names) {
        fKeys = keys;
        fNames = names;
    }

    /**
     * Build a symbol table from the function mapping of a binary FTrace file
     *
     * @param mapping
     *            The mapping, with the hexadecimal address as the key
     * @return The symbol table
     */
    public static FtraceSymbolTable fromMapping(Map<String, BinaryFTraceFunctionAddressNameMapping> mapping) {
        long[][] pairs = new long[mapping.size()][];
        String[] allNames = new String[mapping.size()];
        int count = 0;
        for (BinaryFTraceFunctionAddressNameMapping entry : mapping.values()) {
            try {
                long address = Long.parseUnsignedLong(entry.getFunctionAddress().trim(), HEX_RADIX);
                pairs[count] = new long[] { address ^ Long.MIN_VALUE, count };
                allNames[count] = sanitize(entry.getFunctionName());
                count++;
            } catch (NumberFormatException e) {
                // Not an address, ignore the line
            }
        }
        long[][] valid = Arrays.copyOf(pairs, count);
        Arrays.sort(valid, (a, b) -> Long.compare(a[0], b[0]));
        long[] keys = new long[count];
        String[] names = new String[count];
        for (int i = 0; i < count; i++) {
            keys[i] = valid[i][0];
            names[i] = allNames[(int) valid[i][1]];
        }
        return new FtraceSymbolTable(keys, names);
    }

    /**
     * The symbols of the kernel modules come with the name of the module after
     * a tab ("name\t[module]"). State values cannot contain control
     * characters, so replace them by spaces.
     */
    private static String sanitize(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append(Character.isISOControl(c) ? ' ' : c);
        }
        return sb.toString().trim();
    }

    /**
     * Get the number of symbols in the table
     *
     * @return the number of symbols
     */
    public int size() {
        return fKeys.length;
    }

    /**
     * Resolve an address to the name of the symbol that contains it, that is
     * the symbol with the highest address that is lower or equal to the
     * address.
     *
     * @param address
     *            The (unsigned) address
     * @return The name of the symbol, or null if the address is below all the
     *         symbols
     */
    public @Nullable String resolve(long address) {
        int index = Arrays.binarySearch(fKeys, address ^ Long.MIN_VALUE);
        if (index < 0) {
            index = -index - 2;
        }
        return index < 0 ? null : fNames[index];
    }

    /**
     * Resolve an address to a name, or to its hexadecimal representation if it
     * is not known.
     *
     * @param address
     *            The (unsigned) address
     * @return The name of the symbol, or "0x" followed by the address
     */
    public String resolveOrHex(long address) {
        String name = resolve(address);
        return name != null ? name : "0x" + Long.toHexString(address); //$NON-NLS-1$
    }
}
