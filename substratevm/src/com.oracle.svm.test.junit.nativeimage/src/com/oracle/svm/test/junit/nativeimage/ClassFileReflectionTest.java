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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeSystemProperties;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;

/**
 * Reflection over classes of the image that nothing registered for reflection. With run-time class
 * loading, reflection reads them from the class files on the class path of the run, as a JVM does.
 */
@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:+RuntimeClassLoading",
                "--features=com.oracle.svm.test.junit.nativeimage.ClassFileReflectionTest$TestFeature"
})
public class ClassFileReflectionTest {

    /** Puts the jar of this test on the class path of the run, where the class files come from. */
    public static class TestFeature implements Feature {
        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            try {
                Path jar = Path.of(ClassFileReflectionTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                RuntimeSystemProperties.register("java.class.path", jar.toString());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    @interface Mark {
        String value();

        int level() default 7;

        Class<?>[] types() default {};
    }

    @Mark(value = "subject", types = {String.class, int[].class})
    static class Subject implements Comparable<Subject>, Serializable {
        private static final long serialVersionUID = 1L;
        private static int created;

        @Mark("field") private String name;
        List<String> tags;

        Subject(String name) {
            this.name = name;
            created++;
        }

        String name() {
            return name;
        }

        @Mark("method")
        private String secret(@Mark("parameter") String prefix, int times) {
            return prefix.repeat(times) + name;
        }

        <E extends Number> List<E> generic(Map<String, E> map) {
            return List.copyOf(map.values());
        }

        @Override
        public int compareTo(Subject other) {
            return name.compareTo(other.name);
        }
    }

    interface Greeter {
        String greet(String name);
    }

    public interface Payload {
        String describe();
    }

    /** The image contains it but never instantiates it, and its constructor is not public. */
    static final class NeverInstantiated implements Payload {
        private final Object payload;
        private final long stamp;

        NeverInstantiated(Object payload) {
            this.payload = payload;
            this.stamp = 42;
        }

        /* No string concatenation: its bootstrap method is not in this image for the interpreter. */
        @Override
        public String describe() {
            return String.valueOf(payload).concat("/").concat(Long.toString(stamp));
        }

        @Override
        public String toString() {
            return "never ".concat(String.valueOf(payload));
        }
    }

    /** Instantiated by the image, with a constructor that only reflection calls. */
    static final class FinalHolder {
        private final String value;

        FinalHolder() {
            this("default");
        }

        private FinalHolder(String value, int times) {
            this.value = value.repeat(times);
        }

        FinalHolder(String value) {
            this.value = value;
        }

        String value() {
            return value;
        }
    }

    private static Subject subject(String name) {
        Subject subject = new Subject(name);
        Assert.assertEquals(name, subject.name());
        return subject;
    }

    @Test
    public void declaredMembers() {
        String[] methods = Arrays.stream(Subject.class.getDeclaredMethods()).map(Method::getName).sorted().toArray(String[]::new);
        Assert.assertArrayEquals(new String[]{"compareTo", "compareTo", "generic", "name", "secret"}, methods);
        String[] fields = Arrays.stream(Subject.class.getDeclaredFields()).map(Field::getName).sorted().toArray(String[]::new);
        Assert.assertArrayEquals(new String[]{"created", "name", "serialVersionUID", "tags"}, fields);
        Assert.assertEquals(1, Subject.class.getDeclaredConstructors().length);
    }

    @Test
    public void invocationAndFieldAccess() throws ReflectiveOperationException {
        Subject subject = subject("s");
        Method secret = Subject.class.getDeclaredMethod("secret", String.class, int.class);
        secret.setAccessible(true);
        Assert.assertEquals("ababs", secret.invoke(subject, "ab", 2));

        Field name = Subject.class.getDeclaredField("name");
        name.setAccessible(true);
        Assert.assertEquals("s", name.get(subject));
        name.set(subject, "t");
        Assert.assertEquals("t", subject.name());

        Field created = Subject.class.getDeclaredField("created");
        created.setAccessible(true);
        Assert.assertTrue(created.getInt(null) > 0);

        Object constructed = Subject.class.getDeclaredConstructor(String.class).newInstance("c");
        Assert.assertEquals("c", ((Subject) constructed).name());
    }

    // Checkstyle: allow direct annotation access
    @Test
    public void annotations() throws ReflectiveOperationException {
        Mark onClass = Subject.class.getAnnotation(Mark.class);
        Assert.assertNotNull(onClass);
        Assert.assertEquals("subject", onClass.value());
        Assert.assertEquals(7, onClass.level());
        Assert.assertArrayEquals(new Class<?>[]{String.class, int[].class}, onClass.types());

        Assert.assertEquals("field", Subject.class.getDeclaredField("name").getAnnotation(Mark.class).value());
        Method secret = Subject.class.getDeclaredMethod("secret", String.class, int.class);
        Assert.assertEquals("method", secret.getAnnotation(Mark.class).value());
        Assert.assertEquals("parameter", ((Mark) secret.getParameterAnnotations()[0][0]).value());
        Assert.assertEquals(7, Mark.class.getDeclaredMethod("level").getDefaultValue());
    }
    // Checkstyle: disallow direct annotation access

    @Test
    public void genericSignatures() throws ReflectiveOperationException {
        Method generic = Subject.class.getDeclaredMethod("generic", Map.class);
        Assert.assertEquals("<E extends java.lang.Number> java.util.List<E> " + Subject.class.getName() + ".generic(java.util.Map<java.lang.String, E>)",
                        generic.toGenericString());
        Assert.assertEquals("java.util.List<java.lang.String>", Subject.class.getDeclaredField("tags").getGenericType().getTypeName());
    }

    @Test
    public void proxyOfUnregisteredInterface() {
        Greeter greeter = (Greeter) Proxy.newProxyInstance(Greeter.class.getClassLoader(), new Class<?>[]{Greeter.class}, (proxy, method, args) -> method.getName() + " " + args[0]);
        Assert.assertEquals("greet x", greeter.greet("x"));
    }

    @Test
    public void serializationOfUnregisteredClass() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(subject("serialized"));
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            Assert.assertEquals("serialized", ((Subject) in.readObject()).name());
        }
    }

