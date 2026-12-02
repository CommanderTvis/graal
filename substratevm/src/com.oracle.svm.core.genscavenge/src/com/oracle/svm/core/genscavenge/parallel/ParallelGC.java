/*
 * Copyright (c) 2022, 2022, Oracle and/or its affiliates. All rights reserved.
 * Copyright (c) 2022, 2022, BELLSOFT. All rights reserved.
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

package com.oracle.svm.core.genscavenge.parallel;

import java.util.function.BooleanSupplier;

import org.graalvm.nativeimage.CurrentIsolate;
import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.UnsignedWord;
import org.graalvm.word.WordBase;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.Isolates;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.gc.shared.NativeGCOptions;
import com.oracle.svm.core.genscavenge.AlignedHeapChunk;
import com.oracle.svm.core.genscavenge.GCImpl;
import com.oracle.svm.core.genscavenge.compacting.ParallelCompactionPlan;
import com.oracle.svm.core.genscavenge.GreyToBlackObjectVisitor;
import com.oracle.svm.core.genscavenge.HeapChunk;
import com.oracle.svm.core.genscavenge.HeapParameters;
import com.oracle.svm.core.genscavenge.ObjectPromoter;
import com.oracle.svm.core.genscavenge.UnalignedHeapChunk;
import com.oracle.svm.core.graal.nodes.WriteCurrentVMThreadNode;
import com.oracle.svm.core.graal.snippets.CEntryPointSnippets;
import com.oracle.svm.core.hub.LayoutEncoding;
import com.oracle.svm.core.container.Container;
import com.oracle.svm.core.jdk.Jvm;
import com.oracle.svm.core.locks.VMCondition;
import com.oracle.svm.core.locks.VMMutex;
import com.oracle.svm.core.thread.PlatformThreads;
import com.oracle.svm.core.thread.PlatformThreads.ThreadLocalKey;
import com.oracle.svm.guest.staging.core.thread.OSThreadHandle;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.guest.staging.SubstrateGCOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.core.UnmanagedMemoryUtil;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;

/**
 * A garbage collector that tries to shorten GC pauses by using multiple worker threads. The phase
 * that is parallelized is the scanning of grey objects, which includes copying the objects they
 * reference. Roots are scanned by the thread that executes the GC VM operation. The number of
 * worker threads can be set with the runtime option {@code ParallelGCThreads}.
 * <p>
 * The GC worker threads are unattached threads that are started lazily and that call AOT-compiled
 * code. So, they don't have an {@link org.graalvm.nativeimage.IsolateThread} data structure and
 * don't participate in the safepoint handling.
 * <p>
 * Worker threads use heap chunks as the unit of work. Chunks to be scanned are stored in the
 * {@link ChunkQueue}. Worker threads pop chunks from the queue and scan them for references to live
 * objects to be promoted. When promoting an aligned chunk object, they speculatively allocate
 * memory for its copy in the to-space, then compete to install forwarding pointer in the original
 * object. The winning thread proceeds to copy object data, losing threads retract the speculatively
 * allocated memory.
 * <p>
 * Each thread copies objects into its own allocation buffer, which it carves from the last chunk of
 * the target space, so that the threads together use no more chunks than a single thread would.
 * Threads scan the objects in their own buffers, and hand over buffers that they stop using as
 * well as work that idle threads could do through the {@link ChunkQueue}. This pop-scan-push cycle
 * continues until the queue is empty and no thread has work left. At this point, worker threads
 * are parked and the GC routine continues on the main GC thread.
 * <p>
 * Objects that are marked instead of copied (in chunks with pinned objects, and in all chunks of
 * the compacting old generation during a full collection) are marked with an atomic operation and
 * pushed onto the mark stack of the thread that marked them. The worker threads also find the
 * live objects, update the references and move the objects in the chunks of the compacting old
 * generation in parallel.
 * <p>
 * Memory ordering, which matters on AArch64 (macOS arm64) where plain stores and loads can be
 * reordered:
 * <ul>
 * <li>Work items, allocation buffers, the phase and the busy count are only exchanged while holding
 * {@link #getMutex()}, a pthread mutex whose lock and unlock are acquire and release. The end of
 * every parallel phase is such a hand-off, so the GC thread sees everything the workers wrote.</li>
 * <li>Copies are published with the forwarding compare-and-swap, see
 * {@code ObjectHeaderImpl.installForwardingPointerParallel}; marks, reference discovery and the
 * compaction progress flags also use volatile compare-and-swaps (acquire and release).</li>
 * <li>Card table and first object table entries are bytes that several threads may write at the
 * same time, but never the same entry with different values; byte stores are single-copy atomic.</li>
 * <li>The GC thread reads the phase without the lock only after it observed the end of the
 * parallel phase under the lock, and only it starts a parallel phase.</li>
 * </ul>
 */
