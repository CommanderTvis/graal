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
package com.oracle.svm.core.hub;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import org.graalvm.nativeimage.ImageSingletons;

import com.oracle.svm.core.hub.crema.CremaSupport;
import com.oracle.svm.core.reflect.RuntimeConstantPoolImpl;
import com.oracle.svm.espresso.classfile.ConstantPool;
import com.oracle.svm.guest.staging.reflect.ReflectionModifiers;
import com.oracle.svm.guest.staging.reflect.RuntimeMetadataDecoder;
import com.oracle.svm.guest.staging.reflect.target.Target_jdk_internal_reflect_ConstantPool;

/**
 * Completes the reflection metadata of an image class of the application from its class file, with
 * run-time class loading. The image keeps metadata only for the members that were registered at build
 * time, and a JVM knows all of them: the members that the image lacks come from the class file that
 * the class path of the run contains, lazily, when reflection first asks for them. Build-time
 * metadata keeps precedence, so registered members keep their compiled accessors.
 */
public final class ClassFileReflectionSupport {
    private ClassFileReflectionSupport() {
    }

    /** The annotations of an image class from its class file, with the pool that they index. */
    public record ClassFileAnnotations(byte[] rawAnnotations, Target_jdk_internal_reflect_ConstantPool constantPool) {
        /** Returns the annotations of the class file of an image class, or null. */
        public static ClassFileAnnotations of(Class<?> clazz) {
            if (!RuntimeClassLoading.isSupported()) {
                return null;
            }
            com.oracle.svm.guest.staging.core.hub.DynamicHub hub = com.oracle.svm.guest.staging.core.hub.DynamicHub.fromClass(clazz);
            byte[] raw = CremaSupport.singleton().getClassFileRawAnnotations(hub);
            if (raw == null) {
                return null;
            }
            ConstantPool pool = CremaSupport.singleton().getClassFileConstantPool(hub);
            return new ClassFileAnnotations(raw, Target_jdk_internal_reflect_ConstantPool.forClassFile(new RuntimeConstantPoolImpl(pool)));
        }
    }

    /**
     * Whether reflection answers queries about an image class from its class file, so that a member
     * that the image did not register is not a missing registration.
     */
    public static boolean answersFromClassFile(com.oracle.svm.guest.staging.core.hub.DynamicHub hub) {
        return RuntimeClassLoading.isSupported() && !hub.isRuntimeLoaded() && CremaSupport.singleton().hasClassFile(hub);
    }

    /**
     * Returns the declared members of an image class: those of the image metadata, completed from the
     * class file unless the image registered all of them.
     *
     * @param image reads the image metadata, which throws the linkage error that the build recorded
     *            if a member names a type that was missing then. The class path of the run may have
     *            it, so the class file answers in that case.
     */
    public static <T extends Member> T[] declaredMembers(com.oracle.svm.guest.staging.core.hub.DynamicHub hub, Supplier<T[]> image, boolean complete, boolean publicOnly,
                    Function<com.oracle.svm.guest.staging.core.hub.DynamicHub, T[]> classFile,
                    IntFunction<T[]> generator) {
        T[] imageMembers;
        try {
            imageMembers = image.get();
        } catch (LinkageError e) {
            T[] classFileMembers = classFile.apply(hub);
            if (classFileMembers == null) {
                throw e;
            }
            return merge(generator.apply(0), classFileMembers, publicOnly, generator);
        }
        if (complete) {
            return imageMembers;
        }
        return merge(imageMembers, classFile.apply(hub), publicOnly, generator);
    }

    public static Field[] classFileFields(com.oracle.svm.guest.staging.core.hub.DynamicHub hub) {
        return CremaSupport.singleton().getClassFileDeclaredFields(hub);
    }

    public static Method[] classFileMethods(com.oracle.svm.guest.staging.core.hub.DynamicHub hub) {
        return CremaSupport.singleton().getClassFileDeclaredMethods(hub);
    }

    public static Constructor<?>[] classFileConstructors(com.oracle.svm.guest.staging.core.hub.DynamicHub hub) {
        return CremaSupport.singleton().getClassFileDeclaredConstructors(hub);
    }

    /**
     * Adds the members of the class file that the image metadata does not have. A member of the image
     * metadata that only hides or negates (see {@link RuntimeMetadataDecoder}) gives way to the member
     * of the class file: the class file says what the class declares.
     */
    private static <T extends Member> T[] merge(T[] image, T[] classFile, boolean publicOnly, IntFunction<T[]> generator) {
        if (classFile == null || classFile.length == 0) {
            return image;
        }
        List<T> result = new ArrayList<>(image.length + classFile.length);
        for (T existing : image) {
            if (!(isPlaceholder(existing) && contains(classFile, existing))) {
                result.add(existing);
            }
        }
        for (T member : classFile) {
            if ((!publicOnly || Modifier.isPublic(member.getModifiers())) && !contains(result, member)) {
                result.add(member);
            }
        }
        return result.toArray(generator.apply(result.size()));
    }

    private static boolean isPlaceholder(Member member) {
        RuntimeMetadataDecoder decoder = ImageSingletons.lookup(RuntimeMetadataDecoder.class);
        int modifiers = member instanceof Field field ? ReflectionModifiers.getRawModifiers(field) : ReflectionModifiers.getRawModifiers((Executable) member);
        return decoder.isNegative(modifiers) || decoder.isHiding(modifiers);
    }

    private static <T extends Member> boolean contains(T[] members, Member member) {
        return contains(Arrays.asList(members), member);
    }

    private static <T extends Member> boolean contains(List<T> members, Member member) {
        for (T candidate : members) {
            if (sameMember(candidate, member)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameMember(Member a, Member b) {
        if (!a.getName().equals(b.getName())) {
            return false;
        }
        if (a instanceof Field && b instanceof Field) {
            /* A negative field of the image metadata has no type. */
            return true;
        }
        if (a instanceof Executable executableA && b instanceof Executable executableB) {
            if (!Arrays.equals(executableA.getParameterTypes(), executableB.getParameterTypes())) {
                return false;
            }
            return !(a instanceof Method methodA && b instanceof Method methodB) || methodA.getReturnType() == methodB.getReturnType();
        }
        return false;
    }
}