    /**
     * Allocates a class that the image never instantiates through a method handle, as frameworks
     * such as Caffeine do. Compiled code then calls methods that were never compiled for it, through
     * an interface and through {@code Object}, and the objects survive a collection intact.
     */
    @Test
    public void allocationOfClassNeverInstantiated() throws Throwable {
        Assert.assertNotNull(NeverInstantiated.class);
        /* A name that the analysis cannot fold, as frameworks compute it. */
        String className = String.join("$", ClassFileReflectionTest.class.getName(), new StringBuilder("detaitnatsnIreveN").reverse().toString());
        Class<?> type = Class.forName(className);
        MethodHandle constructor = MethodHandles.lookup().findConstructor(type, MethodType.methodType(void.class, Object.class));
        Object[] objects = new Object[1000];
        for (int i = 0; i < objects.length; i++) {
            objects[i] = constructor.invoke((Object) ("payload" + i));
        }
        System.gc();
        for (int i = 0; i < objects.length; i++) {
            Assert.assertEquals("payload" + i + "/42", ((Payload) objects[i]).describe());
            Assert.assertEquals("never payload" + i, objects[i].toString());
            Assert.assertEquals(System.identityHashCode(objects[i]), objects[i].hashCode());
        }
    }

    /** A class that the image instantiates can be allocated through a method handle. */
    @Test
    public void allocationOfInstantiatedClass() throws Throwable {
        Subject created = subject("created");
        String className = created.getClass().getName();
        MethodHandle constructor = MethodHandles.lookup().findConstructor(Class.forName(className), MethodType.methodType(void.class, String.class));
        Object[] objects = new Object[1000];
        for (int i = 0; i < objects.length; i++) {
            objects[i] = constructor.invoke("object" + i);
        }
        System.gc();
        for (int i = 0; i < objects.length; i++) {
            Assert.assertEquals("object" + i, ((Subject) objects[i]).name());
        }
    }

    /** A constructor that runs from the class file writes a final field. */
    @Test
    public void constructorFromClassFileWritesFinalField() throws ReflectiveOperationException {
        Assert.assertEquals("default", new FinalHolder().value());
        var constructor = FinalHolder.class.getDeclaredConstructor(String.class, int.class);
        constructor.setAccessible(true);
        Assert.assertEquals("abab", ((FinalHolder) constructor.newInstance("ab", 2)).value());
    }
}