@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
public final class ParallelGC {
    private static final int PHASE_SEQUENTIAL = 0;
    private static final int PHASE_PARALLEL = 1;
    private static final int PHASE_SHUTDOWN = 2;

    /*
     * Each queue entry has two words. The low bits of the first word, a pointer to an object or a
     * chunk, tell what to do: scan the objects in [first, second), scan an unaligned chunk, visit an
     * object, scan an object array from index second on, or update the references in a chunk.
     */
    private static final int KIND_REGION = 0;
    private static final int KIND_UNALIGNED = 1;
    private static final int KIND_OBJECT = 2;
    private static final int KIND_ARRAY_RANGE = 3;
    private static final int KIND_FIXUP = 4;
    private static final int KIND_PLAN = 5;
    private static final int KIND_COMPACT = 6;
    private static final int KIND_RELOCATE = 7;
    private static final int KIND_MASK = 0b111;

    /** The maximum number of worker threads, also if requested with the ParallelGCThreads option. */
    public static final int MAX_THREADS = 64;
    /** Native stack size of a worker thread, explicit because macOS defaults to 512 KB. */
    private static final long WORKER_STACK_SIZE = 1024 * 1024;
    /** Size of the allocation buffers that threads carve from the shared chunks of a space. */
    public static final int ALLOCATION_BUFFER_SIZE = 128 * 1024;
    /** Unscanned objects in an own buffer that are worth handing to an idle thread. */
    private static final int MIN_DONATED_REGION_SIZE = 4 * 1024;

    /**
     * Worker thread states occupy separate cache lines to avoid false sharing. We assume 128 bytes
     * (16 words) cache line here.
     */
    private static final int CACHE_LINE_SIZE = 128;

    /*
     * The state of a thread is a word array: the age (plus one) of the allocation buffer that the
     * thread is scanning (at thread start, the isolate), the address at which that scan must stop if
     * the thread stopped using the buffer in the meantime, and then three words per space age: the
     * top, end and first unscanned address of the thread's allocation buffer in that space.
     */
    private static final int STATE_SCANNING = 0;
    private static final int STATE_FROZEN_LIMIT = 1;
    private static final int STATE_BUFFERS = 2;
    private static final int BUFFER_TOP = 0;
    private static final int BUFFER_END = 1;
    private static final int BUFFER_SCAN = 2;
    private static final int BUFFER_WORDS = 3;

    private final VMMutex mutex = new VMMutex("parallelGC");
    private final VMCondition seqPhase = new VMCondition(mutex, "parallelGCSequentialPhase");
    private final VMCondition parPhase = new VMCondition(mutex, "parallelGCParallelPhase");
    private final ChunkQueue chunkQueue = new ChunkQueue();
    private final CEntryPointLiteral<CFunctionPointer> gcWorkerRunFunc = CEntryPointLiteral.create(ParallelGC.class, "gcWorkerRun", Pointer.class);

    private boolean initialized;
    private ThreadLocalKey workerStateTL;
    /** Unaligned allocation that holds the cache-line-aligned {@link #workerStates}. */
    private Pointer workerStatesAllocation;
    /** The state of the main GC thread, followed by the states of the worker threads. */
    private Pointer workerStates;
    private int workerStateSize;
    private Pointer workerThreads;
    private int numWorkerThreads;
    private volatile int busyWorkerThreads;
    private volatile int phase;
    /** Whether objects in allocation buffers must be scanned (they are not if they are marked). */
    private boolean scanBuffers;

    @Platforms(Platform.HOSTED_ONLY.class)
    public ParallelGC() {
    }

    @Fold
    public static ParallelGC singleton() {
        return ImageSingletons.lookup(ParallelGC.class);
    }

    @Fold
    public static boolean isEnabled() {
        return SubstrateOptions.useParallelGC();
    }

    @Fold
    static int wordSize() {
        return SubstrateTarget.getWordSize();
    }

    /** Whether GC worker threads are running and may access the heap concurrently. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean isInParallelPhase() {
        return phase == PHASE_PARALLEL;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public VMMutex getMutex() {
        return mutex;
    }

    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.", callerMustBe = true)
    public void lock() {
        mutex.lockNoTransitionUnspecifiedOwner();
    }

    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.", callerMustBe = true)
    public void unlock() {
        mutex.unlockNoTransitionUnspecifiedOwner();
    }

    /** The number of GC worker threads, or 0 if they have not been started yet. */
    public int getWorkerThreadCount() {
        return numWorkerThreads;
    }

