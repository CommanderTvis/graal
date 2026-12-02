/*
 * Copyright (c) 2014, 2017, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.svm.core.heap.ReferenceInternals.getReferentFieldAddress;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.SLOW_PATH_PROBABILITY;
import static jdk.graal.compiler.nodes.extended.BranchProbabilityNode.probability;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.SoftReference;

import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.impl.Word;

import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.shared.config.ObjectLayout;
import com.oracle.svm.core.genscavenge.parallel.ParallelGC;
import com.oracle.svm.core.genscavenge.remset.RememberedSet;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.guest.staging.core.heap.ObjectHeader;
import com.oracle.svm.guest.staging.core.heap.ObjectReferenceVisitor;
import com.oracle.svm.core.heap.ReferenceInternals;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.metaspace.Metaspace;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.core.jdk.UninterruptibleUtils;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.UnsignedUtils;

import jdk.internal.misc.Unsafe;

/** Discovers and handles {@link Reference} objects during garbage collection. */
final class ReferenceObjectProcessing {
    /** Head of the linked list of discovered references that need to be revisited. */
    private static Reference<?> rememberedRefsList;

    /**
     * With the parallel GC, the GC threads discover references concurrently, so they add them to
     * this list with atomic operations. The list is moved to {@link #rememberedRefsList} before the
     * references are processed.
     */
    private static final UninterruptibleUtils.AtomicReference<Reference<?>> parallelRememberedRefsList = new UninterruptibleUtils.AtomicReference<>();
    private static final Unsafe UNSAFE = Unsafe.getUnsafe();

    /**
     * For a {@link SoftReference}, the longest duration after its last access to keep its referent
     * alive. Determined at the end of a collection to be applied during the next collection.
     */
    private static UnsignedWord maxSoftRefAccessIntervalMs = UnsignedUtils.MAX_VALUE;

    /**
     * The first timestamp that was set as {@link SoftReference} clock, for examining references
     * that were created earlier than that.
     */
    private static long initialSoftRefClock = 0;

    private ReferenceObjectProcessing() { // all static
    }

