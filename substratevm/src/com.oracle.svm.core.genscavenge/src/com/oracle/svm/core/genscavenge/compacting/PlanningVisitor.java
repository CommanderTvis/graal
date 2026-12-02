/*
 * Copyright (c) 2023, 2024, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.svm.core.genscavenge.HeapChunk.CHUNK_HEADER_TOP_IDENTITY;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.shared.config.ObjectLayout;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.genscavenge.AlignedHeapChunk;
import com.oracle.svm.core.genscavenge.GCImpl;
import com.oracle.svm.core.genscavenge.HeapChunk;
import com.oracle.svm.core.genscavenge.ObjectHeaderImpl;
import com.oracle.svm.core.genscavenge.Space;
import com.oracle.svm.core.genscavenge.remset.BrickTable;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.shared.Uninterruptible;

/**
 * Decides where live objects will be moved during compaction and stores this information in gaps
 * between them using {@link ObjectMoveInfo} so that {@link ObjectFixupVisitor},
 * {@link CompactingVisitor} and {@link SweepingVisitor} can update references and move live objects
 * or overwrite dead objects.
 */
public final class PlanningVisitor implements AlignedHeapChunk.Visitor {
    private final Space space;
    private AlignedHeapChunk.AlignedHeader allocChunk;
    private Pointer allocPointer;
    /** The index of {@link #allocChunk} in list order, and the plan, with the parallel GC. */
    private int allocIndex;
    private ParallelCompactionPlan plan;

    @Platforms(Platform.HOSTED_ONLY.class)
    public PlanningVisitor(Space compactingSpace) {
        this.space = compactingSpace;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void init() {
        init(null);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void init(ParallelCompactionPlan parallelPlan) {
        this.allocChunk = space.getFirstAlignedHeapChunk();
        this.allocPointer = AlignedHeapChunk.getObjectsStart(allocChunk);
        this.allocIndex = 0;
        this.plan = parallelPlan;
    }

    @Override
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void visitChunk(AlignedHeapChunk.AlignedHeader chunk) {
        visitChunk(chunk, true);
    }

    /**
     * Finds the sequences of live objects of a chunk, without assigning new addresses to them. Used
     * by the threads of the parallel GC, which can do this for different chunks at the same time:
     * it only accesses the chunk itself.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void findObjectSequences(ParallelCompactionPlan parallelPlan, int chunkIndex) {
        visitChunk(parallelPlan.getChunk(chunkIndex), false, parallelPlan, chunkIndex);
    }

    /**
     * Assigns new addresses to the object sequences of a chunk that {@link #findObjectSequences}
     * has found, in the same way as {@link #visitChunk(AlignedHeapChunk.AlignedHeader)} would. Must
     * be called for all chunks in list order, on one thread, after {@link #init(ParallelCompactionPlan)}.
     * <p>
     * Like the summary phase of HotSpot's PSParallelCompact, which works per region instead of per
     * object: if all live objects of a chunk fit at the current allocation point, they move there
     * together, so this pass only records where the chunk's live objects start (and the
     * sequences' new addresses are computed in parallel by {@link #relocate}). Only for chunks
     * whose objects need more than one target chunk, it follows the links between sequences.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public void assignNewAddresses(AlignedHeapChunk.AlignedHeader chunk, int chunkIndex) {
        boolean sweeping = GCImpl.getGCImpl().mustSweep(chunk, space);
        if (sweeping) {
            plan.setFinalTop(chunkIndex, HeapChunk.getTopPointer(chunk));
            if (chunk.equal(allocChunk)) {
                allocPointer = getSweptChunkAllocationPointer(chunk);
            }
            return;
        }
        plan.setFinalTop(chunkIndex, AlignedHeapChunk.getObjectsStart(chunk));
        UnsignedWord liveBytes = plan.getLiveBytes(chunkIndex);
        if (liveBytes.equal(0)) {
            return;
        }
        if (!allocChunk.getAllPinned() && allocPointer.add(liveBytes).belowOrEqual(AlignedHeapChunk.getObjectsEnd(allocChunk))) {
            /* Same result as allocating each sequence in turn, as below. */
            plan.setRelocationBase(chunkIndex, allocPointer);
            allocPointer = allocPointer.add(liveBytes);
            recordAllocation();
            plan.recordTarget(chunkIndex, allocIndex);
            return;
        }
        Pointer objSeq = AlignedHeapChunk.getObjectsStart(chunk);
        while (objSeq.isNonNull()) {
            UnsignedWord size = ObjectMoveInfo.getObjectSeqSize(objSeq);
            if (size.notEqual(0)) {
                Pointer newAddress = allocate(size, chunk);
                ObjectMoveInfo.setNewAddress(objSeq, newAddress);
                plan.recordTarget(chunkIndex, allocIndex);
            }
            objSeq = ObjectMoveInfo.getNextObjectSeqAddress(objSeq);
        }
    }

