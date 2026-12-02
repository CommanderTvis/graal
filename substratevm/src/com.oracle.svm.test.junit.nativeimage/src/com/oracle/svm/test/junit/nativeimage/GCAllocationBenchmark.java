/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.test.junit.nativeimage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.SplittableRandom;

/**
 * An allocation-heavy multithreaded program for comparing collectors. It is not a unit test: build
 * it as an executable with this class as the main class and run it with {@code -XX:+PrintGC}, then
 * read the pause times from the log.
 *
 * Every thread does the same fixed amount of work: it allocates short-lived objects, keeps a
 * medium-lived cache whose entries survive several young collections, and replaces entries of a
 * long-lived table that fills about a quarter of the maximum heap, which makes full collections
 * expensive. Arguments: number of threads (default 4), work units per thread (default 400), and
 * seconds to stay idle at the end (default 5) so that the idle resident set size can be measured.
 */
public final class GCAllocationBenchmark {
    private static final int CACHE_SIZE = 4096;

    private static volatile Object sink;

    private GCAllocationBenchmark() {
    }

    static final class Item {
        final long id;
        final Object data;
        Item next;

        Item(long id, Object data) {
            this.id = id;
            this.data = data;
        }
    }

    public static void main(String[] args) throws Exception {
        int threads = args.length > 0 ? Integer.parseInt(args[0]) : 4;
        int units = args.length > 1 ? Integer.parseInt(args[1]) : 400;
        int idleSeconds = args.length > 2 ? Integer.parseInt(args[2]) : 5;

        long maxHeap = Runtime.getRuntime().maxMemory();
        /* Long-lived table: about a quarter of the maximum heap in total, at ~1 KB per entry. */
        int oldEntriesPerThread = (int) Math.max(1024, maxHeap / 4 / 1024 / threads);
        Item[][] old = new Item[threads][];

        long start = System.nanoTime();
        Thread[] workers = new Thread[threads];
        long[] checksums = new long[threads];
        for (int t = 0; t < threads; t++) {
            int id = t;
            workers[t] = new Thread(() -> checksums[id] = work(id, units, oldEntriesPerThread, old), "worker-" + t);
            workers[t].start();
        }
        for (Thread w : workers) {
            w.join();
        }
        long elapsed = System.nanoTime() - start;

        long checksum = 0;
        for (long c : checksums) {
            checksum += c;
        }
        System.out.printf("threads=%d units=%d maxHeapMB=%d oldEntriesPerThread=%d%n", threads, units, maxHeap >> 20, oldEntriesPerThread);
        System.out.printf("elapsedMs=%.1f checksum=%d%n", elapsed / 1e6, checksum);
        System.out.printf("rssAfterWorkKB=%d%n", rssKB());

        /* Keep the long-lived data, drop everything else, and stay idle. */
        System.gc();
        Thread.sleep(idleSeconds * 1000L);
        System.out.printf("rssIdleKB=%d rssPeakKB=%d liveTables=%d%n", rssKB(), procStatusKB("VmHWM:"), old.length);
    }

    private static long work(int id, int units, int oldEntries, Item[][] old) {
        SplittableRandom random = new SplittableRandom(id);
        Item[] table = new Item[oldEntries];
        old[id] = table;
        Item[] cache = new Item[CACHE_SIZE];
        long checksum = 0;
        long counter = 0;
        for (int i = 0; i < oldEntries; i++) {
            table[i] = new Item(counter++, new byte[1000]);
        }
        for (int unit = 0; unit < units; unit++) {
            /* Young garbage: small linked structures and arrays. */
            for (int i = 0; i < 20_000; i++) {
                Item head = new Item(counter++, null);
                head.next = new Item(counter++, new int[1 + random.nextInt(24)]);
                if ((i & 1023) == 0) {
                    sink = head;
                }
                checksum += head.next.id;
            }
            /* Medium-lived: survives several young collections before being replaced. */
            for (int i = 0; i < 400; i++) {
                int slot = random.nextInt(CACHE_SIZE);
                Item item = new Item(counter++, new long[16]);
                item.next = cache[slot];
                if (item.next != null) {
                    item.next.next = null;
                }
                cache[slot] = item;
            }
            /* Old garbage: replace some long-lived entries. */
            for (int i = 0; i < oldEntries / 200 + 1; i++) {
                int slot = random.nextInt(oldEntries);
                checksum += table[slot].id;
                table[slot] = new Item(counter++, new byte[1000]);
            }
            /* An occasional large array in its own chunk. */
            if (unit % 16 == 0) {
                sink = new long[64 * 1024];
            }
        }
        return checksum;
    }

    private static long rssKB() {
        return procStatusKB("VmRSS:");
    }

    /** Reads a value such as the resident set size from /proc on Linux, or returns -1. */
    private static long procStatusKB(String key) {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith(key)) {
                    return Long.parseLong(line.replaceAll("[^0-9]", ""));
                }
            }
        } catch (Exception e) {
            /* Not Linux: measure from outside the process instead. */
        }
        return -1;
    }
}
