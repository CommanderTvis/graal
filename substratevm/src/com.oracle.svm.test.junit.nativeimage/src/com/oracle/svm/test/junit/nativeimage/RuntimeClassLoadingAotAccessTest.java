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

import static java.lang.classfile.ClassFile.ACC_FINAL;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_SUPER;
import static java.lang.constant.ConstantDescs.CD_Class;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_String;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.constant.ConstantDescs.INIT_NAME;
import static java.lang.constant.ConstantDescs.MTD_void;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeSystemProperties;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.svm.test.api.NativeImageBuildArgs;
import com.oracle.svm.test.junit.nativeimage.RuntimeClassLoadingAotFixtures.AbstractBase;
import com.oracle.svm.test.junit.nativeimage.RuntimeClassLoadingAotFixtures.Created;
import com.oracle.svm.test.junit.nativeimage.RuntimeClassLoadingAotFixtures.FieldHolder;
import com.oracle.svm.test.junit.nativeimage.RuntimeClassLoadingAotFixtures.InlinedOnly;

/**
 * Tests that classes loaded at run time can use the classes of the image in the ways that the image
 * itself does not: call a method that the image only inlined, access a field that the image never
 * reads, extend an abstract class that nothing in the image extends, and create objects through
 * reflection and method handles without any registration. Also tests that the application class
 * loader loads classes from the {@code java.class.path} of the run.
 *
 * The loaded classes are generated here and use only plain invocations and field accesses, so that
 * the test does not depend on how the interpreter supports other bytecodes.
 */
@NativeImageBuildArgs({
                "-H:+UnlockExperimentalVMOptions",
                "-H:+AllowJRTFileSystem",
                "-H:+RuntimeClassLoading",
                "--features=com.oracle.svm.test.junit.nativeimage.RuntimeClassLoadingAotAccessTest$TestFeature"
})
public class RuntimeClassLoadingAotAccessTest {
    private static final String CLASS_PATH_CLASS_NAME = "rclclasspath.FromClassPath";
    private static final String CLASS_PATH_MARKER = "loaded from java.class.path";
    private static final String CLASS_PATH_DIRECTORY_PREFIX = "rcl-aot-access-class-path";

    private static final ClassDesc CD_Integer = ClassDesc.of("java.lang.Integer");
    private static final ClassDesc CD_List = ClassDesc.of("java.util.List");
    private static final ClassDesc CD_Supplier = ClassDesc.of("java.util.function.Supplier");
    private static final ClassDesc CD_Function = ClassDesc.of("java.util.function.Function");
    private static final ClassDesc CD_Void = ClassDesc.of("java.lang.Void");
    private static final ClassDesc CD_Constructor = ClassDesc.of("java.lang.reflect.Constructor");
    private static final ClassDesc CD_MethodHandle = ClassDesc.of("java.lang.invoke.MethodHandle");
    private static final ClassDesc CD_MethodHandles = ClassDesc.of("java.lang.invoke.MethodHandles");
    private static final ClassDesc CD_Lookup = CD_MethodHandles.nested("Lookup");
    private static final ClassDesc CD_MethodType = ClassDesc.of("java.lang.invoke.MethodType");
    private static final ClassDesc CD_InlinedOnly = desc(InlinedOnly.class);
    private static final ClassDesc CD_FieldHolder = desc(FieldHolder.class);
    private static final ClassDesc CD_AbstractBase = desc(AbstractBase.class);
    private static final ClassDesc CD_Created = desc(Created.class);

    /** Not a constant, so that the image cannot fold the calls that use it. */
    private static int seed = 21;
    /** Not a constant, so that the image cannot register anything for the class. */
    private static Class<?> someClass = Object.class;

    /// Puts a class that the image does not contain on the class path of the run.
    public static class TestFeature implements Feature {
        @Override
        public void beforeAnalysis(BeforeAnalysisAccess access) {
            try {
                Path classPath = Files.createTempDirectory(CLASS_PATH_DIRECTORY_PREFIX);
                Path classFile = classPath.resolve(CLASS_PATH_CLASS_NAME.replace('.', '/') + ".class");
                Files.createDirectories(classFile.getParent());
                Files.write(classFile, supplierClass(CLASS_PATH_CLASS_NAME, code -> code.ldc(CLASS_PATH_MARKER).areturn()));
                classPath.toFile().deleteOnExit();
                RuntimeSystemProperties.register("java.class.path", classPath.toString());
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }
    }

