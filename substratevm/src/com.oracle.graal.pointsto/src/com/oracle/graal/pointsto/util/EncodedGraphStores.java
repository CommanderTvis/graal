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

import java.nio.file.Path;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.graal.pointsto.api.HostVM;

import jdk.graal.compiler.nodes.EncodedGraph;
import jdk.graal.compiler.options.Option;
import jdk.graal.compiler.options.OptionKey;

/**
 * The {@linkplain EncodedGraphStore stores} for the three kinds of graphs that an image build keeps
 * for every method, each for the build phase that needs it:
 * <ul>
 * <li>the graph that bytecode parsing produces, which the static analysis reads when it creates
 * the type flows of the method and whenever it tries to inline the method,</li>
 * <li>the graph that the static analysis hands on, which is read to apply the analysis results
 * and then to create the graph that is compiled,</li>
 * <li>the graph that is compiled, which is read to compile the method and to inline it.</li>
 * </ul>
 * Without {@link Options#SpillEncodedGraphs} there are no stores and all graphs stay in the Java
 * heap.
 */
@Platforms(Platform.HOSTED_ONLY.class)
public final class EncodedGraphStores {

    public static class Options {
        @Option(help = "Keep the encoded graphs of methods in temporary files instead of in the Java heap of the image builder, and read them when they are needed. " +
                        "The image builder then needs less memory, and some more time.")//
        public static final OptionKey<Boolean> SpillEncodedGraphs = new OptionKey<>(true);

        @Option(help = "With SpillEncodedGraphs, the size in bytes below which an encoded graph that can be inlined stays in the Java heap. Small graphs are read often, because they are inlined.")//
        public static final OptionKey<Integer> SpillEncodedGraphsMinSize = new OptionKey<>(256);

        @Option(help = "With SpillEncodedGraphs, print how many graphs were written and read, and which of their objects stayed in the Java heap.")//
        public static final OptionKey<Boolean> PrintSpillEncodedGraphsStatistics = new OptionKey<>(false);
    }

    private final HostVM hostVM;
    private final boolean enabled;
    private final int minimumSize;
    private final boolean statistics;

    private volatile EncodedGraphStore parsed;
    private volatile EncodedGraphStore analyzed;
    private volatile EncodedGraphStore compilation;
    private boolean parsedDone;
    private boolean analyzedDone;
    private boolean compilationDone;

    public EncodedGraphStores(HostVM hostVM) {
        this.hostVM = hostVM;
        this.enabled = Options.SpillEncodedGraphs.getValue(hostVM.options());
        this.minimumSize = Options.SpillEncodedGraphsMinSize.getValue(hostVM.options());
        this.statistics = Options.PrintSpillEncodedGraphsStatistics.getValue(hostVM.options());
    }

    /**
     * @param readOften whether the graphs are read whenever their method is inlined. Then small
     *            graphs stay in the Java heap, and a graph that was read stays reachable for as
     *            long as the garbage collector has no need for its memory.
     */
    private EncodedGraphStore create(String name, boolean readOften) {
        Path directory = hostVM.getEncodedGraphStoreDirectory();
        return EncodedGraphStore.create(directory, name, readOften, readOften ? minimumSize : 0, statistics);
    }

    /**
     * Stores the graph that bytecode parsing produced. Such a graph is read repeatedly while the
     * analysis runs, so it also stays reachable for as long as the garbage collector has no need
     * for its memory.
     *
     * @return the graph or its handle, for {@link EncodedGraphStore#resolve}
     */
    public Object putParsed(EncodedGraph graph) {
        if (!enabled || graph == null) {
            return graph;
        }
        EncodedGraphStore store = parsed;
        if (store == null) {
            synchronized (this) {
                if (parsedDone) {
                    return graph;
                }
                if (parsed == null) {
                    parsed = create("parsed", true);
                }
                store = parsed;
            }
        }
        return store.put(graph);
    }

    /**
     * Stores the graph that the static analysis hands on to the compilation. It is read only once
     * or twice, so it is not kept reachable.
     */
    public Object putAnalyzed(EncodedGraph graph) {
        if (!enabled || graph == null) {
            return graph;
        }
        EncodedGraphStore store = analyzed;
        if (store == null) {
            synchronized (this) {
                if (analyzedDone) {
                    return graph;
                }
                if (analyzed == null) {
                    analyzed = create("analyzed", false);
                }
                store = analyzed;
            }
        }
        return store.put(graph);
    }

    /** Stores a graph that is compiled, and that is read whenever the method is inlined. */
    public Object putCompilation(EncodedGraph graph) {
        if (!enabled || graph == null) {
            return graph;
        }
        EncodedGraphStore store = compilation;
        if (store == null) {
            synchronized (this) {
                if (compilationDone) {
                    return graph;
                }
                if (compilation == null) {
                    compilation = create("compilation", true);
                }
                store = compilation;
            }
        }
        return store.put(graph);
    }

    /**
     * The static analysis is finished. The graphs that bytecode parsing produced are not written
     * anymore, but graphs that something still refers to remain readable.
     */
    public synchronized void analysisFinished() {
        parsedDone = true;
        if (parsed != null) {
            parsed.seal();
        }
    }

    /**
     * All graphs of the static analysis were turned into graphs for the compilation or were
     * dropped, so nothing reads a graph of the analysis anymore.
     */
    public synchronized void analyzedGraphsReleased() {
        analysisFinished();
        analyzedDone = true;
        if (analyzed != null) {
            analyzed.close();
            analyzed = null;
        }
        if (parsed != null) {
            parsed.close();
            parsed = null;
        }
    }

    /** All methods are compiled, and nothing reads the graph of a method anymore. */
    public synchronized void compilationGraphsReleased() {
        compilationDone = true;
        if (compilation != null) {
            compilation.close();
            compilation = null;
        }
    }
}