    /**
     * Sets the new addresses of the object sequences of a chunk whose live objects all move to
     * consecutive addresses starting at {@code base}. Different threads can do this for different
     * chunks at the same time.
     */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static void relocate(AlignedHeapChunk.AlignedHeader chunk, Pointer base) {
        Pointer objSeq = AlignedHeapChunk.getObjectsStart(chunk);
        while (objSeq.isNonNull()) {
            if (ObjectMoveInfo.getObjectSeqSize(objSeq).notEqual(0)) {
                ObjectMoveInfo.setNewAddress(objSeq, base.add(ObjectMoveInfo.getNewAddressOffset(objSeq)));
            }
            objSeq = ObjectMoveInfo.getNextObjectSeqAddress(objSeq);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private void visitChunk(AlignedHeapChunk.AlignedHeader chunk, boolean assignAddresses) {
        visitChunk(chunk, assignAddresses, null, -1);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private void visitChunk(AlignedHeapChunk.AlignedHeader chunk, boolean assignAddresses, ParallelCompactionPlan parallelPlan, int chunkIndex) {
        boolean sweeping = GCImpl.getGCImpl().mustSweep(chunk, space);
        Pointer initialTop = HeapChunk.getTopPointer(chunk); // top doesn't move until we are done

        Pointer objSeq = AlignedHeapChunk.getObjectsStart(chunk);
        UnsignedWord gapSize = Word.zero();
        UnsignedWord objSeqSize = Word.zero();
        UnsignedWord brickIndex = Word.zero();
        UnsignedWord liveBytes = Word.zero();

        /* Initialize the move info structure at the chunk's object start location. */
        ObjectMoveInfo.setNewAddress(objSeq, objSeq);
        ObjectMoveInfo.setObjectSeqSize(objSeq, Word.zero());
        ObjectMoveInfo.setNextObjectSeqOffset(objSeq, Word.zero());

        BrickTable.setEntry(chunk, brickIndex, objSeq);

        Pointer p = objSeq;
        while (p.belowThan(initialTop)) {
            ObjectHeader oh = Heap.getHeap().getObjectHeader();
            Word header = oh.readHeaderFromPointer(p);

            UnsignedWord objSize;
            if (ObjectHeaderImpl.isForwardedHeader(header)) {
                /*
                 * If an object was copied from a chunk that won't be swept and forwarding was put
                 * in place, it must have been because we needed to add an identity hash code field
                 * to the object. We need the object's original size here.
                 */
                ObjectHeaderImpl ohi = ObjectHeaderImpl.getObjectHeaderImpl();
                assert !sweeping && ohi.hasOptionalIdentityHashField(ohi.readHeaderFromObject(ohi.getForwardedObject(p, header)));
                objSize = ohi.getForwardedObjectOriginalSizeInlineInGC(p, header);
            } else {
                objSize = LayoutEncoding.getSizeFromObjectInlineInGC(p.toObjectNonNull());
            }

            if (ObjectHeaderImpl.isMarkedHeader(header)) {
                /*
                 * Adding the optional identity hash field would increase an object's size, so we
                 * should have copied all objects that need one during marking instead.
                 */
                assert sweeping || !ObjectLayout.singleton().isIdentityHashFieldOptional() ||
                                !ObjectHeaderImpl.hasIdentityHashFromAddressInline(header);

                if (gapSize.notEqual(0)) { // end of a gap, start of an object sequence
                    // Link previous move info to here.
                    ObjectMoveInfo.setNextObjectSeqOffset(objSeq, p.subtract(objSeq));

                    // Initialize new move info.
                    objSeq = p;
                    ObjectMoveInfo.setNextObjectSeqOffset(objSeq, Word.zero());

                    gapSize = Word.zero();
                }

                objSeqSize = objSeqSize.add(objSize);

            } else { // not marked, i.e. not alive and start of a gap of yet unknown size
                if (objSeqSize.notEqual(0)) { // end of an object sequence
                    setNewAddressOrOffset(objSeq, objSeqSize, liveBytes, sweeping, assignAddresses, chunk);
                    liveBytes = liveBytes.add(objSeqSize);
                    ObjectMoveInfo.setObjectSeqSize(objSeq, objSeqSize);

                    objSeqSize = Word.zero();

                    /* Set brick table entries. */
                    UnsignedWord currentBrick = BrickTable.getIndex(chunk, p);
                    while (brickIndex.belowThan(currentBrick)) {
                        brickIndex = brickIndex.add(1);
                        BrickTable.setEntry(chunk, brickIndex, objSeq);
                    }
                }
                gapSize = gapSize.add(objSize);
            }
            p = p.add(objSize);
        }
        assert gapSize.equal(0) || objSeqSize.equal(0);

        if (gapSize.notEqual(0)) { // truncate gap at chunk end
            UnsignedWord newTopOffset = chunk.getTopOffset(CHUNK_HEADER_TOP_IDENTITY).subtract(gapSize);
            chunk.setTopOffset(newTopOffset, CHUNK_HEADER_TOP_IDENTITY);
        } else if (objSeqSize.notEqual(0)) {
            setNewAddressOrOffset(objSeq, objSeqSize, liveBytes, sweeping, assignAddresses, chunk);
            liveBytes = liveBytes.add(objSeqSize);
            ObjectMoveInfo.setObjectSeqSize(objSeq, objSeqSize);
        }

        if (assignAddresses && sweeping && chunk.equal(allocChunk)) {
            allocPointer = getSweptChunkAllocationPointer(chunk);
        }
        if (parallelPlan != null) {
            parallelPlan.setLiveBytes(chunkIndex, liveBytes);
        }

        /* Set remaining brick table entries at chunk end. */
        brickIndex = brickIndex.add(1);
        while (brickIndex.belowThan(BrickTable.getLength())) {
            BrickTable.setEntry(chunk, brickIndex, objSeq);
            brickIndex = brickIndex.add(1);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private void setNewAddressOrOffset(Pointer objSeq, UnsignedWord objSeqSize, UnsignedWord liveBytesBefore, boolean sweeping, boolean assignAddresses, AlignedHeapChunk.AlignedHeader chunk) {
        if (sweeping) {
            ObjectMoveInfo.setNewAddress(objSeq, objSeq);
        } else if (assignAddresses) {
            ObjectMoveInfo.setNewAddress(objSeq, allocate(objSeqSize, chunk));
        } else {
            ObjectMoveInfo.setNewAddressOffset(objSeq, liveBytesBefore);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private Pointer allocate(UnsignedWord size, AlignedHeapChunk.AlignedHeader currentChunk) {
        assert size.belowOrEqual(AlignedHeapChunk.getUsableSizeForObjects());
        Pointer p;
        if (!allocChunk.getAllPinned()) { // using this chunk would pin arbitrary objects
            p = allocPointer;
            allocPointer = p.add(size);
            if (allocPointer.belowOrEqual(AlignedHeapChunk.getObjectsEnd(allocChunk))) {
                recordAllocation();
                return p;
            }
        }
        do {
            do {
                assert !allocChunk.equal(currentChunk) : "must not advance past currently processed chunk";
                allocChunk = HeapChunk.getNext(allocChunk);
                allocIndex++;
                assert allocChunk.isNonNull();
            } while (allocChunk.getAllPinned());

            if (GCImpl.getGCImpl().mustSweep(allocChunk, space)) {
                p = getSweptChunkAllocationPointer(allocChunk);
            } else {
                p = AlignedHeapChunk.getObjectsStart(allocChunk);
            }
            allocPointer = p.add(size);
        } while (allocPointer.aboveThan(AlignedHeapChunk.getObjectsEnd(allocChunk)));
        recordAllocation();
        return p;
    }

    /** With the parallel GC, remembers how far the chunk that was just allocated in will be filled. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private void recordAllocation() {
        if (plan != null) {
            plan.setFinalTop(allocIndex, allocPointer);
        }
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private Pointer getSweptChunkAllocationPointer(AlignedHeapChunk.AlignedHeader chunk) {
        assert GCImpl.getGCImpl().mustSweep(chunk, space);
        if (GCImpl.getGCImpl().isOutOfMemoryCollection() && !chunk.getAllPinned()) {
            return HeapChunk.getTopPointer(chunk);
        }
        /*
         * Continue allocation for compaction in the next chunk. Moving in other objects is likely
         * to increase future fragmentation and sweeping effort until the chunk can participate in
         * compaction again.
         */
        return AlignedHeapChunk.getObjectsEnd(chunk);
    }
}
