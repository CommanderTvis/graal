/*
 * Copyright (c) 2013, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.genscavenge;

import static com.oracle.svm.shared.Uninterruptible.CORE_GC_CODE;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.SLOW_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.VERY_SLOW_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.probability;

import com.oracle.svm.guest.staging.core.hub.LayoutEncoding;
import com.oracle.svm.shared.config.ObjectLayout;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.ObjectAccess;
import org.graalvm.word.impl.Word;

import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.core.genscavenge.parallel.ParallelGC;
import com.oracle.svm.core.genscavenge.remset.RememberedSet;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.core.identityhashcode.IdentityHashCodeSupport;
import com.oracle.svm.core.thread.VMOperation;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.UnsignedUtils;

import jdk.graal.compiler.api.replacements.Fold;

/** Promotes individual objects or whole heap chunks to a target {@link Space}. */
public class ObjectPromoter {
    /** Promote an aligned Object to the target Space. */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CORE_GC_CODE, mayBeInlined = true)
    static Object copyAlignedObject(Object original, Space originalSpace, Space targetSpace) {
        assert ObjectHeaderImpl.isAlignedObject(original);
        assert originalSpace.isFromSpace() || (originalSpace == targetSpace && targetSpace.isCompactingOldSpace());

        if (ParallelGC.isEnabled()) {
            return copyAlignedObjectParallel(original, targetSpace);
        }
        Object copy = doCopyAlignedObject(original, originalSpace, targetSpace);
        if (copy != null) {
            ObjectHeaderImpl.installForwardingPointer(original, copy);
        }
        return copy;
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CORE_GC_CODE, mayBeInlined = true)
    private static Object doCopyAlignedObject(Object originalObj, Space originalSpace, Space targetSpace) {
        assert VMOperation.isGCInProgress();
        assert ObjectHeaderImpl.isAlignedObject(originalObj);
        assert !ObjectHeaderImpl.isMarked(originalObj) : "must never copy a marked object";
        assert !GCImpl.getGCImpl().mustSweep(AlignedHeapChunk.getEnclosingChunk(originalObj), originalSpace);

        UnsignedWord originalSize = LayoutEncoding.getSizeFromObjectInlineInGC(originalObj, false);
        UnsignedWord copySize = originalSize;
        boolean addIdentityHashField = false;
        if (ObjectLayout.singleton().isIdentityHashFieldOptional()) {
            ObjectHeader oh = Heap.getHeap().getObjectHeader();
            Word header = oh.readHeaderFromObject(originalObj);
            if (probability(SLOW_PATH_PROBABILITY, ObjectHeaderImpl.hasIdentityHashFromAddressInline(header))) {
                addIdentityHashField = true;
                copySize = LayoutEncoding.getSizeFromObjectInlineInGC(originalObj, true);
                assert copySize.aboveOrEqual(originalSize);
            }
        }

        Pointer copyMemory = allocateMemory(copySize, targetSpace);
        if (probability(VERY_SLOW_PATH_PROBABILITY, copyMemory.isNull())) {
            return null;
        }

        /*
         * This does a direct memory copy, without regard to whether the copied data contains object
         * references. That's okay, because all references in the copy are visited and overwritten
         * later on anyways (the card table is also updated at that point if necessary).
         */
        Pointer originalMemory = Word.objectToUntrackedPointer(originalObj);
        UnmanagedMemoryUtil.copyLongsForward(originalMemory, copyMemory, originalSize);

        Object copy = copyMemory.toObjectNonNull();
        if (probability(SLOW_PATH_PROBABILITY, addIdentityHashField)) {
            // Must do first: ensures correct object size below and in other places
            int value = IdentityHashCodeSupport.computeHashCodeFromAddress(originalObj);
            int offset = LayoutEncoding.getIdentityHashOffset(copy);
            ObjectAccess.writeInt(copy, offset, value, IdentityHashCodeSupport.IDENTITY_HASHCODE_LOCATION);
            ObjectHeaderImpl.getObjectHeaderImpl().setIdentityHashInField(copy);
        }
        if (targetSpace.isOldSpace()) {
            if (SerialGCOptions.useCompactingOldGen() && GCImpl.getGCImpl().isCompleteCollection()) {
                /*
                 * In a compacting complete collection, the remembered set bit is set already during
                 * marking and the first object table is built later during fix-up.
                 */
            } else {
                /*
                 * If an object was copied to the old generation, its remembered set bit must be set
                 * and the first object table must be updated (even when copying from old to old).
                 */
                AlignedHeapChunk.AlignedHeader copyChunk = AlignedHeapChunk.getEnclosingChunk(copy);
                RememberedSet.get().enableRememberedSetForObject(copyChunk, copy, copySize);
            }
        }
        return copy;
    }

    /**
     * Copies an object with the parallel GC, where several GC threads can try to copy the same
     * object at the same time. Each one allocates memory for a copy in its own allocation chunk and
     * tries to install a forwarding pointer with an atomic operation. The thread that wins copies the
     * object, the others take back their allocation and use the winner's copy.
     *
     * Another thread may forward the object at any time, which overwrites the eight bytes at the hub
     * offset (with compressed references, that includes the first field or the array length). So
     * these bytes are read once and everything that depends on them is derived from that snapshot.
     */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CORE_GC_CODE, mayBeInlined = true)
    private static Object copyAlignedObjectParallel(Object original, Space targetSpace) {
        assert VMOperation.isGCInProgress();
        Pointer originalMemory = Word.objectToUntrackedPointer(original);
        long eightHeaderBytes = ObjectHeaderImpl.readEightHeaderBytes(originalMemory);
        Word originalHeader = ObjectHeaderImpl.headerFromEightHeaderBytes(eightHeaderBytes);
        ObjectHeaderImpl ohi = ObjectHeaderImpl.getObjectHeaderImpl();
        if (ObjectHeaderImpl.isForwardedHeader(originalHeader)) {
            return ohi.getForwardedObjectFromEightHeaderBytes(eightHeaderBytes);
        }
        assert ObjectHeaderImpl.isAlignedHeader(originalHeader) && !ObjectHeaderImpl.isMarkedHeader(originalHeader);

        UnsignedWord originalSize = LayoutEncoding.getSizeFromHeaderInGC(original, originalHeader, eightHeaderBytes, false);
        UnsignedWord copySize = originalSize;
        boolean addIdentityHashField = false;
        if (ObjectLayout.singleton().isIdentityHashFieldOptional()) {
            if (probability(SLOW_PATH_PROBABILITY, ObjectHeaderImpl.hasIdentityHashFromAddressInline(originalHeader))) {
                addIdentityHashField = true;
                copySize = LayoutEncoding.getSizeFromHeaderInGC(original, originalHeader, eightHeaderBytes, true);
                assert copySize.aboveOrEqual(originalSize);
            }
        }

        Pointer copyMemory = allocateMemoryParallel(copySize, targetSpace);
        if (probability(VERY_SLOW_PATH_PROBABILITY, copyMemory.isNull())) {
            return null;
        }

        /*
         * Write the header of the copy before publishing it: other threads only read the header
         * of a copy, for example the remembered set bit to decide whether it is young.
         *
         * Memory ordering: the forwarding compare-and-swap below releases this write on AArch64,
         * see ObjectHeaderImpl.installForwardingPointerParallel. The rest of the copy is written
         * after publication: in a young collection, it is scanned by this thread or by a thread that
         * takes its region from the work queue under the mutex (acquire), never by a thread that
         * merely found the forwarding header. In a compacting collection, see publishMarked below.
         */
        long copyHeaderBytes = targetSpace.isOldSpace() ? ObjectHeaderImpl.setRememberedSetBit(eightHeaderBytes) : eightHeaderBytes;
        if (probability(SLOW_PATH_PROBABILITY, addIdentityHashField)) {
            copyHeaderBytes = ObjectHeaderImpl.setIdentityHashInField(copyHeaderBytes);
        }
        /*
         * A compacting complete collection marks objects instead of copying them, except to add an
         * identity hash code field. A thread that loses the race would mark the copy and scan it
         * before its fields are copied, so the copy is published marked and pushed by the winner.
         */
        boolean publishMarked = SerialGCOptions.useCompactingOldGen() && GCImpl.getGCImpl().isCompleteCollection();
        if (publishMarked) {
            copyHeaderBytes = ObjectHeaderImpl.setMarkedBits(copyHeaderBytes);
        }
        ObjectHeaderImpl.writeEightHeaderBytes(copyMemory, copyHeaderBytes);
        Object copy = copyMemory.toObjectNonNull();
        Object forwarded = ohi.installForwardingPointerParallel(originalMemory, eightHeaderBytes, originalSize, copy);
        if (forwarded != copy) {
            /* Another thread copied the object first. */
            retractAllocationParallel(copySize, targetSpace);
            return forwarded;
        }

        /* This thread won the race: copy the rest of the object. */
        int hubOffset = ObjectHeaderImpl.getHubOffsetInGC();
        if (hubOffset > 0) {
            UnmanagedMemoryUtil.copyLongsForward(originalMemory, copyMemory, Word.unsigned(hubOffset));
        }
        int offset = hubOffset + Long.BYTES;
        UnmanagedMemoryUtil.copyLongsForward(originalMemory.add(offset), copyMemory.add(offset), originalSize.subtract(offset));

        if (probability(SLOW_PATH_PROBABILITY, addIdentityHashField)) {
            /*
             * The header already says that the hash code is in the field: other threads may mark the
             * copy as soon as it is published, so this thread must not write the header anymore.
             * The field can be in a gap between other fields, so write it after copying them.
             */
            AlignedHeapChunk.AlignedHeader originalChunk = AlignedHeapChunk.getEnclosingChunkFromObjectPointer(originalMemory);
            long salt = HeapChunk.getIdentityHashSalt(originalChunk).rawValue();
            int value = IdentityHashCodeSupport.computeHashCodeFromAddress((Word) originalMemory, salt);
            ObjectAccess.writeInt(copy, LayoutEncoding.getIdentityHashOffset(copy), value, IdentityHashCodeSupport.IDENTITY_HASHCODE_LOCATION);
        }

        if (publishMarked) {
            GCImpl.getGCImpl().pushMarkedObject(copy);
        } else if (targetSpace.isOldSpace()) {
            /*
             * The allocation chunk belongs to this thread, so it can update the first object table.
             * In a compacting complete collection, it is built later during fix-up.
             */
            AlignedHeapChunk.AlignedHeader copyChunk = AlignedHeapChunk.getEnclosingChunk(copy);
            RememberedSet.get().enableRememberedSetForObject(copyChunk, copy, copySize);
        }
        return copy;
    }

    /** Allocates memory in the current thread's allocation buffer for {@code targetSpace}. */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CORE_GC_CODE, mayBeInlined = true)
    private static Pointer allocateMemoryParallel(UnsignedWord objectSize, Space targetSpace) {
        if (!ParallelGC.singleton().isInParallelPhase()) {
            return allocateExactlyInSequentialPhase(objectSize, targetSpace);
        }
        Pointer result = ParallelGC.singleton().tryAllocateInBuffer(targetSpace.getAge(), objectSize, getFillerReserve());
        if (result.isNonNull()) {
            return result;
        }
        return allocateInNewBufferParallel(objectSize, targetSpace);
    }

    /**
     * Gives the current thread a new allocation buffer, carved from the last chunk of
     * {@code targetSpace} like the allocations of the serial GC, so that the parallel GC uses about
     * as many chunks as the serial GC.
     */
    @Uninterruptible(reason = CORE_GC_CODE)
    private static Pointer allocateInNewBufferParallel(UnsignedWord objectSize, Space targetSpace) {
        ParallelGC parallelGC = ParallelGC.singleton();
        int age = targetSpace.getAge();
        UnsignedWord needed = objectSize.add(getFillerReserve());
        UnsignedWord wanted = UnsignedUtils.max(needed, Word.unsigned(ParallelGC.ALLOCATION_BUFFER_SIZE));
        parallelGC.lock();
        try {
            Pointer top = parallelGC.getBufferTop(age);
            if (top.isNonNull()) {
                fillAllocationBufferEnd(top, parallelGC.getBufferEnd(age), age);
                parallelGC.finishBuffer(age);
            }

            Pointer start = Word.nullPointer();
            UnsignedWord size = wanted;
            AlignedHeapChunk.AlignedHeader chunk = targetSpace.getLastAlignedHeapChunk();
            if (chunk.isNonNull() && !AlignedHeapChunk.hasPinnedObjects(chunk)) {
                /* Not using chunks with pinned objects, see allocateMemory. */
                UnsignedWord available = HeapChunk.availableObjectMemory(chunk);
                if (available.aboveOrEqual(needed)) {
                    size = UnsignedUtils.min(wanted, available);
                    start = AlignedHeapChunk.tryAllocateMemory(chunk, size);
                }
            }
            if (start.isNull()) {
                chunk = requestAlignedHeapChunkParallel(targetSpace);
                if (chunk.isNull()) {
                    return Word.nullPointer();
                }
                size = wanted;
                start = AlignedHeapChunk.tryAllocateMemory(chunk, size);
                assert start.isNonNull();
            }
            parallelGC.startBuffer(age, start, start.add(size));
        } finally {
            parallelGC.unlock();
        }
        return parallelGC.tryAllocateInBuffer(age, objectSize, getFillerReserve());
    }

    /**
     * Allocation of the main GC thread outside the parallel phase, for example while it scans roots.
     * Like the serial GC, it does not reserve memory beyond the object, because code that walks
     * chunks up to their top, such as the scan of dirty cards, runs in this phase. The worker
     * threads wait in this phase, so the common case of growing the buffer at the top of the last
     * chunk needs no lock.
     */
    @Uninterruptible(reason = CORE_GC_CODE)
    private static Pointer allocateExactlyInSequentialPhase(UnsignedWord objectSize, Space targetSpace) {
        ParallelGC parallelGC = ParallelGC.singleton();
        int age = targetSpace.getAge();
        Pointer bufferTop = parallelGC.getBufferTop(age);
        AlignedHeapChunk.AlignedHeader lastChunk = targetSpace.getLastAlignedHeapChunk();
        if (bufferTop.isNonNull() && lastChunk.isNonNull() && bufferTop.equal(HeapChunk.getTopPointer(lastChunk)) && !AlignedHeapChunk.hasPinnedObjects(lastChunk)) {
            Pointer result = AlignedHeapChunk.tryAllocateMemory(lastChunk, objectSize);
            if (result.isNonNull()) {
                parallelGC.extendFullBuffer(age, result.add(objectSize));
                return result;
            }
        }
        parallelGC.lock();
        try {
            Pointer start = Word.nullPointer();
            AlignedHeapChunk.AlignedHeader chunk = targetSpace.getLastAlignedHeapChunk();
            if (chunk.isNonNull() && !AlignedHeapChunk.hasPinnedObjects(chunk)) {
                start = AlignedHeapChunk.tryAllocateMemory(chunk, objectSize);
            }
            if (start.isNull()) {
                chunk = requestAlignedHeapChunkParallel(targetSpace);
                if (chunk.isNull()) {
                    return Word.nullPointer();
                }
                start = AlignedHeapChunk.tryAllocateMemory(chunk, objectSize);
                assert start.isNonNull();
            }

            Pointer top = parallelGC.getBufferTop(age);
            if (top.isNonNull() && top.equal(start)) {
                /* Contiguous with the buffer: no need to start a new one. */
                parallelGC.extendFullBuffer(age, start.add(objectSize));
            } else {
                if (top.isNonNull()) {
                    fillAllocationBufferEnd(top, parallelGC.getBufferEnd(age), age);
                    parallelGC.finishBuffer(age);
                }
                parallelGC.startBuffer(age, start, start);
                parallelGC.extendFullBuffer(age, start.add(objectSize));
            }
            return start;
        } finally {
            parallelGC.unlock();
        }
    }

    @Uninterruptible(reason = CORE_GC_CODE)
    private static AlignedHeapChunk.AlignedHeader requestAlignedHeapChunkParallel(Space targetSpace) {
        assert ParallelGC.singleton().getMutex().isOwner(true);
        AlignedHeapChunk.AlignedHeader chunk;
        if (targetSpace.isYoungSpace()) {
            assert targetSpace.isSurvivorSpace();
            chunk = HeapImpl.getHeapImpl().getYoungGeneration().requestAlignedSurvivorChunk();
        } else {
            chunk = HeapImpl.getHeapImpl().getOldGeneration().requestAlignedChunk();
        }
        if (chunk.isNonNull()) {
            targetSpace.appendAlignedHeapChunkUnsafe(chunk);
        }
        return chunk;
    }

    /** Takes back the latest allocation in the current thread's allocation buffer. */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CORE_GC_CODE, mayBeInlined = true)
    private static void retractAllocationParallel(UnsignedWord objectSize, Space targetSpace) {
        /* Only threads in the parallel phase can lose the race to copy an object. */
        assert ParallelGC.singleton().isInParallelPhase();
        ParallelGC.singleton().retractInBuffer(targetSpace.getAge(), objectSize);
    }

    /**
     * Fills the unused end [top, end) of an allocation buffer of the parallel GC in the space with
     * the given age with a filler object, so that the heap can be walked.
     */
    @Uninterruptible(reason = CORE_GC_CODE)
    public static void fillAllocationBufferEnd(Pointer top, Pointer end, int age) {
        UnsignedWord size = end.subtract(top);
        if (size.equal(0)) {
            return;
        }
        boolean oldSpace = age == OldGeneration.getAge();
        FillerObjectUtil.writeFillerObjectAt(top, size, oldSpace, false);
        if (oldSpace && !(SerialGCOptions.useCompactingOldGen() && GCImpl.getGCImpl().isCompleteCollection())) {
            /* Like other objects in the old generation, the filler needs first object table entries. */
            AlignedHeapChunk.AlignedHeader chunk = AlignedHeapChunk.getEnclosingChunkFromObjectPointer(top);
            RememberedSet.get().enableRememberedSetForObject(chunk, top.toObjectNonNull(), size);
        }
    }

    /**
     * The space at the end of an allocation buffer that is kept free so that a filler object always
     * fits, like for TLABs (see {@link TlabSupport}).
     */
    @Fold
    static UnsignedWord getFillerReserve() {
        int minSize = FillerObjectUtil.instanceMinSize();
        int alignment = ObjectLayout.singleton().getAlignment();
        return (minSize > alignment) ? Word.unsigned(minSize) : Word.zero();
    }

    @Uninterruptible(reason = CORE_GC_CODE)
    static void promoteAlignedChunkWithPinnedObjectsBeforeSweeping(AlignedHeapChunk.AlignedHeader chunk, Space originalSpace, Space targetSpace) {
        assert targetSpace != originalSpace && originalSpace.isFromSpace();
        assert GCImpl.getGCImpl().mustSweep(chunk, originalSpace);

        originalSpace.extractAlignedHeapChunk(chunk);
        targetSpace.appendAlignedHeapChunk(chunk);

        /* If necessary, the remembered set will be rebuilt while sweeping. */
    }

    /** Promote an UnalignedHeapChunk by moving it to the target Space. */
    @Uninterruptible(reason = CORE_GC_CODE)
    static void promoteUnalignedHeapChunk(UnalignedHeapChunk.UnalignedHeader chunk, Space originalSpace, Space targetSpace) {
        assert targetSpace != originalSpace && originalSpace.isFromSpace();

        if (ParallelGC.isEnabled()) {
            /* Other GC threads read the space of the chunk without the lock, so never set it to null. */
            assert ParallelGC.singleton().getMutex().isOwner(true);
            originalSpace.moveUnalignedHeapChunk(chunk, targetSpace);
        } else {
            originalSpace.extractUnalignedHeapChunk(chunk);
            targetSpace.appendUnalignedHeapChunk(chunk);
        }

        if (targetSpace.isOldSpace()) {
            if (originalSpace.isYoungSpace()) {
                RememberedSet.get().enableRememberedSetForChunk(chunk);
            } else {
                assert originalSpace.isOldSpace();
                RememberedSet.get().clearRememberedSet(chunk);
            }
        }
        if (ParallelGC.isEnabled()) {
            ParallelGC.singleton().push(chunk);
        }
    }

    /**
     * Allocate memory from an AlignedHeapChunk in the target Space.
     */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = CORE_GC_CODE, mayBeInlined = true)
    private static Pointer allocateMemory(UnsignedWord objectSize, Space targetSpace) {
        Pointer result = Word.nullPointer();
        /* Fast-path: try allocating in the last chunk. */
        AlignedHeapChunk.AlignedHeader oldChunk = targetSpace.getLastAlignedHeapChunk();
        if (oldChunk.isNonNull() && !AlignedHeapChunk.hasPinnedObjects(oldChunk)) {
            /*
             * Not copying into chunks with pinned objects to avoid future fragmentation and
             * sweeping effort. All-pinned chunks can also have uncommitted pages.
             */
            result = AlignedHeapChunk.tryAllocateMemory(oldChunk, objectSize);
        }
        if (result.isNonNull()) {
            return result;
        }
        /* Slow-path: try allocating a new chunk for the requested memory. */
        return allocateInNewChunk(objectSize, targetSpace);
    }

    @Uninterruptible(reason = CORE_GC_CODE)
    private static Pointer allocateInNewChunk(UnsignedWord objectSize, Space targetSpace) {
        AlignedHeapChunk.AlignedHeader newChunk = requestAlignedHeapChunk(targetSpace);
        if (newChunk.isNonNull()) {
            return AlignedHeapChunk.tryAllocateMemory(newChunk, objectSize);
        }
        return Word.nullPointer();
    }

    @Uninterruptible(reason = CORE_GC_CODE)
    private static AlignedHeapChunk.AlignedHeader requestAlignedHeapChunk(Space targetSpace) {
        AlignedHeapChunk.AlignedHeader chunk;
        if (targetSpace.isYoungSpace()) {
            assert targetSpace.isSurvivorSpace();
            chunk = HeapImpl.getHeapImpl().getYoungGeneration().requestAlignedSurvivorChunk();
        } else {
            chunk = HeapImpl.getHeapImpl().getOldGeneration().requestAlignedChunk();
        }
        if (chunk.isNonNull()) {
            targetSpace.appendAlignedHeapChunk(chunk);
        }
        return chunk;
    }
}
