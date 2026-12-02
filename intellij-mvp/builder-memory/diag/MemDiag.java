package diag;

import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.hosted.Feature;

import jdk.internal.misc.Unsafe;

/**
 * Attributes the live objects of the image builder to their owners, at four points of the build. Everything is read
 * with Unsafe and found by field name, so the builder needs no exports besides the one for Unsafe itself.
 *
 * An object belongs to the first label whose walk reaches it. Walks stop at the elements of the universes, which are
 * roots of their own, one label for each of their fields.
 */
public final class MemDiag implements Feature {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final String OUT = System.getProperty("memdiag.out", ".");
    private static final String HOOKS = System.getProperty("memdiag.hooks", "afterAnalysis,beforeCompilation,afterCompilation,beforeImageWrite");

    // ---------------------------------------------------------------- class layout

    private static final class Info {
        final Class<?> type;
        long[] refOffsets;
        long size;
        boolean array;
        boolean refArray;
        long base;
        long scale;
        /** 0: enter; 1: image heap constant, entered only by the walks of the image heap; 2: element of a universe or a singleton of the builder, never entered. */
        int stop;
        /** A JVMCI constant for an object of the builder: the object is walked later, under its own label. */
        boolean hostedConstant;

        Info(Class<?> type) {
            this.type = type;
        }
    }

