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
package com.oracle.svm.core.genscavenge.compacting;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.LocationIdentity;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.genscavenge.AlignedHeapChunk;
import com.oracle.svm.core.genscavenge.HeapChunk;
import com.oracle.svm.core.genscavenge.Space;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.NumUtil;

import jdk.graal.compiler.nodes.PauseNode;

/**
 * Per-chunk data for the parallel planning and compaction of the old generation with the parallel
 * GC, similar to the region data of HotSpot's {@code PSParallelCompact}: for each aligned chunk of
 * the compacting space in list order, the range of chunks that its objects move to, the chunk's top
 * after compaction, and whether its objects have been moved out.
 * <p>
 * Objects only move to the same or earlier chunks in list order. A chunk can therefore be compacted
 * as soon as all other chunks that receive its objects have been evacuated, which is the condition
 * that HotSpot tracks with the destination counts of its regions.
 */
public final class ParallelCompactionPlan {
    private static final int ENTRY_SIZE = 40;
    private static final int CHUNK = 0;
    private static final int FIRST_TARGET = 8;
    private static final int LAST_TARGET = 12;
    private static final int FINAL_TOP = 16;
    private static final int DONE = 24;
    private static final int LIVE_BYTES = 28;
    private static final int RELOCATION_BASE = 32;

    private Pointer entries = Word.nullPointer();
    private int count;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ParallelCompactionPlan() {
    }

    /** Allocates the plan for the chunks of {@code space}, returns false if there is no memory. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public boolean allocate(Space space) {
        assert entries.isNull();
        int n = 0;
        for (AlignedHeapChunk.AlignedHeader c = space.getFirstAlignedHeapChunk(); c.isNonNull(); c = HeapChunk.getNext(c)) {
            n++;
        }
        if (n == 0) {
            return false;
        }
        entries = UntrackedNullableNativeMemory.calloc(Word.unsigned(n).multiply(ENTRY_SIZE));
        if (entries.isNull()) {
            return false;
        }
        count = n;
        int i = 0;
        for (AlignedHeapChunk.AlignedHeader c = space.getFirstAlignedHeapChunk(); c.isNonNull(); c = HeapChunk.getNext(c)) {
            Pointer e = entry(i);
            e.writeWord(CHUNK, c);
            e.writeInt(FIRST_TARGET, -1);
            e.writeInt(LAST_TARGET, -1);
            i++;
        }
        return true;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void free() {
        UntrackedNullableNativeMemory.free(entries);
        entries = Word.nullPointer();
        count = 0;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public boolean isAllocated() {
        return entries.isNonNull();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public int getCount() {
        return count;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private Pointer entry(int index) {
        assert index >= 0 && index < count;
        return entries.add(Word.unsigned(index).multiply(ENTRY_SIZE));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public AlignedHeapChunk.AlignedHeader getChunk(int index) {
        return entry(index).readWord(CHUNK);
    }

    /** Records that objects of chunk {@code source} move to chunk {@code target}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void recordTarget(int source, int target) {
        assert target <= source : "objects must not move to later chunks";
        Pointer e = entry(source);
        if (e.readInt(FIRST_TARGET) < 0) {
            e.writeInt(FIRST_TARGET, target);
        }
        assert e.readInt(LAST_TARGET) <= target : "targets must be in list order";
        e.writeInt(LAST_TARGET, target);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setLiveBytes(int index, UnsignedWord bytes) {
        entry(index).writeInt(LIVE_BYTES, NumUtil.safeToInt(bytes.rawValue()));
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    UnsignedWord getLiveBytes(int index) {
        return Word.unsigned(entry(index).readInt(LIVE_BYTES));
    }

    /**
     * Records that all objects of chunk {@code index} move to consecutive addresses starting at
     * {@code base}, so that their new addresses can be computed in parallel.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setRelocationBase(int index, Pointer base) {
        entry(index).writeWord(RELOCATION_BASE, base);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public Pointer getRelocationBase(int index) {
        return entry(index).readWord(RELOCATION_BASE);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setFinalTop(int index, Pointer top) {
        entry(index).writeWord(FINAL_TOP, top);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public Pointer getFinalTop(int index) {
        return entry(index).readWord(FINAL_TOP);
    }

    /**
     * Waits until all other chunks that objects of chunk {@code index} move to have been evacuated.
     * Chunks are handed out in list order and only wait for earlier chunks, so the earliest chunk
     * that is not done can always proceed.
     * <p>
     * Memory ordering: the compare-and-swap that reads the flag is an acquire (and a release) on
     * AArch64, so this thread's writes into the target chunk cannot become visible before the
     * owner of that chunk has finished reading the objects it moved out.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void awaitTargets(int index) {
        Pointer e = entry(index);
        int first = e.readInt(FIRST_TARGET);
        int last = e.readInt(LAST_TARGET);
        if (first < 0) {
            return;
        }
        for (int t = first; t <= last; t++) {
            if (t == index) {
                continue;
            }
            Pointer target = entry(t);
            while (!target.logicCompareAndSwapInt(DONE, 1, 1, LocationIdentity.ANY_LOCATION)) {
                PauseNode.pause();
            }
        }
    }

    /**
     * Marks chunk {@code index} as evacuated. Memory ordering: the compare-and-swap is a release (and
     * an acquire) on AArch64, so all reads and writes of the moved objects happen before another
     * thread can see the flag.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void markDone(int index) {
        boolean set = entry(index).logicCompareAndSwapInt(DONE, 0, 1, LocationIdentity.ANY_LOCATION);
        assert set : "chunk compacted twice";
    }
}
