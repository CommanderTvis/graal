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

import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.constant.ConstantDescs.INIT_NAME;
import static java.lang.constant.ConstantDescs.MTD_void;

import java.io.File;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeSystemProperties;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Tests the methods of image classes that the image has no code for. Classes that are defined at run
 * time call them, and the interpreter runs their bodies from the class files of the class path, and
 * Ristretto compiles them when they get hot. The helper classes below are in the image, but nothing in
 * the image calls the methods that the tests use.
 */
@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:+RuntimeClassLoading",
                "-H:+GraalJITCompileAtRuntime",
                /* Lambdas and string concatenation in the bodies need the JDK methods that they link to. */
                "-H:Preserve=module=java.base",
                "--features=com.oracle.svm.test.junit.nativeimage.ClassFileMethodBodiesTest$TestFeature"
})
public class ClassFileMethodBodiesTest {

    /** Gives the run the class path of the image, where the class files of the helpers are. */
    public static class TestFeature implements Feature {
        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            String classPath = access.getApplicationClassPath().stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
            RuntimeSystemProperties.register("java.class.path", classPath);
        }
    }

    /** Methods that only run-time defined classes call. */
    public static final class Bodies {
        private static int calls;
        private int count;

        private static int mix(int x) {
            return x * 31 + (x >>> 7);
        }

        public static int spin(int n) {
            int acc = 17;
            for (int i = 0; i < n; i++) {
                acc = mix(acc + i);
            }
            return acc;
        }

        public static String guarded() {
            StringBuilder log = new StringBuilder();
            try {
                Integer.parseInt("x");
                log.append("parsed");
            } catch (NumberFormatException e) {
                log.append("caught");
            } finally {
                log.append(" finally");
            }
            return log.toString();
        }

        public static String where() {
            try {
                throw new IllegalStateException();
            } catch (IllegalStateException e) {
                StackTraceElement top = e.getStackTrace()[0];
                return top.getMethodName() + " " + (top.getLineNumber() > 0);
            }
        }

        public static String indy() {
            String prefix = "p";
            Supplier<String> lambda = () -> prefix + "l";
            java.util.function.Function<String, String> reference = String::toUpperCase;
            return lambda.get() + reference.apply("r") + prefix + 1;
        }

        public static String enumSwitch() {
            StringBuilder result = new StringBuilder();
            for (Thread.State state : new Thread.State[]{Thread.State.NEW, Thread.State.BLOCKED}) {
                switch (state) {
                    case NEW:
                        result.append("new ");
                        break;
                    case BLOCKED:
                        result.append("blocked");
                        break;
                    default:
                        result.append("other");
                }
            }
            return result.toString();
        }

        public static String counted() throws Exception {
            Bodies bodies = new Bodies();
            Thread[] threads = new Thread[4];
            for (int t = 0; t < threads.length; t++) {
                threads[t] = new Thread(() -> {
                    for (int i = 0; i < 20_000; i++) {
                        bodies.inc();
                        incCalls();
                    }
                });
                threads[t].start();
            }
            for (Thread thread : threads) {
                thread.join();
            }
            return bodies.count + " " + calls;
        }

        private synchronized void inc() {
            count++;
        }

        private static synchronized void incCalls() {
            calls++;
        }

        public static String nested() {
            return new Nested().peek(new Bodies());
        }

        static final class Nested {
            String peek(Bodies bodies) {
                bodies.count = 5;
                return "nest " + bodies.count + " " + mix(0);
            }
        }

        public static String interfaceMethods() {
            return Util.twice("u") + new Util() {
            }.greet();
        }

        public static String lazy() {
            return Lazy.VALUE;
        }
    }

    /** Interface methods that nothing in the image calls. */
    public interface Util {
        static String twice(String value) {
            return helper(value) + helper(value);
        }

        private static String helper(String value) {
            return "<" + value + ">";
        }

        default String greet() {
            return " " + secret();
        }

        private String secret() {
            return "util";
        }
    }

    /** The image names the class, but only loaded code initializes it. */
    public static final class Lazy {
        static final String VALUE;

        static {
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < 3; i++) {
                builder.append(i);
            }
            VALUE = builder.toString();
        }
    }

    public abstract static class Shape {
        public abstract String area();

        public String kind() {
            return "shape";
        }
    }

    public static final class Square extends Shape {
        @Override
        public String area() {
            return "square";
        }
    }

    /** The image never creates one: only loaded code does. */
    public static final class Circle extends Shape {
        @Override
        public String area() {
            return "circle";
        }

        @Override
        public String kind() {
            return "round";
        }
    }

    /** Compiled image code that dispatches through the dispatch table of its argument. */
    public static final class Shapes {
        public static String describe(Shape shape) {
            return shape.area() + "/" + shape.kind();
        }
    }

    /** Like a topic of a message bus: the image calls it on the proxy that the bus returns. */
    public interface Listener {
        String changed(String value);
    }

    private static final ClassDesc CD_BODIES = ClassDesc.of(Bodies.class.getName());

    private static final Class<?>[] IMAGE_TYPES = {Bodies.class, Bodies.Nested.class, Util.class, Lazy.class, Circle.class, Shapes.class};

    private static int generated;

    /** Defines classes from bytes, like a plugin class loader. */
    private static final class GeneratingLoader extends ClassLoader {
        GeneratingLoader() {
            super(ClassFileMethodBodiesTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    /** Generates a supplier whose body calls a static, argument-less method of {@code owner}. */
    @SuppressWarnings("unchecked")
    private static Supplier<Object> supplierCalling(ClassDesc owner, String method, ClassDesc returnType) throws ReflectiveOperationException {
        String name = "com.oracle.svm.test.generated.BodiesCaller" + generated++;
        ClassDesc self = ClassDesc.of(name);
        byte[] bytes = ClassFile.of().build(self, classBuilder -> classBuilder
                        .withFlags(ACC_PUBLIC)
                        .withInterfaceSymbols(ClassDesc.of(Supplier.class.getName()))
                        .withMethodBody(INIT_NAME, MTD_void, ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .invokespecial(CD_Object, INIT_NAME, MTD_void)
                                        .return_())
                        .withMethodBody("get", MethodTypeDesc.of(CD_Object), ACC_PUBLIC, code -> code
                                        .invokestatic(owner, method, MethodTypeDesc.of(returnType), owner.equals(ClassDesc.of(Util.class.getName())))
                                        .areturn()));
        Class<?> generatedClass = new GeneratingLoader().define(name, bytes);
        return (Supplier<Object>) generatedClass.getDeclaredConstructor().newInstance();
    }

    @Test
    public void testHotLoopIsCompiled() throws ReflectiveOperationException {
        String name = "com.oracle.svm.test.generated.SpinCaller";
        ClassDesc self = ClassDesc.of(name);
        byte[] bytes = ClassFile.of().build(self, classBuilder -> classBuilder
                        .withFlags(ACC_PUBLIC)
                        .withInterfaceSymbols(ClassDesc.of(IntUnaryOperator.class.getName()))
                        .withMethodBody(INIT_NAME, MTD_void, ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .invokespecial(CD_Object, INIT_NAME, MTD_void)
                                        .return_())
                        .withMethodBody("applyAsInt", MethodTypeDesc.of(CD_int, CD_int), ACC_PUBLIC, code -> code
                                        .iload(1)
                                        .invokestatic(CD_BODIES, "spin", MethodTypeDesc.of(CD_int, CD_int))
                                        .ireturn()));
        IntUnaryOperator spin = (IntUnaryOperator) new GeneratingLoader().define(name, bytes).getDeclaredConstructor().newInstance();
        Assert.assertEquals(expectedSpin(1000), spin.applyAsInt(1000));

        long first = Long.MAX_VALUE;
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 200; round++) {
            long start = System.nanoTime();
            int result = spin.applyAsInt(100_000);
            long elapsed = System.nanoTime() - start;
            Assert.assertEquals(expectedSpin(100_000), result);
            if (round == 0) {
                first = elapsed;
            }
            best = Math.min(best, elapsed);
        }
        /* The interpreter is more than an order of magnitude slower than compiled code. */
        Assert.assertTrue("best round " + best + " ns, first round " + first + " ns", best * 4 < first);
    }

    private static int expectedSpin(int n) {
        int acc = 17;
        for (int i = 0; i < n; i++) {
            acc = acc + i;
            acc = acc * 31 + (acc >>> 7);
        }
        return acc;
    }

    @Test
    public void testExceptionHandlersAndStackTraces() throws ReflectiveOperationException {
        Assert.assertEquals("caught finally", supplierCalling(CD_BODIES, "guarded", CD_String).get());
        Assert.assertEquals("where true", supplierCalling(CD_BODIES, "where", CD_String).get());
    }

    @Test
    public void testInvokeDynamicInBody() throws ReflectiveOperationException {
        Assert.assertEquals("plRp1", supplierCalling(CD_BODIES, "indy", CD_String).get());
    }

    @Test
    public void testEnumSwitch() throws ReflectiveOperationException {
        Assert.assertEquals("new blocked", supplierCalling(CD_BODIES, "enumSwitch", CD_String).get());
    }

    @Test
    public void testSynchronizedMethods() throws ReflectiveOperationException {
        Assert.assertEquals("80000 80000", supplierCalling(CD_BODIES, "counted", CD_String).get());
    }

    @Test
    public void testNestmates() throws ReflectiveOperationException {
        Assert.assertEquals("nest 5 0", supplierCalling(CD_BODIES, "nested", CD_String).get());
    }

    @Test
    public void testInterfaceStaticPrivateAndDefaultMethods() throws ReflectiveOperationException {
        Assert.assertEquals("<u><u> util", supplierCalling(CD_BODIES, "interfaceMethods", CD_String).get());
    }

    @Test
    public void testClassInitializer() throws ReflectiveOperationException {
        Assert.assertEquals("012", supplierCalling(CD_BODIES, "lazy", CD_String).get());
    }

    @Test
    public void testConcurrentLoading() throws Exception {
        List<Supplier<Object>> suppliers = new ArrayList<>();
        for (String method : new String[]{"guarded", "indy", "enumSwitch", "nested", "interfaceMethods"}) {
            suppliers.add(supplierCalling(CD_BODIES, method, CD_String));
        }
        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    barrier.await();
                    for (Supplier<Object> supplier : suppliers) {
                        Assert.assertNotNull(supplier.get());
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            });
            workers.add(worker);
            worker.start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    /**
     * Compiled image code calls methods of a class whose objects only loaded code creates, through
     * the dispatch table of that class.
     */
    @Test
    public void testCompiledCodeCallsObjectThatOnlyLoadedCodeCreates() throws ReflectiveOperationException {
        Assert.assertEquals("square/shape", Shapes.describe(new Square()));
        String name = "com.oracle.svm.test.generated.CircleCreator";
        ClassDesc self = ClassDesc.of(name);
        ClassDesc circle = ClassDesc.of(Circle.class.getName());
        ClassDesc shape = ClassDesc.of(Shape.class.getName());
        ClassDesc shapes = ClassDesc.of(Shapes.class.getName());
        byte[] bytes = ClassFile.of().build(self, classBuilder -> classBuilder
                        .withFlags(ACC_PUBLIC)
                        .withInterfaceSymbols(ClassDesc.of(Supplier.class.getName()))
                        .withMethodBody(INIT_NAME, MTD_void, ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .invokespecial(CD_Object, INIT_NAME, MTD_void)
                                        .return_())
                        .withMethodBody("get", MethodTypeDesc.of(CD_Object), ACC_PUBLIC, code -> code
                                        .new_(circle)
                                        .dup()
                                        .invokespecial(circle, INIT_NAME, MethodTypeDesc.of(CD_void))
                                        .invokestatic(shapes, "describe", MethodTypeDesc.of(CD_String, shape))
                                        .areturn()));
        @SuppressWarnings("unchecked")
        Supplier<Object> supplier = (Supplier<Object>) new GeneratingLoader().define(name, bytes).getDeclaredConstructor().newInstance();
        Assert.assertEquals("circle/round", supplier.get());
    }

    /**
     * Compiled image code calls an interface method on a proxy that is generated at run time,
     * because the image has no proxy class for the interface.
     */
    @Test
    public void testCompiledCodeCallsRuntimeProxy() {
        Listener target = value -> "target " + value;
        Listener proxy = (Listener) Proxy.newProxyInstance(ClassFileMethodBodiesTest.class.getClassLoader(), new Class<?>[]{Listener.class},
                        (self, method, args) -> method.getDeclaringClass() == Listener.class ? method.invoke(target, args) : method.invoke(this, args));
        Assert.assertEquals("target x", proxy.changed("x"));
        Assert.assertNotEquals(0, IMAGE_TYPES.length);
    }
}