    private static final ClassValue<Info> INFO = new ClassValue<>() {
        @Override
        protected Info computeValue(Class<?> type) {
            Info info = new Info(type);
            if (type.isArray()) {
                info.array = true;
                info.refArray = !type.getComponentType().isPrimitive();
                info.base = U.arrayBaseOffset(type);
                info.scale = U.arrayIndexScale(type);
                return info;
            }
            List<Long> refs = new ArrayList<>();
            long end = 8;
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                Field[] fields;
                try {
                    fields = c.getDeclaredFields();
                } catch (Throwable t) {
                    continue;
                }
                for (Field f : fields) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    long offset;
                    try {
                        offset = U.objectFieldOffset(f);
                    } catch (Throwable t) {
                        continue;
                    }
                    Class<?> ft = f.getType();
                    int width = !ft.isPrimitive() ? 4 : (ft == long.class || ft == double.class) ? 8 : (ft == int.class || ft == float.class) ? 4 : (ft == short.class || ft == char.class) ? 2 : 1;
                    end = Math.max(end, offset + width);
                    if (!ft.isPrimitive() && !(c == java.lang.ref.Reference.class)) {
                        refs.add(offset);
                    }
                }
            }
            info.size = (end + 7) & ~7L;
            info.refOffsets = refs.stream().mapToLong(Long::longValue).toArray();
            info.stop = stopKind(type);
            info.hostedConstant = type.getName().endsWith("HotSpotObjectConstantImpl");
            return info;
        }
    };

    private static final String[] STOP_META = {
                    "java.lang.Class", "java.lang.ClassLoader", "java.lang.Module", "java.lang.ModuleLayer", "java.lang.Thread", "java.lang.ThreadGroup",
                    "com.oracle.graal.pointsto.meta.AnalysisType", "com.oracle.graal.pointsto.meta.AnalysisMethod", "com.oracle.graal.pointsto.meta.AnalysisField",
                    "com.oracle.graal.pointsto.meta.AnalysisUniverse", "com.oracle.graal.pointsto.AbstractAnalysisEngine", "com.oracle.graal.pointsto.api.HostVM",
                    "com.oracle.svm.hosted.meta.HostedType", "com.oracle.svm.hosted.meta.HostedMethod", "com.oracle.svm.hosted.meta.HostedField",
                    "com.oracle.svm.hosted.meta.HostedUniverse", "com.oracle.svm.hosted.ImageClassLoader", "com.oracle.svm.hosted.FeatureHandler",
                    "com.oracle.graal.pointsto.heap.ImageHeapScanner", "com.oracle.graal.pointsto.heap.ImageHeap",
                    "com.oracle.svm.hosted.image.NativeImageHeap", "com.oracle.svm.hosted.image.NativeImageCodeCache", "com.oracle.svm.hosted.code.CompileQueue",
                    "com.oracle.svm.shared.singletons.ImageSingletonsSupportImpl$HostedManagement",
                    "jdk.graal.compiler.debug.DebugContext", "jdk.graal.compiler.options.OptionValues", "diag.MemDiag",
                    "com.oracle.svm.guest.staging.feature.FeatureHandlerBase",
    };
    private static final String STOP_IMAGE_HEAP = "com.oracle.graal.pointsto.heap.ImageHeapConstant";

    private static int stopKind(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            String name = c.getName();
            if (name.equals(STOP_IMAGE_HEAP)) {
                return 1;
            }
            for (String stop : STOP_META) {
                if (name.equals(stop)) {
                    return 2;
                }
            }
            for (Class<?> i : c.getInterfaces()) {
                if (i.getName().equals("com.oracle.graal.pointsto.api.HostVM") || i.getName().equals("com.oracle.graal.pointsto.BigBang")) {
                    return 2;
                }
            }
        }
        return 0;
    }

    // ---------------------------------------------------------------- visited set

    private Object[] table;
    private int tableMask;
    private long visitedCount;

    private boolean visit(Object o) {
        int index = (System.identityHashCode(o) * 0x9E3779B1) >>> 4 & tableMask;
        while (true) {
            Object existing = table[index];
            if (existing == null) {
                table[index] = o;
                visitedCount++;
                return true;
            }
            if (existing == o) {
                return false;
            }
            index = (index + 1) & tableMask;
        }
    }

    // ---------------------------------------------------------------- accounting

    private final Map<String, Integer> labelIds = new HashMap<>();
    private final List<String> labels = new ArrayList<>();
    private long[] labelBytes = new long[1024];
    private long[] labelCount = new long[1024];
    private final List<IdentityHashMap<Class<?>, long[]>> labelClasses = new ArrayList<>();

    private int label(String name) {
        Integer id = labelIds.get(name);
        if (id == null) {
            id = labels.size();
            labelIds.put(name, id);
            labels.add(name);
            labelClasses.add(new IdentityHashMap<>());
            if (id >= labelBytes.length) {
                labelBytes = java.util.Arrays.copyOf(labelBytes, id * 2);
                labelCount = java.util.Arrays.copyOf(labelCount, id * 2);
            }
        }
        return id;
    }

    private Object[] stack = new Object[1 << 16];
    private int top;

    private void push(Object o) {
        if (top == stack.length) {
            stack = java.util.Arrays.copyOf(stack, top * 2);
        }
        stack[top++] = o;
    }

    private void account(int label, Class<?> type, long size) {
        labelBytes[label] += size;
        labelCount[label]++;
        long[] entry = labelClasses.get(label).get(type);
        if (entry == null) {
            entry = new long[2];
            labelClasses.get(label).put(type, entry);
        }
        entry[0]++;
        entry[1] += size;
    }

    /** Walks everything reachable from start that no earlier walk reached. maxStop: the stop kinds up to which objects are entered. */
    private void walk(int label, Object start, int enterUpTo) {
        if (start == null) {
            return;
        }
        push(start);
        while (top > 0) {
            Object o = stack[--top];
            stack[top] = null;
            Class<?> type = o.getClass();
            Info info = INFO.get(type);
            if (info.stop > enterUpTo) {
                continue;
            }
            if (!visit(o)) {
                continue;
            }
            if (info.array) {
                int length = java.lang.reflect.Array.getLength(o);
                account(label, type, (info.base + info.scale * length + 7) & ~7L);
                if (info.refArray) {
                    Object[] array = (Object[]) o;
                    for (Object element : array) {
                        if (element != null) {
                            push(element);
                        }
                    }
                }
            } else if (info.hostedConstant) {
                account(label, type, info.size);
                for (long offset : info.refOffsets) {
                    Object value = U.getReference(o, offset);
                    if (value != null) {
                        hostedObjects.add(value);
                    }
                }
            } else {
                account(label, type, info.size);
                for (long offset : info.refOffsets) {
                    Object value = U.getReference(o, offset);
                    if (value != null) {
                        push(value);
                    }
                }
            }
        }
    }

    private final ArrayList<Object> hostedObjects = new ArrayList<>();

    /** Last: what only the objects of the future image heap keep alive, which no redesign of the builder removes. */
    private void hostedObjects() {
        int label = label("HostedObjects.ofImageHeap");
        for (int i = 0; i < hostedObjects.size(); i++) {
            walk(label, hostedObjects.get(i), 0);
        }
        hostedObjects.clear();
        hostedObjects.trimToSize();
    }

    /** The root itself, then one label for each of its reference fields, in the order of the given names first. */
    private void walkFields(String prefix, Object root, int enterUpTo, String... first) {
        if (root == null) {
            return;
        }
        if (visit(root)) {
            Info info = INFO.get(root.getClass());
            account(label(prefix + ".(self)"), root.getClass(), info.array ? 16 : info.size);
        }
        for (String name : first) {
            walk(label(prefix + "." + name), field(root, name), enterUpTo);
        }
        for (Class<?> c = root.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : declaredFields(c)) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive() || c == java.lang.ref.Reference.class) {
                    continue;
                }
                Object value;
                try {
                    value = U.getReference(root, U.objectFieldOffset(f));
                } catch (Throwable t) {
                    continue;
                }
                walk(label(prefix + "." + f.getName()), value, enterUpTo);
            }
        }
    }

    private static final ClassValue<Field[]> FIELDS = new ClassValue<>() {
        @Override
        protected Field[] computeValue(Class<?> type) {
            try {
                return type.getDeclaredFields();
            } catch (Throwable t) {
                return new Field[0];
            }
        }
    };

    private static Field[] declaredFields(Class<?> c) {
        return FIELDS.get(c);
    }

    static Object field(Object o, String name) {
        if (o == null) {
            return null;
        }
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : declaredFields(c)) {
                if (f.getName().equals(name) && !Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) {
                    return U.getReference(o, U.objectFieldOffset(f));
                }
            }
        }
        return null;
    }

    private static String simple(Object o) {
        /* The class that declares the fields of interest is not always the class of the object. */
        Class<?> c = o.getClass();
        String name = c.getName();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    // ---------------------------------------------------------------- hooks

    private void begin() {
        System.gc();
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        /* About 60 bytes for an object on average, and a table that is at most half full. */
        long expected = Math.max(1 << 20, used / 40);
        int size = Integer.highestOneBit((int) Math.min(1 << 29, expected * 2 - 1)) << 1;
        if (size <= 0) {
            size = 1 << 30;
        }
        table = new Object[size];
        tableMask = size - 1;
        visitedCount = 0;
        labelIds.clear();
        labels.clear();
        labelClasses.clear();
        java.util.Arrays.fill(labelBytes, 0);
        java.util.Arrays.fill(labelCount, 0);
        usedAtBegin = used;
    }

    private long usedAtBegin;

    private void end(String hook) {
        table = null;
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingLong((Integer i) -> -labelBytes[i]));
        long total = 0;
        for (int i = 0; i < labels.size(); i++) {
            total += labelBytes[i];
        }
        Path file = Path.of(OUT, "memdiag-" + hook + ".txt");
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(file))) {
            out.printf("hook %s: heap used after gc %d MB, attributed %d MB in %d objects, not attributed %d MB%n%n", hook, usedAtBegin >> 20, total >> 20, visitedCount,
                            (usedAtBegin - total) >> 20);
            /* Groups: the text before the first dot. */
            Map<String, long[]> groups = new HashMap<>();
            for (int i = 0; i < labels.size(); i++) {
                String name = labels.get(i);
                String group = name.startsWith("singleton:") ? "singletons" : name.startsWith("feature:") ? "features" : name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
                long[] g = groups.computeIfAbsent(group, k -> new long[2]);
                g[0] += labelBytes[i];
                g[1] += labelCount[i];
            }
            out.println("== groups");
            groups.entrySet().stream().sorted(Comparator.comparingLong((Map.Entry<String, long[]> e) -> -e.getValue()[0]))
                            .forEach(e -> out.printf("%9.1f MB %11d  %s%n", e.getValue()[0] / 1048576.0, e.getValue()[1], e.getKey()));
            out.println();
            out.println("== labels");
            for (int i : order) {
                if (labelBytes[i] < (1 << 20)) {
                    continue;
                }
                out.printf("%9.1f MB %11d  %s%n", labelBytes[i] / 1048576.0, labelCount[i], labels.get(i));
            }
            out.println();
            out.println("== classes of the largest labels");
            int shown = 0;
            for (int i : order) {
                if (shown++ >= 45 || labelBytes[i] < (4 << 20)) {
                    break;
                }
                out.printf("%n-- %s: %.1f MB%n", labels.get(i), labelBytes[i] / 1048576.0);
                labelClasses.get(i).entrySet().stream().sorted(Comparator.comparingLong((Map.Entry<Class<?>, long[]> e) -> -e.getValue()[1])).limit(14)
                                .forEach(e -> out.printf("   %9.1f MB %10d  %s%n", e.getValue()[1] / 1048576.0, e.getValue()[0], e.getKey().getName()));
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        /* All attributed objects by class, to compare with a histogram of the whole heap. */
        Map<Class<?>, long[]> all = new IdentityHashMap<>();
        for (IdentityHashMap<Class<?>, long[]> classes : labelClasses) {
            for (Map.Entry<Class<?>, long[]> e : classes.entrySet()) {
                long[] sum = all.computeIfAbsent(e.getKey(), k -> new long[2]);
                sum[0] += e.getValue()[0];
                sum[1] += e.getValue()[1];
            }
        }
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(Path.of(OUT, "memdiag-" + hook + "-classes.txt")))) {
            all.entrySet().stream().sorted(Comparator.comparingLong((Map.Entry<Class<?>, long[]> e) -> -e.getValue()[1]))
                            .forEach(e -> out.printf("%d\t%d\t%s%n", e.getValue()[0], e.getValue()[1], e.getKey().getName()));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        labelClasses.clear();
        System.gc();
        System.out.println("[memdiag] wrote " + file);
    }

    private boolean enabled(String hook) {
        return HOOKS.contains(hook);
    }

    private void analysisRoots(Object bb, boolean flowsAlive) {
        Object universe = field(bb, "universe");
        Collection<?> methods = ((Map<?, ?>) field(universe, "methods")).values();
        Collection<?> fields = ((Map<?, ?>) field(universe, "fields")).values();
        Collection<?> types = ((Map<?, ?>) field(universe, "types")).values();
        /* Graphs first: what they share with the type flows (positions) then counts as theirs. */
        int analyzed = label("AMethod.analyzedGraph");
        int parsed = label("AMethod.parsedGraphCacheState");
        for (Object m : methods) {
            walk(analyzed, field(m, "analyzedGraph"), 0);
        }
        for (Object m : methods) {
            walk(parsed, field(m, "parsedGraphCacheState"), 0);
        }
        if (flowsAlive) {
            int flows = label("TypeFlows.ofMethods");
            for (Object m : methods) {
                walk(flows, field(m, "typeFlow"), 0);
            }
        }
        for (Object t : types) {
            if (INFO.get(t.getClass()).stop == 2) {
                walkFields("AType", t, 0);
            }
        }
        for (Object f : fields) {
            walkFields("AField", f, 0);
        }
        for (Object m : methods) {
            walkFields("AMethod", m, 0);
        }
        walkFields("AnalysisUniverse", universe, 0);
        walkFields("BigBang", bb, 0);
        walkFields("HostVM", field(universe, "hostVM"), 0);
    }

    /** After the singletons of the builder, so that what the image heap shares with them is theirs. */
    private void imageHeapRoots(Object bb) {
        Object scanner = field(field(bb, "universe"), "heapScanner");
        walkFields("ImageHeap", field(scanner, "imageHeap"), 1);
        walkFields("ImageHeapScanner", scanner, 1);
    }

    private void singletons() {
        try {
            Class<?> management = Class.forName("com.oracle.svm.shared.singletons.ImageSingletonsSupportImpl$HostedManagement", false, MemDiag.class.getClassLoader());
            Object current = null;
            for (Field f : management.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == management) {
                    current = U.getReference(U.staticFieldBase(f), U.staticFieldOffset(f));
                }
            }
            Map<?, ?> config = (Map<?, ?>) field(current, "configObjects");
            for (Map.Entry<?, ?> e : config.entrySet()) {
                String key = ((Class<?>) e.getKey()).getName();
                Object singleton = field(e.getValue(), "singleton");
                if (singleton != null && INFO.get(singleton.getClass()).stop == 0) {
                    walk(label("singleton:" + key), singleton, 0);
                } else if (singleton != null) {
                    walkFields("singleton:" + key, singleton, 0);
                }
            }
        } catch (Throwable t) {
            System.out.println("[memdiag] singletons: " + t);
        }
    }

    private void builderRoots(Object access) {
        Object handler = field(access, "featureHandler");
        Object instances = field(handler, "featureInstances");
        if (instances instanceof Collection<?> features) {
            for (Object feature : features) {
                if (feature != this) {
                    walk(label("feature:" + feature.getClass().getName()), feature, 0);
                }
            }
        } else {
            System.out.println("[memdiag] no feature instances found");
        }
        walkFields("ImageClassLoader", field(access, "imageClassLoader"), 0);
    }

    private void hostedRoots(Object hUniverse) {
        if (hUniverse == null) {
            return;
        }
        for (Object m : ((Map<?, ?>) field(hUniverse, "methods")).values()) {
            walkFields("HMethod", m, 0);
        }
        for (Object t : ((Map<?, ?>) field(hUniverse, "types")).values()) {
            walkFields("HType", t, 0);
        }
        for (Object f : ((Map<?, ?>) field(hUniverse, "fields")).values()) {
            walkFields("HField", f, 0);
        }
        walkFields("HostedUniverse", hUniverse, 0);
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        if (!enabled("afterAnalysis")) {
            return;
        }
        begin();
        Object bb = field(access, "bb");
        if (bb == null) {
            throw new IllegalStateException("memdiag: no bb in " + access.getClass());
        }
        analysisRoots(bb, true);
        singletons();
        builderRoots(access);
        imageHeapRoots(bb);
        hostedObjects();
        end("afterAnalysis");
    }

    private void hosted(String hook, Object access) {
        if (!enabled(hook)) {
            return;
        }
        begin();
        Object aUniverse = field(access, "aUniverse");
        Object bb = field(aUniverse, "bb");
        Object hUniverse = field(access, "hUniverse");
        if (bb == null || hUniverse == null) {
            throw new IllegalStateException("memdiag: universes not found in " + access.getClass() + ": " + aUniverse + ", " + hUniverse);
        }
        Object image = field(access, "image");
        Object codeCache = field(access, "codeCache");
        if (codeCache == null) {
            codeCache = field(image, "codeCache");
        }
        Object heap = field(access, "heap");
        if (heap == null) {
            heap = field(image, "heap");
        }
        Object compilations = field(access, "compilations");
        if (compilations instanceof Map<?, ?> map) {
            int results = label("CompileTask.result");
            int tasks = label("CompileTask.(rest)");
            for (Object task : map.values()) {
                walk(results, field(task, "result"), 0);
            }
            for (Object task : map.values()) {
                walk(tasks, task, 0);
            }
        }
        walkFields("CodeCache", codeCache, 0);
        analysisRoots(bb, false);
        hostedRoots(hUniverse);
        singletons();
        builderRoots(access);
        walkFields("NativeImageHeap", heap, 1);
        walkFields("Image", image, 1);
        imageHeapRoots(bb);
        hostedObjects();
        end(hook);
    }

    @Override
    public void beforeCompilation(BeforeCompilationAccess access) {
        hosted("beforeCompilation", access);
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        hosted("afterCompilation", access);
    }

    @Override
    public void beforeImageWrite(BeforeImageWriteAccess access) {
        hosted("beforeImageWrite", access);
    }
}
