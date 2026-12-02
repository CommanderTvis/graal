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
package com.oracle.svm.core;

import java.util.function.BooleanSupplier;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CEntryPointLiteral;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.function.CLibrary;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordBase;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.headers.LibC;
import com.oracle.svm.core.thread.PlatformThreads;
import com.oracle.svm.guest.staging.JavaMainSupport;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.c.function.CEntryPointActions;
import com.oracle.svm.guest.staging.c.function.CEntryPointErrors;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.c.function.CEntryPointSetup;
import com.oracle.svm.guest.staging.core.thread.OSThreadHandle;
import com.oracle.svm.guest.staging.jdk.InternalVMMethod;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/**
 * AppKit only works if the initial thread of the process runs a CoreFoundation run loop. As in the
 * JDK launcher, images that need this run the Java main method on a new thread and park the initial
 * thread in the run loop. The new thread also shuts the VM down and terminates the process, so the
 * run loop stays available to shutdown hooks.
 */
@InternalVMMethod
public final class DarwinMainRunLoop {
    @Platforms(Platform.HOSTED_ONLY.class) //
    private static volatile boolean required;

    /** Evaluated before the isolate exists, so the decision cannot live in the image heap. */
    private static final CGlobalData<Pointer> REQUIRED = CGlobalDataFactory.createBytes(() -> new byte[]{(byte) (required ? 1 : 0)});

    private static final CGlobalData<CCharPointer> START_THREAD_ERROR_MESSAGE = CGlobalDataFactory.createCString(
                    "Running the main entry point next to the main run loop failed. Platform thread failed to start.");
    private static final CGlobalData<CCharPointer> ATTACH_THREAD_ERROR_MESSAGE = CGlobalDataFactory.createCString("Thread that the main entry point is running on failed to attach.");

    private DarwinMainRunLoop() {
    }

    /** Must be called before the image is laid out. */
    @Platforms(Platform.HOSTED_ONLY.class)
    public static void require() {
        required = true;
    }

    @Uninterruptible(reason = "Thread state not set up yet.")
    static boolean isRequired() {
        return REQUIRED.get().readByte(0) != 0;
    }

    /** Never returns: the thread that runs the main entry point terminates the process. */
    @Uninterruptible(reason = "Thread state not setup yet.")
    static int run(int argc, CCharPointerPointer argv) {
        try {
            Isolate isolate = JavaMainWrapper.createMainIsolate(argc, argv);
            long javaStackSize = JavaMainWrapper.getJavaStackSize();
            JavaMainWrapper.detachCurrentThread();
            startRunnerAndPark(isolate, javaStackSize, RunMainRoutinePointerHolder.ROUTINE.getFunctionPointer());
            return 1;
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    @Uninterruptible(reason = "Thread state detached.", calleeMustBe = false)
    private static void startRunnerAndPark(Isolate isolate, long javaStackSize, CFunctionPointer routine) {
        OSThreadHandle runner = PlatformThreads.singleton().startThreadUnmanaged(routine, isolate, javaStackSize, true);
        if (runner.isNull()) {
            CEntryPointActions.failFatally(1, START_THREAD_ERROR_MESSAGE.get());
            return;
        }
        Native.parkMainRunLoop();
    }

    private static final class IncludeRunMainRoutine implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            return Platform.includedIn(Platform.DARWIN.class) && ImageSingletons.contains(JavaMainSupport.class);
        }
    }

    @SuppressWarnings("unused")
    @Uninterruptible(reason = "Thread state not setup yet.")
    @CEntryPoint(name = "__svm_DarwinMainRunLoop_runMainRoutine", include = IncludeRunMainRoutine.class)
    @CEntryPointOptions(prologue = CEntryPointOptions.NoPrologue.class, epilogue = CEntryPointOptions.NoEpilogue.class)
    static WordBase runMainRoutine(PointerBase data) {
        Isolate isolate = (Isolate) data;
        int code = CEntryPointActions.enterAttachThread(isolate, false);
        if (code != CEntryPointErrors.NO_ERROR) {
            CEntryPointActions.failFatally(code, ATTACH_THREAD_ERROR_MESSAGE.get());
            return Word.signed(1);
        }
        try {
            JavaMainWrapper.reassignMainThreadObject();
            int exitStatus = JavaMainWrapper.runCore();
            CEntryPointSetup.LeaveDetachThreadEpilogue.leave();

            JavaMainWrapper.runShutdownOnInitialThread(isolate);
            exitProcess(exitStatus);
            return Word.signed(exitStatus);
        } catch (Throwable e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    @Uninterruptible(reason = "The isolate is shut down and the process terminates.", calleeMustBe = false)
    private static void exitProcess(int status) {
        LibC.exit(status);
    }

    private static final class RunMainRoutinePointerHolder {
        static final CEntryPointLiteral<CFunctionPointer> ROUTINE = CEntryPointLiteral.create(DarwinMainRunLoop.class, "runMainRoutine", PointerBase.class);
    }

    @Platforms(Platform.DARWIN.class)
    @CLibrary(value = "darwin", requireStatic = true)
    private static final class Native {
        @CFunction(value = "svm_parkMainRunLoop", transition = CFunction.Transition.NO_TRANSITION)
        static native void parkMainRunLoop();
    }
}