    /**
     * Whether to treat all soft references as weak, typically as a last resort to reclaim extra
     * objects when running out of memory.
     */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static boolean areAllSoftReferencesWeak() {
        return GCImpl.getGCImpl().isOutOfMemoryCollection();
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public static void discoverIfReference(Object object, ObjectReferenceVisitor refVisitor) {
        assert object != null;
        DynamicHub hub = KnownIntrinsics.readHub(object);
        if (probability(SLOW_PATH_PROBABILITY, hub.isReferenceInstanceClass())) {
            discover(object, refVisitor);
        }
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static void discover(Object obj, ObjectReferenceVisitor refVisitor) {
        Reference<?> dr = (Reference<?>) obj;
        // The discovered field might contain an object with a forwarding header
        // to avoid issues during the cast just look at it as a raw pointer
        if (ReferenceInternals.getDiscoveredPointer(dr).isNonNull()) {
            // Was already discovered earlier.
            return;
        }
        Pointer referentAddr = ReferenceInternals.getReferentPointer(dr);
        if (referentAddr.isNull()) {
            /*
             * If the Reference has been allocated but not yet initialized (null referent), its
             * soon-to-be referent will still be strongly reachable from the call stack. If the
             * Reference is initialized but has a null referent, it has already been enqueued
             * (either manually or by the GC) and does not need to be discovered.
             */
            return;
        }
        if (isNeverReclaimed(referentAddr)) {
            // Referents in memory spaces that are not reclaimed do not need to be processed.
            return;
        }
        /*
         * Read the header of the referent only once, together with the forwarding reference: with
         * the parallel GC, another GC thread can forward the referent at any time, and a forwarded
         * object must not be used as an object.
         */
        ObjectHeaderImpl ohi = ObjectHeaderImpl.getObjectHeaderImpl();
        long referentHeaderBytes = ObjectHeaderImpl.readEightHeaderBytes(referentAddr);
        UnsignedWord referentHeader = ObjectHeaderImpl.headerFromEightHeaderBytes(referentHeaderBytes);
        if (ObjectHeaderImpl.isForwardedHeader(referentHeader)) {
            // Some other object had a strong reference to the referent, so the referent was already
            // promoted. Update the reference object so that it now points to the promoted object.
            ReferenceInternals.setReferent(dr, ohi.getForwardedObjectFromEightHeaderBytes(referentHeaderBytes));
            return;
        }
        if (willSurviveThisCollection(referentAddr, referentHeader)) {
            // Either an object that got promoted without being moved or an object in the old gen.
            // Such an object is never forwarded.
            RememberedSet.get().updateCardIfNecessaryInGC(dr, referentAddr.toObjectNonNull(), getReferentFieldAddress(dr));
            return;
        }
        if (!areAllSoftReferencesWeak() && dr instanceof SoftReference) {
            long clock = ReferenceInternals.getSoftReferenceClock();
            long timestamp = ReferenceInternals.getSoftReferenceTimestamp((SoftReference<?>) dr);
            if (timestamp == 0) { // created or last accessed before the clock was initialized
                timestamp = initialSoftRefClock;
            }
            UnsignedWord elapsed = Word.unsigned(clock - timestamp);
            if (elapsed.belowThan(maxSoftRefAccessIntervalMs)) {
                // Important: we need to pass the reference object as holder so that the remembered
                // set can be updated accordingly!
                int referenceSize = ObjectLayout.singleton().getReferenceSize();
                refVisitor.visitObjectReferences(ReferenceInternals.getReferentFieldAddress(dr), true, referenceSize, dr, 1);
                return; // referent will survive
            }
        }

        // When we reach this point, then we don't know if the referent will survive or not. So,
        // lets add the reference to the list of remembered references. All remembered references
        // are revisited after the GC finished promoting all strongly reachable objects.

        if (ParallelGC.isEnabled()) {
            rememberParallel(dr);
            return;
        }

        // null link means undiscovered, avoid for the last node with a cyclic reference
        Reference<?> next = (rememberedRefsList != null) ? rememberedRefsList : dr;
        ReferenceInternals.setNextDiscovered(dr, next);
        rememberedRefsList = dr;
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static void rememberParallel(Reference<?> dr) {
        /*
         * Memory ordering: the claim and the list head are updated with volatile compare-and-swaps
         * (acquire and release on AArch64). The list is only read by the GC thread after the
         * parallel phase, which ends with a hand-off through the parallel GC's mutex.
         */
        /*
         * Claim the reference first, so that it is linked into the list only once even if several
         * threads visit it. Linking it twice would cut off the rest of the list.
         */
        if (!UNSAFE.compareAndSetReference(dr, ReferenceInternals.getNextDiscoveredFieldOffset(), null, dr)) {
            return;
        }
        Reference<?> expected;
        do {
            expected = parallelRememberedRefsList.get();
            // null link means undiscovered, avoid for the last node with a cyclic reference
            ReferenceInternals.setNextDiscovered(dr, expected != null ? expected : dr);
        } while (!parallelRememberedRefsList.compareAndSet(expected, dr));
    }

    /** Moves the references that the GC threads discovered to {@link #rememberedRefsList}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void takeParallelRememberedRefs() {
        Reference<?> discovered = parallelRememberedRefsList.getAndSet(null);
        if (discovered != null) {
            assert rememberedRefsList == null;
            rememberedRefsList = discovered;
        }
    }

    /**
     * Updates remembered references according to the liveness of the referent, updating cards, and
     * clears the discovered status of non-pending references.
     *
     * @return a list of those references which are pending to be added to a {@link ReferenceQueue}.
     */
    static Reference<?> processRememberedReferences() {
        if (ParallelGC.isEnabled()) {
            takeParallelRememberedRefs();
        }
        Reference<?> pendingHead = null;
        Reference<?> current = rememberedRefsList;
        rememberedRefsList = null;

        while (current != null) {
            // Get the next node (the last node has a cyclic reference to self).
            Reference<?> next = ReferenceInternals.getNextDiscovered(current);
            assert next != null;
            next = (next != current) ? next : null;

            if (!processRememberedRef(current) && ReferenceInternals.hasQueue(current)) {
                // The referent is dead, so add it to the list of references that will be processed
                // by the reference handler.
                ReferenceInternals.setNextDiscovered(current, pendingHead);
                pendingHead = current;
            } else {
                // No need to enqueue this reference.
                ReferenceInternals.setNextDiscovered(current, null);
            }

            current = next;
        }

        return pendingHead;
    }

    static void afterCollection(UnsignedWord headroomBytes) {
        assert rememberedRefsList == null;
        UnsignedWord headroomMB = headroomBytes.unsignedDivide(1024 * 1024 /* MB */);
        maxSoftRefAccessIntervalMs = headroomMB.multiply(SubstrateGCOptions.SoftRefLRUPolicyMSPerMB.getValue());
        ReferenceInternals.updateSoftReferenceClock();
        if (initialSoftRefClock == 0) {
            initialSoftRefClock = ReferenceInternals.getSoftReferenceClock();
        }
    }

    /**
     * Determine if the referent is live, updating the reference field and its card state.
     *
     * @return true if the referent will survive the collection, false otherwise.
     */
    private static boolean processRememberedRef(Reference<?> dr) {
        Pointer refPointer = ReferenceInternals.getReferentPointer(dr);
        assert !isNeverReclaimed(refPointer) : "Never-reclaimed referent: should not have been discovered";

        if (SerialGCOptions.useCompactingOldGen() && GCImpl.getGCImpl().isCompleteCollection()) {
            // References have already been fixed up or nulled if the referent did not survive.
            assert refPointer.isNull() || !ObjectHeaderImpl.isPointerToForwardedObject(refPointer);
            return refPointer.isNonNull();
        }

        assert refPointer.isNonNull() : "Referent is null: should not have been discovered";
        if (maybeUpdateForwardedReference(dr, refPointer)) {
            return true;
        }
        Object refObject = refPointer.toObjectNonNull();
        if (willSurviveThisCollection(refObject)) {
            RememberedSet.get().updateCardIfNecessaryInGC(dr, refObject, getReferentFieldAddress(dr));
            return true;
        }
        /*
         * Referent has not survived.
         *
         * Note that we must use the Object-level store here, not the Pointer-level store: the
         * static analysis must see that the field can be null. This means that we get a write
         * barrier for this store.
         */
        ReferenceInternals.setReferent(dr, null);
        return false;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static boolean isNeverReclaimed(Pointer ptr) {
        return Heap.getHeap().isInImageHeap(ptr) || (Metaspace.isSupported() && Metaspace.singleton().isInAddressSpace(ptr));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static boolean maybeUpdateForwardedReference(Reference<?> dr, Pointer referentAddr) {
        ObjectHeaderImpl ohi = ObjectHeaderImpl.getObjectHeaderImpl();
        UnsignedWord header = ohi.readHeaderFromPointer(referentAddr);
        if (ObjectHeaderImpl.isForwardedHeader(header)) {
            Object forwardedObj = ohi.getForwardedObject(referentAddr);
            ReferenceInternals.setReferent(dr, forwardedObj);
            return true;
        }
        return false;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static boolean willSurviveThisCollection(Object obj) {
        Pointer ptr = Word.objectToUntrackedPointer(obj);
        return willSurviveThisCollection(ptr, ObjectHeaderImpl.getObjectHeaderImpl().readHeaderFromPointer(ptr));
    }

    /** {@code header} is the header of the object at {@code ptr}, which is not forwarded. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static boolean willSurviveThisCollection(Pointer ptr, UnsignedWord header) {
        assert !ObjectHeaderImpl.isForwardedHeader(header);
        if (ObjectHeaderImpl.isMarkedHeader(header)) {
            // Note that marking is also used in copying collections in chunks with pinned objects.
            return true;
        }
        if (SerialGCOptions.useCompactingOldGen() && GCImpl.getGCImpl().isCompleteCollection()) {
            // Note that when processing for enqueuing, mark status of objects is already cleared.
            return false;
        }
        HeapChunk.Header<?> chunk = HeapChunk.getEnclosingHeapChunk(ptr, header);
        Space space = HeapChunk.getSpace(chunk);
        return space.isToSpace() || space.isCompactingOldSpace();
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    static void updateForwardedRefs() {
        assert SerialGCOptions.useCompactingOldGen();
        if (ParallelGC.isEnabled()) {
            takeParallelRememberedRefs();
        }

        Reference<?> current = rememberedRefsList;
        while (current != null) {
            // Get the next node (the last node has a cyclic reference to self).
            Reference<?> next = ReferenceInternals.getNextDiscovered(current);
            assert next != null;
            next = (next != current) ? next : null;

            Pointer refPointer = ReferenceInternals.getReferentPointer(current);
            if (!maybeUpdateForwardedReference(current, refPointer)) {
                ObjectHeader oh = Heap.getHeap().getObjectHeader();
                UnsignedWord header = oh.readHeaderFromPointer(refPointer);
                if (!ObjectHeaderImpl.isMarkedHeader(header)) {
                    ReferenceInternals.setReferent(current, null);
                }
            }

            current = next;
        }
    }
}