    /** Defines generated classes, with the application class loader as the parent. */
    private static final class GeneratedClassLoader extends ClassLoader {
        GeneratedClassLoader() {
            super(RuntimeClassLoadingAotAccessTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    /// Checks that a loaded class calls a method that every call in the image inlined.
    @Test
    public void testCallMethodThatImageOnlyInlined() throws ReflectiveOperationException {
        Assert.assertEquals(2 * seed, InlinedOnly.twice(seed));

        Object result = runSupplier("rclaot.CallsInlined", code -> code
                        .bipush(17)
                        .invokestatic(CD_InlinedOnly, "twice", MethodTypeDesc.of(CD_int, CD_int))
                        .invokestatic(CD_Integer, "valueOf", MethodTypeDesc.of(CD_Integer, CD_int))
                        .areturn());
        Assert.assertEquals(34, result);
    }

    /// Checks that a loaded class reads and writes public fields that the image never reads.
    @Test
    public void testAccessFieldsThatImageNeverReads() throws ReflectiveOperationException {
        Assert.assertNotNull(new FieldHolder(seed));

        Object result = runSupplier("rclaot.AccessesFields", code -> code
                        .new_(CD_FieldHolder)
                        .dup()
                        .bipush(41)
                        .invokespecial(CD_FieldHolder, INIT_NAME, MethodTypeDesc.of(CD_void, CD_int))
                        .astore(1)
                        /* The value that the constructor of the image wrote. */
                        .aload(1)
                        .getfield(CD_FieldHolder, "counter", CD_int)
                        .invokestatic(CD_Integer, "valueOf", MethodTypeDesc.of(CD_Integer, CD_int))
                        .aload(1)
                        .aload(1)
                        .getfield(CD_FieldHolder, "counter", CD_int)
                        .iconst_1()
                        .iadd()
                        .putfield(CD_FieldHolder, "counter", CD_int)
                        .aload(1)
                        .getfield(CD_FieldHolder, "counter", CD_int)
                        .invokestatic(CD_Integer, "valueOf", MethodTypeDesc.of(CD_Integer, CD_int))
                        /* The value that the class initializer of the image wrote. */
                        .getstatic(CD_FieldHolder, "label", CD_String)
                        .ldc("loaded")
                        .putstatic(CD_FieldHolder, "label", CD_String)
                        .getstatic(CD_FieldHolder, "label", CD_String)
                        .invokestatic(CD_List, "of", MethodTypeDesc.of(CD_List, CD_Object, CD_Object, CD_Object, CD_Object), true)
                        .areturn());
        Assert.assertEquals(List.of(41, 42, "aot", "loaded"), result);
    }

    /// Checks that a loaded class extends an abstract class that nothing in the image extends: the
    /// subclass calls the protected constructor and reads the protected field, and the image calls
    /// the method that the subclass implements.
    @Test
    public void testExtendAbstractClassThatNothingInImageExtends() throws ReflectiveOperationException {
        String subclassName = "rclaot.ExtendsAbstractBase";
        ClassDesc subclass = ClassDesc.of(subclassName);
        byte[] bytes = ClassFile.of().build(subclass, clb -> clb
                        .withFlags(ACC_PUBLIC | ACC_FINAL | ACC_SUPER)
                        .withSuperclass(CD_AbstractBase)
                        .withMethodBody(INIT_NAME, MTD_void, ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .iconst_5()
                                        .invokespecial(CD_AbstractBase, INIT_NAME, MethodTypeDesc.of(CD_void, CD_int))
                                        .return_())
                        .withMethodBody("compute", MethodTypeDesc.of(CD_int), ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .getfield(CD_AbstractBase, "seed", CD_int)
                                        .iconst_1()
                                        .iadd()
                                        .ireturn()));
        Object instance = new GeneratedClassLoader().define(subclassName, bytes).getDeclaredConstructor().newInstance();

        AbstractBase base = (AbstractBase) instance;
        Assert.assertEquals(6, base.compute());
        Assert.assertEquals(12, base.twiceComputed());
    }

    /// Checks that a class on the `java.class.path` of the run loads with the application class
    /// loader, although the image does not contain it.
    @Test
    public void testLoadClassFromRunClassPath() throws ReflectiveOperationException {
        String classPath = System.getProperty("java.class.path");
        Assert.assertNotNull(classPath);
        Assert.assertTrue("Unexpected class path: " + classPath, Path.of(classPath).getFileName().toString().startsWith(CLASS_PATH_DIRECTORY_PREFIX));

        ClassLoader appClassLoader = ClassLoader.getSystemClassLoader();
        Class<?> clazz = Class.forName(CLASS_PATH_CLASS_NAME, true, appClassLoader);
        Assert.assertSame(appClassLoader, clazz.getClassLoader());
        Assert.assertEquals(CLASS_PATH_MARKER, ((Supplier<?>) clazz.getDeclaredConstructor().newInstance()).get());
    }

    /// Checks that a loaded class creates an object of a class of the image through reflection and
    /// through a method handle, which nothing registers.
    @Test
    @SuppressWarnings("unchecked")
    public void testCreateImageClassThroughReflectionAndMethodHandle() throws Throwable {
        Assert.assertEquals("aot", new Created("aot").origin());
        if (System.nanoTime() == Long.MIN_VALUE) {
            /*
             * Never runs. Makes the image compile the methods of the JDK that the loaded class
             * calls: with constant arguments, the builder folds such calls and compiles nothing.
             * This test is about the constructor of Created, which nothing here passes to them.
             */
            Object[] arguments = {"unused"};
            someClass.getConstructor(someClass).newInstance(arguments);
            MethodType type = MethodType.methodType(someClass, someClass);
            Assert.assertNotNull(List.of(MethodHandles.lookup().findConstructor(someClass, type).invokeWithArguments(arguments), type));
        }

        String name = "rclaot.CreatesObjects";
        MethodTypeDesc applyType = MethodTypeDesc.of(CD_Object, CD_Object);
        byte[] bytes = ClassFile.of().build(ClassDesc.of(name), clb -> clb
                        .withFlags(ACC_PUBLIC | ACC_FINAL | ACC_SUPER)
                        .withSuperclass(CD_Object)
                        .withInterfaceSymbols(CD_Function)
                        .withMethodBody(INIT_NAME, MTD_void, ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .invokespecial(CD_Object, INIT_NAME, MTD_void)
                                        .return_())
                        .withMethodBody("apply", applyType, ACC_PUBLIC, code -> code
                                        /* Created.class.getConstructor(String.class).newInstance("reflection") */
                                        .ldc(CD_Created)
                                        .iconst_1()
                                        .anewarray(CD_Class)
                                        .dup()
                                        .iconst_0()
                                        .ldc(CD_String)
                                        .aastore()
                                        .invokevirtual(CD_Class, "getConstructor", MethodTypeDesc.of(CD_Constructor, CD_Class.arrayType()))
                                        .iconst_1()
                                        .anewarray(CD_Object)
                                        .dup()
                                        .iconst_0()
                                        .ldc("reflection")
                                        .aastore()
                                        .invokevirtual(CD_Constructor, "newInstance", MethodTypeDesc.of(CD_Object, CD_Object.arrayType()))
                                        /* lookup.findConstructor(Created.class, ...).invokeWithArguments("method handle") */
                                        .aload(1)
                                        .checkcast(CD_Lookup)
                                        .ldc(CD_Created)
                                        .getstatic(CD_Void, "TYPE", CD_Class)
                                        .ldc(CD_String)
                                        .invokestatic(CD_MethodType, "methodType", MethodTypeDesc.of(CD_MethodType, CD_Class, CD_Class))
                                        .invokevirtual(CD_Lookup, "findConstructor", MethodTypeDesc.of(CD_MethodHandle, CD_Class, CD_MethodType))
                                        .iconst_1()
                                        .anewarray(CD_Object)
                                        .dup()
                                        .iconst_0()
                                        .ldc("method handle")
                                        .aastore()
                                        .invokevirtual(CD_MethodHandle, "invokeWithArguments", MethodTypeDesc.of(CD_Object, CD_Object.arrayType()))
                                        .invokestatic(CD_List, "of", MethodTypeDesc.of(CD_List, CD_Object, CD_Object), true)
                                        .areturn()));
        Class<?> clazz = new GeneratedClassLoader().define(name, bytes);
        /* The loaded class gets its lookup from here, because the builder folds the factories of lookups. */
        Object result = ((Function<Object, ?>) clazz.getDeclaredConstructor().newInstance()).apply(MethodHandles.publicLookup());

        List<?> created = (List<?>) result;
        Assert.assertEquals("reflection", ((Created) created.get(0)).origin());
        Assert.assertEquals("method handle", ((Created) created.get(1)).origin());
    }

    private static Object runSupplier(String name, Consumer<CodeBuilder> body) throws ReflectiveOperationException {
        Class<?> clazz = new GeneratedClassLoader().define(name, supplierClass(name, body));
        return ((Supplier<?>) clazz.getDeclaredConstructor().newInstance()).get();
    }

    /** A public class that implements {@link Supplier} with the given body of {@code get}. */
    static byte[] supplierClass(String name, Consumer<CodeBuilder> body) {
        return ClassFile.of().build(ClassDesc.of(name), clb -> clb
                        .withFlags(ACC_PUBLIC | ACC_FINAL | ACC_SUPER)
                        .withSuperclass(CD_Object)
                        .withInterfaceSymbols(CD_Supplier)
                        .withMethodBody(INIT_NAME, MTD_void, ACC_PUBLIC, code -> code
                                        .aload(0)
                                        .invokespecial(CD_Object, INIT_NAME, MTD_void)
                                        .return_())
                        .withMethodBody("get", MethodTypeDesc.of(CD_Object), ACC_PUBLIC, body));
    }

    private static ClassDesc desc(Class<?> clazz) {
        return ClassDesc.of(clazz.getName());
    }
}