    /** Whether some worker threads wait for work (a racy hint). */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean hasIdleWorkers() {
        return phase == PHASE_PARALLEL && busyWorkerThreads < numWorkerThreads;
    }

    /** The index of the current thread: 0 for the main GC thread, 1 and above for workers. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public int getCurrentThreadIndex() {
        return (int) (getWorkerThreadState().rawValue() - workerStates.rawValue()) / workerStateSize;
    }

    /* Allocation buffers. */

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static int bufferOffset(int age, int word) {
        return (STATE_BUFFERS + age * BUFFER_WORDS + word) * wordSize();
    }

    /**
     * Allocates {@code size} bytes in the current thread's allocation buffer for the space with the
     * given age, keeping {@code reserve} bytes at the end of the buffer for a filler object. Returns
     * null if the buffer does not have enough room.
     */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public Pointer tryAllocateInBuffer(int age, UnsignedWord size, UnsignedWord reserve) {
        Pointer state = getWorkerThreadState();
        Pointer top = state.readWord(bufferOffset(age, BUFFER_TOP));
        if (top.isNull()) {
            return Word.nullPointer();
        }
        Pointer end = state.readWord(bufferOffset(age, BUFFER_END));
        Pointer newTop = top.add(size);
        if (newTop.add(reserve).aboveThan(end)) {
            return Word.nullPointer();
        }
        state.writeWord(bufferOffset(age, BUFFER_TOP), newTop);
        return top;
    }

    /** Takes back the latest allocation in the current thread's buffer. */
    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void retractInBuffer(int age, UnsignedWord size) {
        Pointer state = getWorkerThreadState();
        Pointer newTop = ((Pointer) state.readWord(bufferOffset(age, BUFFER_TOP))).subtract(size);
        assert newTop.aboveOrEqual((Pointer) state.readWord(bufferOffset(age, BUFFER_SCAN)));
        state.writeWord(bufferOffset(age, BUFFER_TOP), newTop);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public Pointer getBufferTop(int age) {
        return getWorkerThreadState().readWord(bufferOffset(age, BUFFER_TOP));
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public Pointer getBufferEnd(int age) {
        return getWorkerThreadState().readWord(bufferOffset(age, BUFFER_END));
    }

    /**
     * Extends the current thread's buffer for the given age, which is full, by [end, newEnd) and
     * fills it: used outside of the parallel phase, where buffers have no free space at their end.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void extendFullBuffer(int age, Pointer newEnd) {
        Pointer state = getWorkerThreadState();
        assert ((Pointer) state.readWord(bufferOffset(age, BUFFER_TOP))).equal((Pointer) state.readWord(bufferOffset(age, BUFFER_END)));
        state.writeWord(bufferOffset(age, BUFFER_TOP), newEnd);
        state.writeWord(bufferOffset(age, BUFFER_END), newEnd);
    }

    /** Makes [start, end) the current thread's allocation buffer for the space with the given age. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void startBuffer(int age, Pointer start, Pointer end) {
        Pointer state = getWorkerThreadState();
        assert ((Pointer) state.readWord(bufferOffset(age, BUFFER_TOP))).isNull();
        state.writeWord(bufferOffset(age, BUFFER_TOP), start);
        state.writeWord(bufferOffset(age, BUFFER_END), end);
        state.writeWord(bufferOffset(age, BUFFER_SCAN), start);
    }

    /**
     * Stops using the current thread's buffer for the given age, whose unused end the caller has
     * already filled. Enqueues the objects that have not been scanned yet, unless the thread is
     * scanning them right now. Requires {@link #getMutex()}.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void finishBuffer(int age) {
        assert mutex.isOwner(true);
        Pointer state = getWorkerThreadState();
        Pointer top = state.readWord(bufferOffset(age, BUFFER_TOP));
        Pointer scan = state.readWord(bufferOffset(age, BUFFER_SCAN));
        if (isScanningBuffer(state, age)) {
            /* The ongoing scan of this buffer must stop at its current top. */
            state.writeWord(STATE_FROZEN_LIMIT * wordSize(), top);
        } else if (scanBuffers && top.aboveThan(scan)) {
            push(scan, top, KIND_REGION);
        }
        state.writeWord(bufferOffset(age, BUFFER_TOP), Word.nullPointer());
        state.writeWord(bufferOffset(age, BUFFER_END), Word.nullPointer());
        state.writeWord(bufferOffset(age, BUFFER_SCAN), Word.nullPointer());
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static boolean isScanningBuffer(Pointer state, int age) {
        return state.readWord(STATE_SCANNING * wordSize()).rawValue() == age + 1 && state.readWord(STATE_FROZEN_LIMIT * wordSize()).rawValue() == 0;
    }

    /* Work items. Pushing requires the mutex. */

    /** Enqueues an unaligned chunk that was promoted. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void push(UnalignedHeapChunk.UnalignedHeader uChunk) {
        push(HeapChunk.asPointer(uChunk), Word.nullPointer(), KIND_UNALIGNED);
    }

    /** Enqueues a marked object so that another thread visits it. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void pushObject(Object obj) {
        push(Word.objectToUntrackedPointer(obj), Word.nullPointer(), KIND_OBJECT);
    }

    /** Enqueues the part of a marked object array from {@code index} on. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void pushArrayRange(Object array, int index) {
        push(Word.objectToUntrackedPointer(array), Word.unsigned(index), KIND_ARRAY_RANGE);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private void push(Pointer first, WordBase second, int kind) {
        assert first.isNonNull() && first.and(KIND_MASK).equal(0);
        assert mutex.isOwner(true);
        chunkQueue.push((Pointer) second);
        chunkQueue.push(first.or(kind));
        if (phase == PHASE_PARALLEL) {
            parPhase.signal();
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private Pointer getWorkerThreadState() {
        if (CurrentIsolate.getCurrentThread().isNull()) {
            return PlatformThreads.singleton().getUnmanagedThreadLocalValue(workerStateTL);
        }
        /* The main GC thread. */
        return workerStates;
    }

