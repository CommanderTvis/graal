/*
 * Copyright (c) 2021, 2021, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.graal.pointsto.heap;

import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.graal.pointsto.util.AnalysisFuture;

import jdk.graal.compiler.core.common.type.CompressibleConstant;
import jdk.vm.ci.meta.JavaConstant;

/**
 * The heap snapshot. It stores all object snapshots and provides methods to access and update them.
 */
public class ImageHeap {

    /**
     * Map the original object *and* the replaced object to the same snapshot. The value is either a
     * not-yet-executed {@link AnalysisFuture} of {@link ImageHeapConstant} or its results, an
     * {@link ImageHeapConstant}. Not all objects in this cache are reachable.
     */
    private final ConcurrentHashMap<JavaConstant, /* ImageHeapConstant */ Object> objectsCache;
    /**
     * Store a mapping from types to the reachable object snapshots. An object is added only once,
     * when {@link ImageHeapConstant#markReachable} succeeds, so the snapshots of a type are kept in
     * a {@link ReachableObjects} list instead of a set, which needs several times more memory per
     * object.
     */
    private final Map<AnalysisType, ReachableObjects> reachableObjects;

    /*
     * Note on the idea of merging the heapObjects and typesToObjects maps:
     *
     * - heapObjects maps both the original and the replaced JavaConstant objects to the
     * corresponding ImageHeapObject (which also wraps the replaced JavaConstant).
     *
     * - typesToObjects maps the AnalysisType of the replaced objects to the collection of
     * corresponding ImageHeapObject
     *
     * - If we were to combine the two into a Map<AnalysisType, Map<JavaConstant, Object>> which
     * type do we use as a key? That would be the type of the JavaConstant object, but that doesn't
     * always match with the type of the ImageHeapObject in case of object replacers that change
     * type. This can lead to issues when trying to iterate objects of a specific type, e.g., to
     * walk its fields. We could use the type of the replaced object wrapped in the ImageHeapObject,
     * but then we wouldn't have a direct way to get from the original JavaConstant to the
     * corresponding ImageHeapObject. Which means that we would need to run the replacers *before*
     * checking if we already have a registered ImageHeapObject task (in
     * ImageHeapScanner.getOrCreateConstantReachableTask()), so may end up running the replacers
     * more often, otherwise we can end up with duplicated ImageHeapObject snapshots.
     */

    public ImageHeap() {
        objectsCache = new ConcurrentHashMap<>();
        reachableObjects = new ConcurrentHashMap<>();
    }

    /** Get the constant snapshot from the cache. */
    public Object getSnapshot(JavaConstant constant) {
        JavaConstant uncompressed = CompressibleConstant.uncompress(constant);
        if (uncompressed instanceof ImageHeapConstant imageHeapConstant) {
            /*
             * A base layer constant was in the objectsCache from the base image. It might not have
             * been put in the objectsCache of the extension image yet.
             */
            assert imageHeapConstant.getHostedObject() == null || imageHeapConstant.isInSharedLayer() || objectsCache.get(imageHeapConstant.getHostedObject()).equals(imageHeapConstant);
            return imageHeapConstant;
        }
        return objectsCache.get(uncompressed);
    }

    /** Record the future computing the snapshot in the heap. */
    public Object setTask(JavaConstant constant, AnalysisFuture<ImageHeapConstant> task) {
        assert !(constant instanceof ImageHeapConstant) : constant;
        return objectsCache.putIfAbsent(CompressibleConstant.uncompress(constant), task);
    }

    /** Record the snapshot in the heap. */
    public void setValue(JavaConstant constant, ImageHeapConstant value) {
        assert !(constant instanceof ImageHeapConstant) : constant;
        Object previous = objectsCache.put(CompressibleConstant.uncompress(constant), value);
        AnalysisError.guarantee(!(previous instanceof ImageHeapConstant) || previous.equals(value), "An ImageHeapConstant: %s is already registered for hosted JavaConstant: %s.", previous, constant);
    }

    /**
     * Returns the reachable snapshots of the type. Iterating over them while other threads add
     * snapshots is safe: the iteration sees at least the snapshots that were added before it
     * started.
     */
    public Collection<ImageHeapConstant> getReachableObjects(AnalysisType type) {
        Collection<ImageHeapConstant> objects = reachableObjects.get(type);
        return objects == null ? Collections.emptyList() : objects;
    }

    public Map<AnalysisType, ? extends Collection<ImageHeapConstant>> getReachableObjects() {
        return reachableObjects;
    }

    /**
     * Records a snapshot that has just become reachable. Must be called at most once per snapshot,
     * i.e., only by the thread for which {@link ImageHeapConstant#markReachable} succeeded.
     */
    public void addReachableObject(AnalysisType type, ImageHeapConstant heapObj) {
        assert heapObj.isReachable() : heapObj;
        reachableObjects.computeIfAbsent(type, t -> new ReachableObjects()).add(heapObj);
    }

    /**
     * An append-only list that can be iterated while other threads append to it. Additions are
     * serialized by the lock of the list. A reader first reads the volatile {@link #size} and then
     * the volatile {@link #elements}: an array that is read later is either the same array or a
     * larger copy, and in both cases holds the first {@code size} elements, which were written
     * before {@code size} was published.
     */
    static final class ReachableObjects extends AbstractCollection<ImageHeapConstant> {
        private volatile ImageHeapConstant[] elements = new ImageHeapConstant[2];
        private volatile int size;

        @Override
        public synchronized boolean add(ImageHeapConstant constant) {
            ImageHeapConstant[] array = elements;
            int n = size;
            if (n == array.length) {
                array = Arrays.copyOf(array, n + (n >> 1) + 1);
                elements = array;
            }
            array[n] = constant;
            size = n + 1;
            return true;
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        public Iterator<ImageHeapConstant> iterator() {
            int n = size;
            ImageHeapConstant[] array = elements;
            return new Iterator<>() {
                private int next;

                @Override
                public boolean hasNext() {
                    return next < n;
                }

                @Override
                public ImageHeapConstant next() {
                    if (next >= n) {
                        throw new NoSuchElementException();
                    }
                    return array[next++];
                }
            };
        }
    }
}
