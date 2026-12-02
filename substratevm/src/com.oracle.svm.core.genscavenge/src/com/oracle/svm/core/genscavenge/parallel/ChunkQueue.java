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

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.api.replacements.Fold;

/**
 * A stack of words that describe work for the GC threads of {@link ParallelGC}, such as regions of
 * "grey" heap chunks that need to be scanned. GC workers threads may only access the queue if they
 * hold {@link ParallelGC#getMutex()}.
 */
public class ChunkQueue {
    private static final int INITIAL_SIZE = 1024 * wordSize();

    private Pointer buffer;
    private int size;
    private int top;

    @Fold
    static int wordSize() {
        return SubstrateTarget.getWordSize();
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    ChunkQueue() {
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    void initialize() {
        assert top == 0 && size == 0 && buffer.isNull();
        top = 0;
        size = INITIAL_SIZE;
        buffer = UntrackedNullableNativeMemory.malloc(Word.unsigned(size));
        VMError.guarantee(buffer.isNonNull(), "Failed to allocate native memory for the parallel GC chunk queue.");
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    void push(Pointer ptr) {
        assert ParallelGC.singleton().getMutex().isOwner(true);
        if (top >= size) {
            size *= 2;
            assert top < size;
            buffer = UntrackedNullableNativeMemory.realloc(buffer, Word.unsigned(size));
            VMError.guarantee(buffer.isNonNull(), "Failed to allocate native memory for the parallel GC chunk queue.");
        }
        buffer.writeWord(top, ptr);
        top += wordSize();
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    Pointer pop() {
        assert ParallelGC.singleton().getMutex().isOwner(true);
        if (top > 0) {
            top -= wordSize();
            return buffer.readWord(top);
        }
        return Word.nullPointer();
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    boolean isEmpty() {
        return top == 0;
    }

    /** Frees the memory of a queue that grew large, for example when many roots were handed over. */
    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    void shrink() {
        assert top == 0;
        if (size > INITIAL_SIZE) {
            Pointer smaller = UntrackedNullableNativeMemory.realloc(buffer, Word.unsigned(INITIAL_SIZE));
            if (smaller.isNonNull()) {
                buffer = smaller;
                size = INITIAL_SIZE;
            }
        }
    }

    @Uninterruptible(reason = "Called from uninterruptible code.", mayBeInlined = true)
    void teardown() {
        UntrackedNullableNativeMemory.free(buffer);
        buffer = Word.nullPointer();
        size = 0;
        top = 0;
    }
}
