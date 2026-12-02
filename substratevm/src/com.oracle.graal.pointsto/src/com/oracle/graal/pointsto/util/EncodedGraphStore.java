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
package com.oracle.graal.pointsto.util;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import jdk.graal.compiler.bytecode.ResolvedJavaMethodBytecode;
import jdk.graal.compiler.core.common.type.Stamp;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.graph.NodeSourcePosition;
import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.nodes.FieldLocationIdentity;
import jdk.graal.compiler.nodes.GraphEncoder;
import jdk.graal.compiler.nodes.ProfileData.BranchProbabilityData;
import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaMethodProfile;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.JavaTypeProfile;
import jdk.vm.ci.meta.PrimitiveConstant;
import jdk.vm.ci.meta.ResolvedJavaField;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.TriState;

/**
 * Keeps {@link EncodedGraph encoded graphs} in a temporary file instead of in the Java heap of the
 * image builder. An image with a million methods otherwise holds several gigabytes of encoded
 * graphs, each of which is read only a few times: the graph that bytecode parsing produces, the
 * graph that the static analysis hands to the compilation, and the graph that is compiled.
 * <p>
 * An encoded graph is a byte array and a table of the objects that the nodes refer to. The byte
 * array is written as it is. For the objects there are three cases:
 * <ul>
 * <li>Objects without identity, whose every use only looks at their value, are written by value
 * and created anew when the graph is read: boxed primitives, primitive constants, profiles, arrays
 * of elements of the universe, and {@linkplain NodeSourcePosition node source positions}, which
 * are the bulk of what a graph owns.</li>
 * <li>Arrays and collections of other kinds, which belong to one node of one graph, stay in the
 * heap, referenced by the {@link Handle handle} of the graph.</li>
 * <li>All other objects are entered into a table of the store, and their index is written. These
 * are the elements of the universe, enumeration values, constants of the compiler and so on, which
 * are alive anyway, and few objects of other kinds. Immutable objects with value equality, such as
 * stamps, are entered once for all equal instances.</li>
 * </ul>
 * A graph that is read back is therefore equal to the one that was written, and it refers to the
 * same objects wherever identity can matter.
 * <p>
 * The file only grows: a graph that is replaced or no longer needed leaves a hole. The file is
 * deleted when the store is {@linkplain #close() closed}, which is when the build phase that needs
 * the graphs ends.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class EncodedGraphStore {

    /**
     * A graph in the store. Besides the position in the file, it holds the objects of the graph
     * that have to keep their identity and that no other graph is known to refer to.
     */
    public static final class Handle {
        private final EncodedGraphStore store;
        private final long position;
        private final int length;
        private final Object[] locals;
        /** The graph while the garbage collector does not need its memory. */
        private volatile SoftReference<EncodedGraph> cached;

        private Handle(EncodedGraphStore store, long position, int length, Object[] locals, EncodedGraph graph) {
            this.store = store;
            this.position = position;
            this.length = length;
            this.locals = locals;
            this.cached = graph == null ? null : new SoftReference<>(graph);
        }
    }

    private static final int TAG_NULL = 0;
    private static final int TAG_SHARED = 1;
    private static final int TAG_LOCAL = 2;
    private static final int TAG_POSITION = 3;
    private static final int TAG_INTEGER = 4;
    private static final int TAG_LONG = 5;
    private static final int TAG_TRUE = 6;
    private static final int TAG_FALSE = 7;
    private static final int TAG_DOUBLE = 8;
    private static final int TAG_FLOAT = 9;
    private static final int TAG_SHORT = 10;
    private static final int TAG_BYTE = 11;
    private static final int TAG_CHARACTER = 12;
    private static final int TAG_PRIMITIVE_CONSTANT = 13;
    /** Not an object of the table: adds a position that later objects and positions refer to. */
    private static final int TAG_DEFINE_POSITION = 14;
    private static final int TAG_TYPE_PROFILE = 15;
    private static final int TAG_METHOD_PROFILE = 16;
    private static final int TAG_INT_ARRAY = 17;
    private static final int TAG_SHARED_ARRAY = 18;

    private static final int FLAG_TRACK_NODE_SOURCE_POSITION = 1;
    private static final int FLAG_HAS_UNSAFE_ACCESS = 2;
    private static final int FLAG_INLINED_METHODS = 4;

    private static final int POSITION_PLAIN = 0;
    private static final int POSITION_PLACEHOLDER = 1;
    private static final int POSITION_SUBSTITUTION = 2;

    private static final JavaKind[] KINDS = JavaKind.values();
    private static final TriState[] TRI_STATES = TriState.values();

    private final String name;
    private final Path file;
    private final FileChannel channel;
    private final AtomicLong end = new AtomicLong();
    private final boolean cacheGraphs;
    private final int minimumEncodingSize;
    private final boolean collectStatistics;
    private volatile boolean sealed;
    private volatile boolean closed;

    /** The objects that graphs share, by identity, and their indexes. */
    private final IdentityHashMap<Object, Integer> sharedIndexes = new IdentityHashMap<>();
    /** The one instance that stands for all equal instances of an immutable value class. */
    private final HashMap<Object, Object> canonicalValues = new HashMap<>();
    private volatile Object[] sharedObjects = new Object[1024];
    private int sharedCount;

    private final AtomicLong graphsWritten = new AtomicLong();
    private final AtomicLong graphsRead = new AtomicLong();
    private final AtomicLong graphsKept = new AtomicLong();
    private final AtomicLong bytesWritten = new AtomicLong();
    private final AtomicLong localObjects = new AtomicLong();
    private final Map<String, long[]> localClasses = new HashMap<>();

    private EncodedGraphStore(String name, Path file, FileChannel channel, boolean cacheGraphs, int minimumEncodingSize, boolean collectStatistics) {
        this.name = name;
        this.file = file;
        this.channel = channel;
        this.cacheGraphs = cacheGraphs;
        this.minimumEncodingSize = minimumEncodingSize;
        this.collectStatistics = collectStatistics;
    }

    /**
     * Creates a store with a new file in the given directory.
     *
     * @param cacheGraphs whether a graph also stays reachable through a soft reference, for
     *            graphs that are read many times
     * @param minimumEncodingSize graphs whose encoding is shorter stay in the heap. Small graphs
     *            are the ones that are inlined, so they are read often, and they are a small part
     *            of the bytes of all graphs
     */
    public static EncodedGraphStore create(Path directory, String name, boolean cacheGraphs, int minimumEncodingSize, boolean collectStatistics) {
        try {
            Path file = directory == null ? Files.createTempFile("svm-graphs-" + name + "-", ".bin") : Files.createTempFile(directory, "graphs-" + name + "-", ".bin");
            FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
            return new EncodedGraphStore(name, file, channel, cacheGraphs, minimumEncodingSize, collectStatistics);
        } catch (IOException e) {
            throw AnalysisError.shouldNotReachHere("Cannot create the file for encoded graphs in " + directory, e);
        }
    }

    /**
     * Writes the graph to the store.
     *
     * @return the handle of the graph, or the graph itself if it stays in the heap
     */
    public Object put(EncodedGraph graph) {
        if (sealed || graph == null || graph.getClass() != EncodedGraph.class || graph.getEncoding().length < minimumEncodingSize ||
                        graph.getNodeClasses() != GraphEncoder.GLOBAL_NODE_CLASS_MAP || graph.getAssumptions() != null) {
            graphsKept.incrementAndGet();
            return graph;
        }
        Writer writer = new Writer();
        if (!writer.write(graph)) {
            /* Sealed in the meantime. */
            graphsKept.incrementAndGet();
            return graph;
        }
        byte[] bytes = writer.buffer;
        int length = writer.position;
        long position = end.getAndAdd(length);
        try {
            ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, length);
            long at = position;
            while (buffer.hasRemaining()) {
                at += channel.write(buffer, at);
            }
        } catch (IOException e) {
            if (sealed) {
                /* The file was released while this graph was written. */
                graphsKept.incrementAndGet();
                return graph;
            }
            throw AnalysisError.shouldNotReachHere("Cannot write an encoded graph to " + file, e);
        }
        graphsWritten.incrementAndGet();
        bytesWritten.addAndGet(length);
        Object[] locals = writer.locals == null ? null : writer.locals.toArray();
        if (locals != null) {
            localObjects.addAndGet(locals.length);
            if (collectStatistics) {
                synchronized (localClasses) {
                    for (Object local : locals) {
                        localClasses.computeIfAbsent(local.getClass().getName(), k -> new long[1])[0]++;
                    }
                }
            }
        }
        return new Handle(this, position, length, locals, cacheGraphs ? graph : null);
    }

    /**
     * Returns the graph for what {@link #put} returned: the graph itself or its handle.
     */
    public static EncodedGraph resolve(Object graphOrHandle) {
        if (graphOrHandle instanceof Handle handle) {
            return handle.store.read(handle);
        }
        return (EncodedGraph) graphOrHandle;
    }

    private EncodedGraph read(Handle handle) {
        SoftReference<EncodedGraph> reference = handle.cached;
        EncodedGraph graph = reference == null ? null : reference.get();
        if (graph != null) {
            return graph;
        }
        AnalysisError.guarantee(!closed, "The encoded graphs of the store '%s' were released already. Build without SpillEncodedGraphs and report this.", name);
        byte[] bytes = new byte[handle.length];
        try {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            long at = handle.position;
            while (buffer.hasRemaining()) {
                int count = channel.read(buffer, at);
                AnalysisError.guarantee(count > 0, "Unexpected end of %s", file);
                at += count;
            }
        } catch (IOException e) {
            throw AnalysisError.shouldNotReachHere("Cannot read an encoded graph from " + file, e);
        }
        graphsRead.incrementAndGet();
        graph = new Reader(bytes, handle.locals).read();
        if (cacheGraphs) {
            handle.cached = new SoftReference<>(graph);
        }
        return graph;
    }

    /**
     * No more graphs are written: {@link #put} returns its argument from now on. The graphs that
     * were written remain readable. Releases what only writing needs.
     */
    public synchronized void seal() {
        if (sealed) {
            return;
        }
        sealed = true;
        if (collectStatistics) {
            printStatistics();
        }
        sharedIndexes.clear();
        canonicalValues.clear();
    }

    /**
     * Releases the file and with it all graphs that were written. Must only be called when no
     * handle of this store is used anymore.
     */
    public synchronized void close() {
        seal();
        if (closed) {
            return;
        }
        closed = true;
        try {
            channel.close();
            Files.deleteIfExists(file);
        } catch (IOException e) {
            /* The file is in a temporary directory, which is removed in any case. */
        }
        sharedObjects = null;
    }

    private void printStatistics() {
        StringBuilder text = new StringBuilder();
        text.append(String.format("[graph store %s] %d graphs written (%d MB), %d read back, %d kept in the heap; %d shared objects, %d objects of written graphs kept in the heap%n",
                        name, graphsWritten.get(), bytesWritten.get() >> 20, graphsRead.get(), graphsKept.get(), sharedCount, localObjects.get()));
        synchronized (localClasses) {
            TreeMap<Long, String> largest = new TreeMap<>();
            for (Map.Entry<String, long[]> entry : localClasses.entrySet()) {
                largest.merge(-entry.getValue()[0], entry.getKey(), (a, b) -> a + ", " + b);
            }
            int shown = 0;
            for (Map.Entry<Long, String> entry : largest.entrySet()) {
                if (shown++ >= 15) {
                    break;
                }
                text.append(String.format("[graph store %s]   kept in the heap: %d %s%n", name, -entry.getKey(), entry.getValue()));
            }
        }
        System.out.print(text);
    }

    /**
     * The index of an object that graphs share. An immutable value object is first replaced by the
     * instance that stands for all instances equal to it.
     */
    private synchronized int sharedIndex(Object object, boolean byValue) {
        if (sealed) {
            return -1;
        }
        Object shared = object;
        if (byValue) {
            Object canonical = canonicalValues.get(object);
            if (canonical == null) {
                /* The set of flags of a graph can still change after the graph was encoded. */
                canonical = object instanceof EnumSet<?> set ? set.clone() : object;
                canonicalValues.put(canonical, canonical);
            }
            shared = canonical;
        }
        Integer index = sharedIndexes.get(shared);
        if (index == null) {
            index = sharedCount;
            Object[] objects = sharedObjects;
            if (sharedCount == objects.length) {
                objects = Arrays.copyOf(objects, sharedCount * 2);
            }
            objects[sharedCount++] = shared;
            /* The volatile write makes the element visible to readers that do not take the lock. */
            sharedObjects = objects;
            sharedIndexes.put(shared, index);
        }
        return index;
    }

    /**
     * Returns the shared object with the given index. A reader only knows an index from a graph in
     * the file, which was written after the object was entered, so the lock is rarely needed.
     */
    private Object sharedObject(int index) {
        Object[] objects = sharedObjects;
        Object object = objects != null && index < objects.length ? objects[index] : null;
        if (object == null) {
            synchronized (this) {
                object = sharedObjects[index];
            }
        }
        return object;
    }

    /** Whether all uses of the object only look at its value, which never changes. */
    private static boolean isImmutableValue(Object object) {
        if (object instanceof Stamp || object instanceof EnumSet<?>) {
            return true;
        }
        Class<?> type = object.getClass();
        return type == StampPair.class || type == FieldLocationIdentity.class || type == ResolvedJavaMethodBytecode.class || type == BranchProbabilityData.class;
    }

    /**
     * Whether the object keeps its identity when a graph is read, by being entered into the table
     * of the store. Arrays and collections are not: they belong to one node of one graph, so
     * each would stay in the table for as long as the store exists. Everything else is either an
     * element of the universe or a constant of the compiler, or there are few of it.
     */
    private static boolean isSharedIdentity(Object object) {
        return !(object.getClass().isArray() || object instanceof Collection<?> || object instanceof Map<?, ?>);
    }

    /** An array that is written as its elements, which all are in the table of the store. */
    private static boolean isSharedArray(Object object) {
        if (!(object instanceof Object[] array) || object.getClass().getComponentType().isArray()) {
            return false;
        }
        for (Object element : array) {
            if (element != null && !(element instanceof JavaType || element instanceof ResolvedJavaMethod || element instanceof ResolvedJavaField || element instanceof Enum<?>)) {
                return false;
            }
        }
        return true;
    }

    private final class Writer {
        private byte[] buffer = new byte[1024];
        private int position;
        private ArrayList<Object> locals;
        /** The positions of this graph in the order in which they are written, callers first. */
        private IdentityHashMap<NodeSourcePosition, Integer> positions;
        /** Set when the store was sealed while this graph was written. */
        private boolean failed;

        private void ensure(int count) {
            if (position + count > buffer.length) {
                buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, position + count));
            }
        }

        private void putByte(int value) {
            ensure(1);
            buffer[position++] = (byte) value;
        }

        private void putUnsigned(long value) {
            ensure(10);
            long rest = value;
            while ((rest & ~0x7FL) != 0) {
                buffer[position++] = (byte) ((rest & 0x7F) | 0x80);
                rest >>>= 7;
            }
            buffer[position++] = (byte) rest;
        }

        private void putSigned(long value) {
            putUnsigned((value << 1) ^ (value >> 63));
        }

        private void putLong(long value) {
            ensure(8);
            for (int shift = 0; shift < 64; shift += 8) {
                buffer[position++] = (byte) (value >>> shift);
            }
        }

        private void putShared(Object object, boolean byValue) {
            int index = sharedIndex(object, byValue);
            if (index < 0) {
                failed = true;
            } else {
                putUnsigned(index);
            }
        }

        /** @return false if the store was sealed in the meantime, and what was written is of no use */
        private boolean write(EncodedGraph graph) {
            List<ResolvedJavaMethod> inlinedMethods = graph.getInlinedMethods();
            int flags = (graph.trackNodeSourcePosition() ? FLAG_TRACK_NODE_SOURCE_POSITION : 0) | (graph.hasUnsafeAccess() ? FLAG_HAS_UNSAFE_ACCESS : 0) |
                            (inlinedMethods != null ? FLAG_INLINED_METHODS : 0);
            putByte(flags);
            putUnsigned(graph.getStartOffset());
            byte[] encoding = graph.getEncoding();
            putUnsigned(encoding.length);
            ensure(encoding.length);
            System.arraycopy(encoding, 0, buffer, position, encoding.length);
            position += encoding.length;
            if (inlinedMethods != null) {
                putUnsigned(inlinedMethods.size());
                for (ResolvedJavaMethod method : inlinedMethods) {
                    putShared(method, false);
                }
            }
            Object[] objects = graph.getObjects();
            putUnsigned(objects.length);
            for (Object object : objects) {
                writeObject(object);
            }
            return !failed;
        }

        private void writeObject(Object object) {
            if (object == null) {
                putByte(TAG_NULL);
            } else if (object instanceof NodeSourcePosition sourcePosition && isPlainPosition(sourcePosition)) {
                /* Defines the position and its callers first, unless they are defined already. */
                int index = positionIndex(sourcePosition);
                putByte(TAG_POSITION);
                putUnsigned(index);
            } else if (object instanceof Integer value) {
                putByte(TAG_INTEGER);
                putSigned(value);
            } else if (object instanceof Boolean value) {
                putByte(value ? TAG_TRUE : TAG_FALSE);
            } else if (object instanceof Long value) {
                putByte(TAG_LONG);
                putSigned(value);
            } else if (object instanceof Double value) {
                putByte(TAG_DOUBLE);
                putLong(Double.doubleToRawLongBits(value));
            } else if (object instanceof Float value) {
                putByte(TAG_FLOAT);
                putSigned(Float.floatToRawIntBits(value));
            } else if (object instanceof Short value) {
                putByte(TAG_SHORT);
                putSigned(value);
            } else if (object instanceof Byte value) {
                putByte(TAG_BYTE);
                putSigned(value);
            } else if (object instanceof Character value) {
                putByte(TAG_CHARACTER);
                putUnsigned(value);
            } else if (object instanceof PrimitiveConstant constant && constant.getJavaKind().isPrimitive() && constant.getJavaKind() != JavaKind.Void) {
                putByte(TAG_PRIMITIVE_CONSTANT);
                putByte(constant.getJavaKind().ordinal());
                putSigned(constant.getRawValue());
            } else if (object instanceof JavaTypeProfile profile) {
                JavaTypeProfile.ProfiledType[] types = profile.getTypes();
                putByte(TAG_TYPE_PROFILE);
                putByte(profile.getNullSeen().ordinal());
                putLong(Double.doubleToRawLongBits(profile.getNotRecordedProbability()));
                putUnsigned(types.length);
                for (JavaTypeProfile.ProfiledType type : types) {
                    putShared(type.getType(), false);
                    putLong(Double.doubleToRawLongBits(type.getProbability()));
                }
            } else if (object instanceof JavaMethodProfile profile) {
                JavaMethodProfile.ProfiledMethod[] methods = profile.getMethods();
                putByte(TAG_METHOD_PROFILE);
                putLong(Double.doubleToRawLongBits(profile.getNotRecordedProbability()));
                putUnsigned(methods.length);
                for (JavaMethodProfile.ProfiledMethod method : methods) {
                    putShared(method.getMethod(), false);
                    putLong(Double.doubleToRawLongBits(method.getProbability()));
                }
            } else if (object instanceof int[] array) {
                putByte(TAG_INT_ARRAY);
                putUnsigned(array.length);
                for (int element : array) {
                    putSigned(element);
                }
            } else if (isSharedArray(object)) {
                Object[] array = (Object[]) object;
                putByte(TAG_SHARED_ARRAY);
                putShared(object.getClass().getComponentType(), false);
                putUnsigned(array.length);
                for (Object element : array) {
                    if (element == null) {
                        putByte(TAG_NULL);
                    } else {
                        putByte(TAG_SHARED);
                        putShared(element, false);
                    }
                }
            } else if (isImmutableValue(object)) {
                putByte(TAG_SHARED);
                putShared(object, true);
            } else if (isSharedIdentity(object)) {
                putByte(TAG_SHARED);
                putShared(object, false);
            } else {
                if (locals == null) {
                    locals = new ArrayList<>();
                }
                putByte(TAG_LOCAL);
                putUnsigned(locals.size());
                locals.add(object);
            }
        }

        /**
         * A position that the public constructors of {@link NodeSourcePosition} can create again.
         * All others keep their identity, which is always correct.
         */
        private boolean isPlainPosition(NodeSourcePosition sourcePosition) {
            for (NodeSourcePosition current = sourcePosition; current != null; current = current.getCaller()) {
                if (current.getClass() != NodeSourcePosition.class || current.getSourceLanguage() != null || (current.isPlaceholder() && current.getCaller() != null)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Writes the position unless it is written already, and before it its callers, so that
         * positions share their callers after reading as they did before writing.
         */
        private int positionIndex(NodeSourcePosition sourcePosition) {
            if (positions == null) {
                positions = new IdentityHashMap<>();
            }
            Integer index = positions.get(sourcePosition);
            if (index != null) {
                return index;
            }
            /* Callers first, without recursion: inlining can make the chains long. */
            ArrayList<NodeSourcePosition> pending = new ArrayList<>();
            for (NodeSourcePosition current = sourcePosition; current != null && !positions.containsKey(current); current = current.getCaller()) {
                pending.add(current);
            }
            for (int i = pending.size() - 1; i >= 0; i--) {
                NodeSourcePosition current = pending.get(i);
                NodeSourcePosition caller = current.getCaller();
                putByte(TAG_DEFINE_POSITION);
                putShared(current.getMethod(), false);
                putSigned(current.getBCI());
                putByte(current.isPlaceholder() ? POSITION_PLACEHOLDER : current.isSubstitution() ? POSITION_SUBSTITUTION : POSITION_PLAIN);
                putUnsigned(caller == null ? 0 : positions.get(caller) + 1);
                positions.put(current, positions.size());
            }
            return positions.get(sourcePosition);
        }
    }

    private final class Reader {
        private final byte[] buffer;
        private final Object[] locals;
        private int position;
        private final ArrayList<NodeSourcePosition> positions = new ArrayList<>();

        private Reader(byte[] buffer, Object[] locals) {
            this.buffer = buffer;
            this.locals = locals;
        }

        private int getByte() {
            return buffer[position++] & 0xFF;
        }

        private long getUnsigned() {
            long result = 0;
            int shift = 0;
            while (true) {
                byte b = buffer[position++];
                result |= (long) (b & 0x7F) << shift;
                if (b >= 0) {
                    return result;
                }
                shift += 7;
            }
        }

        private long getSigned() {
            long value = getUnsigned();
            return (value >>> 1) ^ -(value & 1);
        }

        private long getLong() {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 8) {
                result |= (long) (buffer[position++] & 0xFF) << shift;
            }
            return result;
        }

        private Object getShared() {
            return sharedObject((int) getUnsigned());
        }

        private EncodedGraph read() {
            int flags = getByte();
            int startOffset = (int) getUnsigned();
            byte[] encoding = new byte[(int) getUnsigned()];
            System.arraycopy(buffer, position, encoding, 0, encoding.length);
            position += encoding.length;
            List<ResolvedJavaMethod> inlinedMethods = null;
            if ((flags & FLAG_INLINED_METHODS) != 0) {
                int count = (int) getUnsigned();
                inlinedMethods = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    inlinedMethods.add((ResolvedJavaMethod) getShared());
                }
            }
            Object[] objects = new Object[(int) getUnsigned()];
            for (int i = 0; i < objects.length; i++) {
                objects[i] = readObject();
            }
            AnalysisError.guarantee(position == buffer.length, "The encoded graph was not read to its end in %s", file);
            return new EncodedGraph(encoding, startOffset, objects, GraphEncoder.GLOBAL_NODE_CLASS_MAP, null, inlinedMethods, (flags & FLAG_HAS_UNSAFE_ACCESS) != 0,
                            (flags & FLAG_TRACK_NODE_SOURCE_POSITION) != 0);
        }

        /** Creates the object of a slot of the table. */
        private Object readObject() {
            int tag = getByte();
            while (tag == TAG_DEFINE_POSITION) {
                ResolvedJavaMethod method = (ResolvedJavaMethod) getShared();
                int bci = (int) getSigned();
                int kind = getByte();
                int callerIndex = (int) getUnsigned();
                NodeSourcePosition caller = callerIndex == 0 ? null : positions.get(callerIndex - 1);
                positions.add(switch (kind) {
                    case POSITION_PLACEHOLDER -> NodeSourcePosition.placeholder(method, bci);
                    case POSITION_SUBSTITUTION -> NodeSourcePosition.substitution(caller, method, bci);
                    default -> new NodeSourcePosition(caller, method, bci);
                });
                tag = getByte();
            }
            switch (tag) {
                case TAG_NULL:
                    return null;
                case TAG_SHARED:
                    return getShared();
                case TAG_LOCAL:
                    return locals[(int) getUnsigned()];
                case TAG_POSITION:
                    return positions.get((int) getUnsigned());
                case TAG_INTEGER:
                    return (int) getSigned();
                case TAG_LONG:
                    return getSigned();
                case TAG_TRUE:
                    return Boolean.TRUE;
                case TAG_FALSE:
                    return Boolean.FALSE;
                case TAG_DOUBLE:
                    return Double.longBitsToDouble(getLong());
                case TAG_FLOAT:
                    return Float.intBitsToFloat((int) getSigned());
                case TAG_SHORT:
                    return (short) getSigned();
                case TAG_BYTE:
                    return (byte) getSigned();
                case TAG_CHARACTER:
                    return (char) getUnsigned();
                case TAG_PRIMITIVE_CONSTANT: {
                    JavaKind kind = KINDS[getByte()];
                    return JavaConstant.forPrimitive(kind, getSigned());
                }
                case TAG_TYPE_PROFILE: {
                    TriState nullSeen = TRI_STATES[getByte()];
                    double notRecordedProbability = Double.longBitsToDouble(getLong());
                    JavaTypeProfile.ProfiledType[] types = new JavaTypeProfile.ProfiledType[(int) getUnsigned()];
                    for (int i = 0; i < types.length; i++) {
                        ResolvedJavaType type = (ResolvedJavaType) getShared();
                        types[i] = new JavaTypeProfile.ProfiledType(type, Double.longBitsToDouble(getLong()));
                    }
                    return new JavaTypeProfile(nullSeen, notRecordedProbability, types);
                }
                case TAG_METHOD_PROFILE: {
                    double notRecordedProbability = Double.longBitsToDouble(getLong());
                    JavaMethodProfile.ProfiledMethod[] methods = new JavaMethodProfile.ProfiledMethod[(int) getUnsigned()];
                    for (int i = 0; i < methods.length; i++) {
                        ResolvedJavaMethod method = (ResolvedJavaMethod) getShared();
                        methods[i] = new JavaMethodProfile.ProfiledMethod(method, Double.longBitsToDouble(getLong()));
                    }
                    return new JavaMethodProfile(notRecordedProbability, methods);
                }
                case TAG_INT_ARRAY: {
                    int[] array = new int[(int) getUnsigned()];
                    for (int i = 0; i < array.length; i++) {
                        array[i] = (int) getSigned();
                    }
                    return array;
                }
                case TAG_SHARED_ARRAY: {
                    Class<?> componentType = (Class<?>) getShared();
                    Object[] array = (Object[]) Array.newInstance(componentType, (int) getUnsigned());
                    for (int i = 0; i < array.length; i++) {
                        array[i] = getByte() == TAG_NULL ? null : getShared();
                    }
                    return array;
                }
                default:
                    throw AnalysisError.shouldNotReachHere("Unknown tag " + tag + " in " + file);
            }
        }
    }
}
