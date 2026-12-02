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

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.ref.Cleaner;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.nativeimage.IsolateThread;
import org.graalvm.nativeimage.Isolates;
import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.function.InvokeCFunctionPointer;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.jni.JNIObjectHandles;
import com.oracle.svm.core.jni.headers.JNIObjectHandle;
import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Checks the integrity of object graphs while many threads allocate and the collector runs many
 * times. It is meant for collectors that move objects with several threads at once, but it runs
 * with any collector.
 *
 * Every mutator thread keeps a table of structures whose content follows from a seed, replaces
 * entries at random so that objects of all ages and sizes exist, and verifies all of them
 * regularly. The structures cover what a collector treats differently: object fields, object
 * arrays, large arrays in their own chunks, strings, identity hash codes, weak, soft and phantom
 * references, cleaners, pinned objects that reference movable objects, and JNI local, global and
 * weak global handles. Virtual threads keep object graphs in their frames while they are unmounted.
 * Another thread requests full collections.
 *
 * Native Image does not run finalizers, so cleaners stand in for finalization.
 *
 * The run time defaults to {@value #DEFAULT_SECONDS} seconds and can be changed with the system
 * property {@code GCStressTest.seconds} at run time.
 */
@NativeImageBuildArgs({
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.jni=ALL-UNNAMED",
                "--add-exports=org.graalvm.nativeimage.builder/com.oracle.svm.core.jni.headers=ALL-UNNAMED",
                "--initialize-at-build-time=com.oracle.svm.test.junit.nativeimage.GCStressTest$IsolateEntryPoints",
})
public class GCStressTest {
    private static final int DEFAULT_SECONDS = 20;
    private static final int MUTATORS = 8;
    private static final int SLOTS = 512;
    /* Above the default large array threshold, so that these arrays get their own chunks. */
    private static final int LARGE_ARRAY_LENGTH = 40_000;
    private static final int VIRTUAL_THREADS = 64;

    private final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean stop = new AtomicBoolean();
    private final AtomicLong verifiedStructures = new AtomicLong();
    private final AtomicLong cleanersRun = new AtomicLong();
    private final AtomicLong cleanersRegistered = new AtomicLong();
    /** The cleaners that have not run, to diagnose a failure. */
    private final ConcurrentHashMap<Long, PendingCleaner> pendingCleaners = new ConcurrentHashMap<>();
    private final AtomicLong phantomsEnqueued = new AtomicLong();
    private final AtomicLong weakReferencesCleared = new AtomicLong();
    private final Cleaner cleaner = Cleaner.create();
    private final ReferenceQueue<Object> phantomQueue = new ReferenceQueue<>();
    private final ConcurrentHashMap<PhantomReference<Object>, Boolean> pendingPhantoms = new ConcurrentHashMap<>();
    /** Phantom references held only in large arrays, like the cleanables of {@link Cleaner}. */
    private final ArrayHeldPhantoms arrayPhantoms = new ArrayHeldPhantoms();
    /** Diagnostic switch: {@code -DGCStressTest.arrayPhantoms=false} leaves out the phantom references in arrays. */
    private final boolean useArrayPhantoms = !"false".equals(System.getProperty("GCStressTest.arrayPhantoms"));
    /* Shared between all mutators, modified concurrently. */
    private final ConcurrentHashMap<Integer, Node> shared = new ConcurrentHashMap<>();

    @Test
    public void stressObjectGraphIntegrity() throws Throwable {
        Assume.assumeFalse("The Epsilon GC never reclaims memory", SubstrateOptions.useEpsilonGC());

        int seconds = Integer.getInteger("GCStressTest.seconds", DEFAULT_SECONDS);
        long collectionsBefore = collectionCount();

        List<Thread> threads = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(MUTATORS);
        for (int i = 0; i < MUTATORS; i++) {
            int id = i;
            Thread t = new Thread(() -> {
                try {
                    new Mutator(id).run();
                } catch (Throwable e) {
                    failures.add(e);
                    stop.set(true);
                } finally {
                    done.countDown();
                }
            }, "GCStressTest-mutator-" + i);
            threads.add(t);
        }
        Thread collector = new Thread(() -> {
            while (!stop.get()) {
                System.gc();
                sleep(150);
            }
        }, "GCStressTest-full-gc");
        Thread phantomDrainer = new Thread(this::drainPhantoms, "GCStressTest-phantoms");
        phantomDrainer.setDaemon(true);
        Thread arrayPhantomDrainer = new Thread(arrayPhantoms::drain, "GCStressTest-array-phantoms");
        arrayPhantomDrainer.setDaemon(true);
        if (useArrayPhantoms) {
            arrayPhantomDrainer.start();
        }
        /* Unmounted virtual threads keep their frames in continuation objects in the heap. */
        CountDownLatch virtualDone = new CountDownLatch(VIRTUAL_THREADS);
        for (int i = 0; i < VIRTUAL_THREADS; i++) {
            long id = i;
            Thread.ofVirtual().name("GCStressTest-virtual-" + i).start(() -> {
                try {
                    runVirtual(id);
                } catch (Throwable e) {
                    failures.add(e);
                    stop.set(true);
                } finally {
                    virtualDone.countDown();
                }
            });
        }

        threads.forEach(Thread::start);
        collector.start();
        phantomDrainer.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline && !stop.get()) {
            sleep(100);
        }
        stop.set(true);
        Assert.assertTrue("mutators did not stop", done.await(120, TimeUnit.SECONDS));
        Assert.assertTrue("virtual threads did not stop", virtualDone.await(120, TimeUnit.SECONDS));
        collector.join();

        throwFirstFailure();

        /* Everything that was registered becomes unreachable at some point and must be cleaned. */
        try {
            GCTestUtils.awaitGC(() -> cleanersRun.get() == cleanersRegistered.get(), "cleaners did not run");
        } catch (AssertionError e) {
            StringBuilder others = new StringBuilder();
            pendingCleaners.values().forEach(p -> others.append(p.describe()).append("; "));
            throw new AssertionError(e.getMessage() + ": " + cleanersRun.get() + " of " + cleanersRegistered.get() + " ran; the others: " + others +
                            "array-held phantom references: " + arrayPhantoms.describe(), e);
        }
        GCTestUtils.awaitGC(pendingPhantoms::isEmpty, () -> "phantom references were not enqueued: " + pendingPhantoms.size() + " left");
        try {
            GCTestUtils.awaitGC(arrayPhantoms::isEmpty, "phantom references held in arrays were not enqueued");
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + ": " + arrayPhantoms.describe(), e);
        }
        Assert.assertEquals("array slots that did not hold their phantom reference", 0, arrayPhantoms.slotMismatches.get());
        throwFirstFailure();

        long collections = collectionCount() - collectionsBefore;
        Assert.assertTrue("too few collections to be meaningful: " + collections, collections >= 20);
        Assert.assertTrue("no structures verified", verifiedStructures.get() > 0);
        Assert.assertTrue("no weak references cleared", weakReferencesCleared.get() > 0);
        System.out.println("GCStressTest: " + collections + " collections, " + verifiedStructures.get() + " structures verified, " + cleanersRun.get() + " cleaners, " +
                        phantomsEnqueued.get() + " phantom references, " + weakReferencesCleared.get() + " weak references cleared");
    }

    private void runVirtual(long id) throws InterruptedException {
        SplittableRandom random = new SplittableRandom(id);
        long counter = 0;
        while (!stop.get()) {
            Graph graph = new Graph((id << 40) + (counter++ << 8), 50 + random.nextInt(100));
            Thread.sleep(1 + random.nextInt(5));
            graph.verify();
            verifiedStructures.incrementAndGet();
        }
    }

    /**
     * Creates isolates that collect and are torn down, so that GC worker threads are started and
     * stopped while the heap is torn down.
     */
    @Test
    public void collectInIsolatesAndTearThemDown() {
        Assume.assumeFalse("The Epsilon GC never reclaims memory", SubstrateOptions.useEpsilonGC());
        for (int i = 0; i < 8; i++) {
            IsolateThread thread = Isolates.createIsolate(Isolates.CreateIsolateParameters.getDefault());
            try {
                Assert.assertEquals(IsolateEntryPoints.EXPECTED, IsolateEntryPoints.COLLECT.getFunctionPointer().invoke(thread));
            } finally {
                Isolates.tearDownIsolate(thread);
            }
        }
    }

    static final class IsolateEntryPoints {
        static final long EXPECTED = 200 * 199 / 2;
        static final CEntryPointLiteral<CollectFunction> COLLECT = CEntryPointLiteral.create(IsolateEntryPoints.class, "collect", IsolateThread.class);

        private interface CollectFunction extends CFunctionPointer {
            @InvokeCFunctionPointer
            long invoke(IsolateThread thread);
        }

        @CEntryPoint(include = CEntryPoint.NotIncludedAutomatically.class, publishAs = CEntryPoint.Publish.NotPublished)
        private static long collect(@SuppressWarnings("unused") IsolateThread thread) {
            Node head = null;
            for (int i = 0; i < 200; i++) {
                Node n = new Node(i);
                n.next = head;
                head = n;
                GCTestUtils.allocateGarbage(4);
            }
            System.gc();
            long sum = 0;
            for (Node n = head; n != null; n = n.next) {
                sum += n.value;
            }
            return sum;
        }
    }

    /** A cleaner that has not run, with a weak reference to its object. */
    record PendingCleaner(WeakReference<Object> object, Cleaner.Cleanable cleanable) {
        @SuppressWarnings("deprecation")
        String describe() {
            Reference<?> phantom = (Reference<?>) cleanable;
            return "object unreachable " + object.refersTo(null) + ", cleanable cleared " + phantom.refersTo(null) + ", enqueued " + phantom.isEnqueued();
        }
    }

    /** A phantom reference that knows its slot in {@link ArrayHeldPhantoms}. */
    static final class SlotPhantom extends PhantomReference<Object> {
        final WeakReference<Object> weak;
        int block;
        int index;

        SlotPhantom(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.weak = new WeakReference<>(referent);
        }
    }

    /**
     * Keeps phantom references only in blocks of 4096 slots and removes them by moving the last one
     * into the freed slot, the way {@link Cleaner} does. A slot that does not hold its reference
     * anymore when the reference is enqueued means that the GC did not update the slot.
     */
    static final class ArrayHeldPhantoms {
        private static final int BLOCK = 4096;
        private final ReferenceQueue<Object> queue = new ReferenceQueue<>();
        private final List<SlotPhantom[]> blocks = new ArrayList<>();
        private int size;
        final AtomicLong slotMismatches = new AtomicLong();
        private final AtomicLong added = new AtomicLong();
        private final AtomicLong enqueued = new AtomicLong();

        synchronized void add(Object referent) {
            if (size == blocks.size() * BLOCK) {
                blocks.add(new SlotPhantom[BLOCK]);
            }
            SlotPhantom ref = new SlotPhantom(referent, queue);
            ref.block = size / BLOCK;
            ref.index = size % BLOCK;
            blocks.get(ref.block)[ref.index] = ref;
            size++;
            added.incrementAndGet();
        }

        synchronized boolean isEmpty() {
            return size == 0;
        }

        private synchronized void remove(SlotPhantom ref) {
            if (blocks.get(ref.block)[ref.index] != ref) {
                slotMismatches.incrementAndGet();
                return;
            }
            size--;
            SlotPhantom last = blocks.get(size / BLOCK)[size % BLOCK];
            blocks.get(size / BLOCK)[size % BLOCK] = null;
            if (last != ref) {
                last.block = ref.block;
                last.index = ref.index;
                blocks.get(ref.block)[ref.index] = last;
            }
        }

        void drain() {
            while (true) {
                try {
                    SlotPhantom ref = (SlotPhantom) queue.remove();
                    enqueued.incrementAndGet();
                    remove(ref);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        synchronized String describe() {
            int cleared = 0;
            for (int i = 0; i < size; i++) {
                SlotPhantom ref = blocks.get(i / BLOCK)[i % BLOCK];
                if (ref != null && ref.weak.refersTo(null)) {
                    cleared++;
                }
            }
            return added.get() + " added, " + enqueued.get() + " enqueued, " + slotMismatches.get() + " slot mismatches, " + size + " left, of which " + cleared +
                            " have unreachable referents";
        }
    }

    private void throwFirstFailure() throws Throwable {
        Throwable first = failures.peek();
        if (first != null) {
            throw first;
        }
    }

    private void drainPhantoms() {
        while (true) {
            try {
                Reference<?> ref = phantomQueue.remove();
                if (ref.get() != null) {
                    failures.add(new AssertionError("phantom reference returned its referent"));
                }
                if (pendingPhantoms.remove(ref) == null) {
                    failures.add(new AssertionError("unknown or duplicate phantom reference enqueued"));
                }
                phantomsEnqueued.incrementAndGet();
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static long collectionCount() {
        long count = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            count += Math.max(0, bean.getCollectionCount());
        }
        return count;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A node of a small graph whose content is derived from a seed. */
    static final class Node {
        final long value;
        final String label;
        Node next;
        Node other;
        Object payload;

        Node(long value) {
            this.value = value;
            this.label = "n" + value;
        }
    }

    /** Something a mutator keeps alive and can check later. */
    private abstract static class Structure {
        final long seed;

        Structure(long seed) {
            this.seed = seed;
        }

        abstract void verify();

        void release() {
        }
    }

    /** A chain with a back edge, a cycle, and payloads of different kinds. */
    private static final class Graph extends Structure {
        final Node head;
        final int length;
        final int identityHash;

        Graph(long seed, int length) {
            super(seed);
            this.length = length;
            Node first = new Node(seed);
            Node cur = first;
            for (int i = 1; i < length; i++) {
                Node n = new Node(seed + i);
                n.other = first;
                if (i % 3 == 0) {
                    n.payload = new int[]{(int) (seed + i), i};
                } else if (i % 3 == 1) {
                    n.payload = Long.toString(seed * 31 + i);
                }
                cur.next = n;
                cur = n;
            }
            cur.other = cur;
            this.head = first;
            this.identityHash = System.identityHashCode(first);
        }

        @Override
        void verify() {
            Assert.assertEquals("identity hash code changed", identityHash, System.identityHashCode(head));
            Node cur = head;
            for (int i = 0; i < length; i++) {
                Assert.assertNotNull("chain too short", cur);
                Assert.assertEquals("wrong node value", seed + i, cur.value);
                Assert.assertEquals("wrong label", "n" + (seed + i), cur.label);
                if (i > 0 && i < length - 1) {
                    Assert.assertSame("back edge damaged", head, cur.other);
                }
                if (i > 0 && i % 3 == 0) {
                    int[] p = (int[]) cur.payload;
                    Assert.assertEquals((int) (seed + i), p[0]);
                    Assert.assertEquals(i, p[1]);
                } else if (i % 3 == 1) {
                    Assert.assertEquals(Long.toString(seed * 31 + i), cur.payload);
                }
                if (i == length - 1) {
                    Assert.assertSame("cycle damaged", cur, cur.other);
                    Assert.assertNull("chain too long", cur.next);
                }
                cur = cur.next;
            }
        }
    }

    /** An object array whose elements reference small objects, and a large primitive array. */
    private static final class ArrayStructure extends Structure {
        final Object[] refs;
        final long[] large;

        ArrayStructure(long seed, boolean withLarge) {
            super(seed);
            refs = new Object[64];
            for (int i = 0; i < refs.length; i++) {
                refs[i] = (i % 2 == 0) ? Long.valueOf(seed ^ i) : new Node(seed + i);
            }
            if (withLarge) {
                large = new long[LARGE_ARRAY_LENGTH];
                for (int i = 0; i < large.length; i += 97) {
                    large[i] = seed * 7 + i;
                }
            } else {
                large = null;
            }
        }

        @Override
        void verify() {
            for (int i = 0; i < refs.length; i++) {
                if (i % 2 == 0) {
                    Assert.assertEquals(Long.valueOf(seed ^ i), refs[i]);
                } else {
                    Assert.assertEquals(seed + i, ((Node) refs[i]).value);
                }
            }
            if (large != null) {
                for (int i = 0; i < large.length; i += 97) {
                    Assert.assertEquals("large array damaged", seed * 7 + i, large[i]);
                }
            }
        }
    }

    /**
     * References of all kinds. The referents of {@link #strongWeak} and {@link #soft} stay strongly
     * reachable, so they must never be cleared. The referent of {@link #lonelyWeak} is unreachable
     * from the start and is cleared eventually.
     */
    private final class Refs extends Structure {
        final Node strong;
        final WeakReference<Node> strongWeak;
        final SoftReference<Node> soft;
        final WeakReference<Object> lonelyWeak;
        boolean lonelyCleared;

        Refs(long seed) {
            super(seed);
            strong = new Node(seed);
            strong.next = new Node(seed + 1);
            strongWeak = new WeakReference<>(strong);
            soft = new SoftReference<>(strong.next);
            lonelyWeak = new WeakReference<>(new Node(seed + 2));

            Object cleanable = new Node(seed + 3);
            cleanersRegistered.incrementAndGet();
            WeakReference<Object> weak = new WeakReference<>(cleanable);
            Cleaner.Cleanable registered = cleaner.register(cleanable, () -> {
                pendingCleaners.remove(seed);
                cleanersRun.incrementAndGet();
            });
            pendingCleaners.put(seed, new PendingCleaner(weak, registered));
            Reference.reachabilityFence(cleanable);
            Object phantom = new int[]{(int) seed};
            pendingPhantoms.put(new PhantomReference<>(phantom, phantomQueue), Boolean.TRUE);
            if (useArrayPhantoms) {
                arrayPhantoms.add(new Node(seed + 4));
            }
            /* The reference must be registered before it can be enqueued. */
            Reference.reachabilityFence(phantom);
        }

        @Override
        void verify() {
            Assert.assertSame("weak reference to a strongly reachable object was cleared or damaged", strong, strongWeak.get());
            Assert.assertSame("soft reference to a strongly reachable object was cleared or damaged", strong.next, soft.get());
            Assert.assertEquals(seed, strong.value);
            Assert.assertEquals(seed + 1, strong.next.value);
            Object lonely = lonelyWeak.get();
            if (lonely == null) {
                if (!lonelyCleared) {
                    lonelyCleared = true;
                    weakReferencesCleared.incrementAndGet();
                }
            } else {
                Assert.assertFalse("weak reference came back after being cleared", lonelyCleared);
                Assert.assertEquals(seed + 2, ((Node) lonely).value);
            }
        }
    }

    /**
     * A pinned object array whose elements are movable objects that the collector must update, and
     * a pinned primitive array that must not move.
     */
    private static final class Pinned extends Structure {
        final Node[] array;
        final byte[] bytes;
        final PinnedObject pinnedArray;
        final PinnedObject pinnedBytes;
        final long bytesAddress;

        Pinned(long seed) {
            super(seed);
            array = new Node[32];
            for (int i = 0; i < array.length; i++) {
                array[i] = new Node(seed + i);
                array[i].next = new Node(-(seed + i));
            }
            bytes = new byte[256];
            for (int i = 0; i < bytes.length; i++) {
                bytes[i] = (byte) (seed + i);
            }
            pinnedArray = PinnedObject.create(array);
            pinnedBytes = PinnedObject.create(bytes);
            bytesAddress = pinnedBytes.addressOfArrayElement(0).rawValue();
        }

        @Override
        void verify() {
            Assert.assertEquals("pinned array moved", bytesAddress, pinnedBytes.addressOfArrayElement(0).rawValue());
            for (int i = 0; i < bytes.length; i++) {
                Assert.assertEquals("pinned array damaged", (byte) (seed + i), bytes[i]);
            }
            for (int i = 0; i < array.length; i++) {
                Assert.assertEquals("element of pinned array damaged", seed + i, array[i].value);
                Assert.assertEquals("object referenced from pinned array damaged", -(seed + i), array[i].next.value);
            }
        }

        @Override
        void release() {
            pinnedArray.close();
            pinnedBytes.close();
        }
    }

    /** JNI global and weak global handles, and the referents that keep them valid. */
    private static final class Handles extends Structure {
        final Node referent;
        final JNIObjectHandle global;
        final JNIObjectHandle weakGlobal;

        Handles(long seed) {
            super(seed);
            referent = new Node(seed);
            referent.next = new Node(seed + 1);
            JNIObjectHandle local = JNIObjectHandles.createLocal(referent);
            global = JNIObjectHandles.newGlobalRef(local);
            weakGlobal = JNIObjectHandles.newWeakGlobalRef(local);
            JNIObjectHandles.deleteLocalRef(local);
        }

        @Override
        void verify() {
            Assert.assertSame("JNI global handle damaged", referent, JNIObjectHandles.getObject(global));
            Assert.assertSame("JNI weak global handle to a reachable object damaged", referent, JNIObjectHandles.getObject(weakGlobal));
            Assert.assertEquals(seed + 1, referent.next.value);
        }

        @Override
        void release() {
            JNIObjectHandles.deleteGlobalRef(global);
            JNIObjectHandles.deleteWeakGlobalRef(weakGlobal);
        }
    }

    private final class Mutator {
        private final int id;
        private final SplittableRandom random;
        private final Structure[] slots = new Structure[SLOTS];

        Mutator(int id) {
            this.id = id;
            this.random = new SplittableRandom(id * 0x9E3779B97F4A7C15L);
        }

        void run() {
            long counter = 0;
            while (!stop.get()) {
                for (int i = 0; i < 64; i++) {
                    int slot = random.nextInt(SLOTS);
                    Structure old = slots[slot];
                    if (old != null) {
                        old.verify();
                        old.release();
                    }
                    long seed = ((long) id << 40) + (counter++ << 8);
                    slots[slot] = create(seed);
                }
                withLocalHandles(counter);
                updateShared(counter);
                /* Short-lived garbage. */
                for (int i = 0; i < 32; i++) {
                    GCTestUtils.allocateGarbage();
                }
                if (counter % 4096 < 64) {
                    verifyAll();
                }
            }
            verifyAll();
            for (Structure s : slots) {
                if (s != null) {
                    s.release();
                }
            }
        }

        private Structure create(long seed) {
            return switch (random.nextInt(10)) {
                case 0, 1, 2 -> new Graph(seed, 8 + random.nextInt(200));
                case 3, 4 -> new ArrayStructure(seed, random.nextInt(8) == 0);
                case 5, 6 -> new Refs(seed);
                case 7 -> new Pinned(seed);
                case 8 -> new Handles(seed);
                default -> new Graph(seed, 2000);
            };
        }

        private void verifyAll() {
            for (Structure s : slots) {
                if (s != null) {
                    s.verify();
                    verifiedStructures.incrementAndGet();
                }
            }
        }

        /** JNI local handles are roots in thread-local storage. */
        private void withLocalHandles(long counter) {
            JNIObjectHandles.pushLocalFrame(16);
            try {
                JNIObjectHandle[] handles = new JNIObjectHandle[16];
                for (int i = 0; i < handles.length; i++) {
                    handles[i] = JNIObjectHandles.createLocal(new Node(counter + i));
                }
                for (int i = 0; i < 8; i++) {
                    GCTestUtils.allocateGarbage();
                }
                for (int i = 0; i < handles.length; i++) {
                    Node n = JNIObjectHandles.getObject(handles[i]);
                    Assert.assertEquals("JNI local handle damaged", counter + i, n.value);
                }
            } finally {
                JNIObjectHandles.popLocalFrame();
            }
        }

        private void updateShared(long counter) {
            int key = (int) (counter % 1024);
            Node n = new Node(key);
            n.next = new Node(key * 2L);
            shared.put(key, n);
            Node other = shared.get((int) ((counter * 7) % 1024));
            if (other != null) {
                Assert.assertEquals("shared map value damaged", other.value * 2, other.next.value);
            }
        }
    }
}