    /** Starts the worker threads if necessary. Called by the main GC thread at a safepoint. */
    public void initialize() {
        if (initialized) {
            return;
        }
        startWorkerThreads(getWorkerCount());
        if (numWorkerThreads == 0) {
            Log.log().string("[Warning: could not start any parallel GC worker thread, collecting on the GC thread only]").newline();
        }
        verboseGCLog().string("[Number of parallel GC worker threads: ").signed(numWorkerThreads).string("]").newline();
    }

    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    private void startWorkerThreads(int requestedWorkers) {
        initialized = true;
        phase = PHASE_PARALLEL;

        chunkQueue.initialize();
        workerStateTL = PlatformThreads.singleton().createUnmanagedThreadLocal();

        /* One state per worker thread and one for the main GC thread, each in its own cache line. */
        workerStateSize = (getStateWords() * wordSize() + CACHE_LINE_SIZE - 1) / CACHE_LINE_SIZE * CACHE_LINE_SIZE;
        UnsignedWord statesSize = Word.unsigned(workerStateSize).multiply(requestedWorkers + 1);
        workerStatesAllocation = UntrackedNullableNativeMemory.calloc(statesSize.add(CACHE_LINE_SIZE));
        VMError.guarantee(workerStatesAllocation.isNonNull(), "Failed to allocate native memory for the parallel GC worker states.");
        workerStates = roundUp(workerStatesAllocation, CACHE_LINE_SIZE);
        workerThreads = UntrackedNullableNativeMemory.calloc(Word.unsigned(wordSize()).multiply(requestedWorkers));
        VMError.guarantee(workerThreads.isNonNull(), "Failed to allocate native memory for the parallel GC worker threads.");

        /* Start the worker threads and wait until they are in a well-defined state. */
        Isolate isolate = CurrentIsolate.getIsolate();
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            int busy = 0;
            for (int i = 0; i < requestedWorkers; i++) {
                Pointer workerState = getState(i + 1);
                /* Reuse the scanning slot for the isolate since it is read just once at thread start. */
                workerState.writeWord(STATE_SCANNING * wordSize(), isolate);
                OSThreadHandle thread = PlatformThreads.singleton().startThreadUnmanaged(gcWorkerRunFunc.getFunctionPointer(), workerState, WORKER_STACK_SIZE, false);
                if (thread.isNull()) {
                    break;
                }
                workerThreads.writeWord(i * wordSize(), thread);
                numWorkerThreads++;
                busy++;
            }
            busyWorkerThreads = busy;
            if (numWorkerThreads == 0) {
                /*
                 * Like HotSpot, which caps the active workers at the number it could create: with
                 * none, the GC thread does all work itself (see runQueuedWork).
                 */
                phase = PHASE_SEQUENTIAL;
            } else {
                waitUntilWorkerThreadsFinish();
            }
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private Pointer getState(int index) {
        return workerStates.add(index * workerStateSize);
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private static Pointer roundUp(Pointer p, int alignment) {
        return Word.unsigned((p.rawValue() + alignment - 1) & ~((long) alignment - 1));
    }

    @Uninterruptible(reason = "Tear-down in progress.")
    public void tearDown() {
        if (!initialized) {
            return;
        }

        initialized = false;

        /* Signal the worker threads so that they can shut down. */
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            phase = PHASE_SHUTDOWN;
            parPhase.broadcast();
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }

        for (int i = 0; i < numWorkerThreads; i++) {
            OSThreadHandle thread = workerThreads.readWord(i * wordSize());
            PlatformThreads.singleton().joinThreadUnmanaged(thread, Word.nullPointer());
            PlatformThreads.singleton().closeOSThreadHandle(thread);
        }
        busyWorkerThreads = 0;
        numWorkerThreads = 0;

        chunkQueue.teardown();
        UntrackedNullableNativeMemory.free(workerStatesAllocation);
        workerStatesAllocation = Word.nullPointer();
        workerStates = Word.nullPointer();
        UntrackedNullableNativeMemory.free(workerThreads);
        workerThreads = Word.nullPointer();

        PlatformThreads.singleton().deleteUnmanagedThreadLocal(workerStateTL);
        workerStateTL = Word.nullPointer();
    }

    private static int getWorkerCount() {
        int setting = NativeGCOptions.getParallelGCThreads();
        if (setting > 0) {
            return Math.min(setting, MAX_THREADS - 1);
        }
        return getDefaultWorkerCount(getActiveProcessorCount());
    }

    /**
     * The default number of worker threads, computed like HotSpot's {@code ParallelGCThreads}
     * ergonomics: one thread per processor up to 8 processors, and 5 more threads for every 8
     * processors above that.
     */
    static int getDefaultWorkerCount(int processors) {
        int threads = processors <= 8 ? processors : 8 + (processors - 8) * 5 / 8;
        return Math.max(1, Math.min(threads, MAX_THREADS - 1));
    }

    /** The processors this process may use, as {@link Runtime#availableProcessors()} computes it. */
    private static int getActiveProcessorCount() {
        int option = SubstrateOptions.ActiveProcessorCount.getValue();
        if (option > 0) {
            return option;
        }
        if (Container.isSupported() && Container.singleton().isContainerized()) {
            return Container.singleton().getActiveProcessorCount();
        }
        return Jvm.JVM_ActiveProcessorCount();
    }

    @Uninterruptible(reason = "Heap base is not set up yet.")
    @CEntryPoint(include = UseParallelGC.class, publishAs = CEntryPoint.Publish.NotPublished)
    @CEntryPointOptions(prologue = GCWorkerThreadPrologue.class, epilogue = CEntryPointOptions.NoEpilogue.class)
    private static WordBase gcWorkerRun(Pointer state) {
        try {
            ParallelGC.singleton().work(state);
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
        return Word.nullPointer();
    }

    @NeverInline("Prevent reads from floating up.")
    @Uninterruptible(reason = "Called from a GC worker thread.")
    private void work(Pointer state) {
        state.writeWord(STATE_SCANNING * wordSize(), Word.zero());
        PlatformThreads.singleton().setUnmanagedThreadLocalValue(workerStateTL, state);
        try {
            work0(state);
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    @Uninterruptible(reason = "Called from a GC worker thread.")
    private void work0(Pointer state) {
        int threadIndex = getCurrentThreadIndex();
        GCImpl gc = GCImpl.getGCImpl();
        while (true) {
            /* Own work first: it is the most recent, and other threads cannot take it. */
            if (gc.processLocalMarkStacks(threadIndex)) {
                continue;
            }
            if (scanOwnBuffers(state)) {
                continue;
            }

            Pointer first;
            Pointer second;
            mutex.lockNoTransitionUnspecifiedOwner();
            try {
                first = chunkQueue.pop();
                if (first.isNull()) {
                    /* Block until there is work. */
                    decrementBusyWorkers();
                    do {
                        parPhase.blockNoTransitionUnspecifiedOwner();
                    } while (phase == PHASE_SEQUENTIAL);
                    if (phase == PHASE_SHUTDOWN) {
                        /* The heap may be torn down: do not touch it anymore. */
                        return;
                    }
                    incrementBusyWorkers();
                    continue;
                }
                second = chunkQueue.pop();
            } finally {
                mutex.unlockNoTransitionUnspecifiedOwner();
            }
            process(first, second);
        }
    }

    @Uninterruptible(reason = "Called from a GC worker thread.")
    private static void process(Pointer taggedFirst, Pointer second) {
        int kind = (int) taggedFirst.and(KIND_MASK).rawValue();
        Pointer first = taggedFirst.and(Word.unsigned(KIND_MASK).not());
        GCImpl gc = GCImpl.getGCImpl();
        switch (kind) {
            case KIND_REGION:
                walkRegion(first, second);
                break;
            case KIND_UNALIGNED:
                UnalignedHeapChunk.walkObjectsInline((UnalignedHeapChunk.UnalignedHeader) first, gc.getGreyToBlackObjectVisitor());
                break;
            case KIND_OBJECT:
                gc.getGreyToBlackObjectVisitor().visitObject(first.toObjectNonNull());
                break;
            case KIND_ARRAY_RANGE:
                gc.scanArrayRangeInParallel(first.toObjectNonNull(), (int) second.rawValue());
                break;
            case KIND_FIXUP:
                gc.fixupChunkInParallel((AlignedHeapChunk.AlignedHeader) first);
                break;
            case KIND_PLAN:
                gc.planChunkInParallel((int) second.rawValue());
                break;
            case KIND_RELOCATE:
                gc.relocateChunkInParallel((int) second.rawValue());
                break;
            case KIND_COMPACT:
                gc.compactChunkInParallel((int) second.rawValue());
                break;
            default:
                throw VMError.shouldNotReachHere("Unknown kind of parallel GC work.");
        }
    }

    @AlwaysInline("GC performance")
    @Uninterruptible(reason = "Called from a GC worker thread.", mayBeInlined = true)
    private static void walkRegion(Pointer start, Pointer end) {
        GreyToBlackObjectVisitor visitor = GCImpl.getGCImpl().getGreyToBlackObjectVisitor();
        Pointer p = start;
        while (p.belowThan(end)) {
            Object obj = p.toObjectNonNull();
            visitor.visitObject(obj);
            p = p.add(LayoutEncoding.getSizeFromObjectInlineInGC(obj));
        }
    }

    /**
     * Scans the objects that the current thread copied into its own allocation buffers, or hands
     * them to idle threads. Returns false if there was nothing to do.
     */
    @Uninterruptible(reason = "Called from a GC worker thread.")
    private boolean scanOwnBuffers(Pointer state) {
        if (!scanBuffers) {
            return false;
        }
        for (int age = 1; age < getAges(); age++) {
            Pointer top = state.readWord(bufferOffset(age, BUFFER_TOP));
            Pointer scan = state.readWord(bufferOffset(age, BUFFER_SCAN));
            if (top.aboveThan(scan)) {
                if (hasIdleWorkers() && top.subtract(scan).aboveOrEqual(MIN_DONATED_REGION_SIZE)) {
                    mutex.lockNoTransitionUnspecifiedOwner();
                    try {
                        push(scan, top, KIND_REGION);
                    } finally {
                        mutex.unlockNoTransitionUnspecifiedOwner();
                    }
                    state.writeWord(bufferOffset(age, BUFFER_SCAN), top);
                    return true;
                }
                scanOwnBuffer(state, age, scan);
                return true;
            }
        }
        return false;
    }

    @Uninterruptible(reason = "Called from a GC worker thread.")
    private static void scanOwnBuffer(Pointer state, int age, Pointer scan) {
        state.writeWord(STATE_SCANNING * wordSize(), Word.unsigned(age + 1));
        state.writeWord(STATE_FROZEN_LIMIT * wordSize(), Word.zero());
        GreyToBlackObjectVisitor visitor = GCImpl.getGCImpl().getGreyToBlackObjectVisitor();
        Pointer p = scan;
        while (true) {
            /* The top moves while this thread copies objects into the buffer, so always re-read it. */
            Pointer frozenLimit = state.readWord(STATE_FROZEN_LIMIT * wordSize());
            Pointer limit = frozenLimit.isNonNull() ? frozenLimit : (Pointer) state.readWord(bufferOffset(age, BUFFER_TOP));
            if (p.aboveOrEqual(limit)) {
                break;
            }
            Object obj = p.toObjectNonNull();
            visitor.visitObject(obj);
            p = p.add(LayoutEncoding.getSizeFromObjectInlineInGC(obj));
        }
        if (((Pointer) state.readWord(STATE_FROZEN_LIMIT * wordSize())).isNull()) {
            /* Still the same buffer. */
            state.writeWord(bufferOffset(age, BUFFER_SCAN), p);
        }
        state.writeWord(STATE_SCANNING * wordSize(), Word.zero());
        state.writeWord(STATE_FROZEN_LIMIT * wordSize(), Word.zero());
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private void incrementBusyWorkers() {
        assert mutex.isOwner(true);
        busyWorkerThreads = busyWorkerThreads + 1;
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    private void decrementBusyWorkers() {
        assert mutex.isOwner(true);
        int busy = busyWorkerThreads - 1;
        busyWorkerThreads = busy;
        if (busy == 0) {
            phase = PHASE_SEQUENTIAL;
            seqPhase.signal();
        }
    }

    /**
     * Called by the main GC thread at the beginning of a collection.
     *
     * @param scanCopiedObjects false if objects that are copied are visited because they are marked
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public void beginCollection(boolean scanCopiedObjects) {
        assert initialized && phase == PHASE_SEQUENTIAL && chunkQueue.isEmpty();
        UnmanagedMemoryUtil.fill(workerStates, Word.unsigned(workerStateSize).multiply(numWorkerThreads + 1), (byte) 0);
        scanBuffers = scanCopiedObjects;
    }

    /**
     * Lets the worker threads scan all grey objects and waits until they are done. Called by the
     * main GC thread, which hands over the objects that it copied or marked itself. Returns false if
     * there was nothing to do.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    public boolean scanInParallel() {
        Pointer mainState = getState(0);
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            assert phase == PHASE_SEQUENTIAL;
            if (scanBuffers) {
                for (int age = 1; age < getAges(); age++) {
                    Pointer top = mainState.readWord(bufferOffset(age, BUFFER_TOP));
                    Pointer scan = mainState.readWord(bufferOffset(age, BUFFER_SCAN));
                    if (top.aboveThan(scan)) {
                        push(scan, top, KIND_REGION);
                        mainState.writeWord(bufferOffset(age, BUFFER_SCAN), top);
                    }
                }
            }
            GCImpl.getGCImpl().donateLocalMarkStacks(0, Integer.MAX_VALUE);
            return runQueuedWork();
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }
    }

    /**
     * Lets the worker threads update the references in all aligned chunks of the compacting old
     * generation, starting with {@code firstChunk}, and waits until they are done.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    public void fixupInParallel(AlignedHeapChunk.AlignedHeader firstChunk) {
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            for (AlignedHeapChunk.AlignedHeader chunk = firstChunk; chunk.isNonNull(); chunk = HeapChunk.getNext(chunk)) {
                push(HeapChunk.asPointer(chunk), Word.nullPointer(), KIND_FIXUP);
            }
            runQueuedWork();
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }
    }

    /**
     * Lets the worker threads find the live object sequences in the chunks of {@code plan}, which
     * are all aligned chunks of the compacting old generation, and waits until they are done.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    public void planInParallel(ParallelCompactionPlan plan) {
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            for (int i = 0; i < plan.getCount(); i++) {
                push(HeapChunk.asPointer(plan.getChunk(i)), Word.unsigned(i), KIND_PLAN);
            }
            runQueuedWork();
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }
    }

    /**
     * Lets the worker threads compute the new addresses of the objects in the chunks of
     * {@code plan} whose objects move together, and waits until they are done.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    public void relocateInParallel(ParallelCompactionPlan plan) {
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            for (int i = 0; i < plan.getCount(); i++) {
                if (plan.getRelocationBase(i).isNonNull()) {
                    push(HeapChunk.asPointer(plan.getChunk(i)), Word.unsigned(i), KIND_RELOCATE);
                }
            }
            runQueuedWork();
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }
    }

    /**
     * Lets the worker threads move the objects of all chunks in {@code plan} and waits until they are
     * done. The work queue is a stack, so the chunks are pushed in reverse to be taken in list order:
     * a thread only waits for chunks earlier in the list, which other threads have already taken.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    public void compactInParallel(ParallelCompactionPlan plan) {
        mutex.lockNoTransitionUnspecifiedOwner();
        try {
            for (int i = plan.getCount() - 1; i >= 0; i--) {
                push(HeapChunk.asPointer(plan.getChunk(i)), Word.unsigned(i), KIND_COMPACT);
            }
            runQueuedWork();
        } finally {
            mutex.unlockNoTransitionUnspecifiedOwner();
        }
    }

    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    private boolean runQueuedWork() {
        assert mutex.isOwner(true);
        if (chunkQueue.isEmpty()) {
            return false;
        }
        if (numWorkerThreads == 0) {
            runQueuedWorkOnThisThread();
            return true;
        }
        /* Worker threads count themselves as busy when they wake up. */
        phase = PHASE_PARALLEL;
        parPhase.broadcast();
        waitUntilWorkerThreadsFinish();
        assert chunkQueue.isEmpty() && busyWorkerThreads == 0;
        return true;
    }

    /**
     * Without worker threads, the GC thread takes the work items in the same order as worker
     * threads would. It stays in the sequential phase, where allocation and copying behave as when
     * it scans roots. The lock is released while working because copying may need it.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    private void runQueuedWorkOnThisThread() {
        assert phase == PHASE_SEQUENTIAL;
        Pointer first = chunkQueue.pop();
        while (first.isNonNull()) {
            Pointer second = chunkQueue.pop();
            mutex.unlockNoTransitionUnspecifiedOwner();
            try {
                process(first, second);
            } finally {
                mutex.lockNoTransitionUnspecifiedOwner();
            }
            first = chunkQueue.pop();
        }
    }

    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    private void waitUntilWorkerThreadsFinish() {
        assert mutex.isOwner(true);
        while (phase != PHASE_SEQUENTIAL) {
            seqPhase.blockNoTransitionUnspecifiedOwner();
        }
    }

    /**
     * Verifies that no thread has objects in its allocation buffers that were not scanned, i.e.,
     * that no objects were copied after the last {@link #scanInParallel}.
     */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    public boolean verifyAllCopiedObjectsScanned() {
        if (scanBuffers) {
            for (int i = 0; i <= numWorkerThreads; i++) {
                Pointer state = getState(i);
                for (int age = 1; age < getAges(); age++) {
                    if (((Pointer) state.readWord(bufferOffset(age, BUFFER_TOP))).aboveThan((Pointer) state.readWord(bufferOffset(age, BUFFER_SCAN)))) {
                        return false;
                    }
                }
            }
        }
        return chunkQueue.isEmpty();
    }

    /**
     * Fills the unused ends of the allocation buffers of all threads so that the heap can be walked,
     * and forgets the buffers. Called by the main GC thread after the last parallel phase.
     */
    @Uninterruptible(reason = "Locking without transition requires that the whole critical section is uninterruptible.")
    public void retireAllBuffers() {
        chunkQueue.shrink();
        for (int i = 0; i <= numWorkerThreads; i++) {
            Pointer state = getState(i);
            for (int age = 1; age < getAges(); age++) {
                Pointer top = state.readWord(bufferOffset(age, BUFFER_TOP));
                if (top.isNonNull()) {
                    ObjectPromoter.fillAllocationBufferEnd(top, state.readWord(bufferOffset(age, BUFFER_END)), age);
                    state.writeWord(bufferOffset(age, BUFFER_TOP), Word.nullPointer());
                    state.writeWord(bufferOffset(age, BUFFER_END), Word.nullPointer());
                    state.writeWord(bufferOffset(age, BUFFER_SCAN), Word.nullPointer());
                }
            }
        }
    }

    private static Log verboseGCLog() {
        return SubstrateGCOptions.VerboseGC.getValue() ? Log.log() : Log.noopLog();
    }

    /** The number of space ages: eden (unused here), the survivor spaces and the old generation. */
    @Fold
    static int getAges() {
        return HeapParameters.getMaxSurvivorSpaces() + 2;
    }

    @Fold
    static int getStateWords() {
        return STATE_BUFFERS + getAges() * BUFFER_WORDS;
    }

    private static final class GCWorkerThreadPrologue implements CEntryPointOptions.Prologue {
        @Uninterruptible(reason = "prologue")
        @SuppressWarnings("unused")
        public static void enter(Pointer state) {
            WriteCurrentVMThreadNode.writeCurrentVMThread(Word.nullPointer());
            Isolate isolate = (Isolate) state.readWord(STATE_SCANNING * wordSize());
            CEntryPointSnippets.initBaseRegisters(Isolates.getHeapBase(isolate));
        }
    }

    private static final class UseParallelGC implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            return ParallelGC.isEnabled();
        }
    }
}

@Platforms(Platform.HOSTED_ONLY.class)
@AutomaticallyRegisteredFeature
@SuppressWarnings("unused")
class ParallelGCFeature implements InternalFeature {
    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return ParallelGC.isEnabled();
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        UserError.guarantee(SubstrateOptions.MultiThreaded.getValue(), "The parallel garbage collector ('--gc=parallel') requires multithreading support.");
        ImageSingletons.add(ParallelGC.class, new ParallelGC());
    }
}
