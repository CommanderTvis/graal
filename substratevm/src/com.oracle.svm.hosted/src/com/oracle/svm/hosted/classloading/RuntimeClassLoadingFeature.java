/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.hosted.classloading;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Executable;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.dynamicaccess.AccessCondition;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeReflection;
import org.graalvm.nativeimage.impl.RuntimeReflectionSupport;

import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMethod;
import com.oracle.graal.pointsto.meta.AnalysisType;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.RuntimeInstanceReferenceMapSupport;
import com.oracle.svm.core.jdk.AppClassPathStartupHook;
import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.hosted.FeatureImpl.DuringAnalysisAccessImpl;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.LogUtils;
import com.oracle.svm.shared.util.VMError;
import com.oracle.svm.util.OriginalClassProvider;
import com.oracle.svm.util.OriginalMethodProvider;

import jdk.vm.ci.meta.ResolvedJavaField;

@AutomaticallyRegisteredFeature
public class RuntimeClassLoadingFeature implements InternalFeature {
    private final Set<AnalysisMethod> compiledForLoadedClasses = ConcurrentHashMap.newKeySet();
    private final Set<AnalysisType> keptFieldsForLoadedClasses = ConcurrentHashMap.newKeySet();
    private final AtomicInteger instantiatedForLoadedClasses = new AtomicInteger();
    private final AtomicInteger keptFields = new AtomicInteger();
    private final AtomicInteger keptPrivateFields = new AtomicInteger();

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        return RuntimeClassLoading.isSupported();
    }

    @Override
    public List<Class<? extends Feature>> getRequiredFeatures() {
        return List.of(ClassRegistryFeature.class);
    }

    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        ImageSingletons.add(RuntimeInstanceReferenceMapSupport.class, new RuntimeInstanceReferenceMapSupport());
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        RuntimeSupport.getRuntimeSupport().addStartupHook(new AppClassPathStartupHook());
        /* Every proxy class that is generated at run time looks these up in its initializer. */
        try {
            RuntimeReflection.registerAsQueried(Object.class.getMethod("hashCode"), Object.class.getMethod("equals", Object.class), Object.class.getMethod("toString"));
        } catch (NoSuchMethodException e) {
            throw VMError.shouldNotReachHere(e);
        }
    }

    /**
     * A class loaded at run time may call any accessible method of a class that the image contains.
     * Such a call needs a compiled method, also when every call in the image itself was inlined, and
     * the analysis must not assume that it saw all the arguments that the method receives. So every
     * used method that a loaded class can call becomes a root. That includes a method that the image
     * calls on a type of which it creates no object, such as a method that a loaded class inherits
     * from an abstract class: the analysis then finds no implementation to compile. Likewise, the
     * image keeps each field of a used class that a loaded class can access, also one that nothing
     * in the image reads, and the constructors that a subclass of a used abstract class needs.
     */
    @Override
    public void duringAnalysis(DuringAnalysisAccess a) {
        DuringAnalysisAccessImpl access = (DuringAnalysisAccessImpl) a;
        for (AnalysisType type : access.getUniverse().getTypes()) {
            if (type.isReachable() && !keptFieldsForLoadedClasses.contains(type) && (isAccessibleToLoadedClasses(type) || runsBodiesFromClassFile(type))) {
                keptFieldsForLoadedClasses.add(type);
                /* Bodies from the class file access all fields and constructors, as on a JVM. */
                boolean fromClassPath = runsBodiesFromClassFile(type);
                keepFields(access, type.getStaticFields(), fromClassPath);
                keepFields(access, type.getInstanceFields(false), fromClassPath);
                instantiateForLoadedClasses(access, type, fromClassPath);
                if (isAccessibleToLoadedClasses(type)) {
                    keepConstructors(access, type);
                    if (type.isInterface()) {
                        /*
                         * A proxy that a loaded class creates is generated at run time from the
                         * methods that reflection reports for its interfaces.
                         */
                        RuntimeReflection.registerAllMethods(OriginalClassProvider.getJavaClass(type));
                    }
                }
            }
        }
        for (AnalysisMethod method : access.getUniverse().getMethods()) {
            if ((method.isReachable() || method.isInvoked()) && !compiledForLoadedClasses.contains(method) && isCallableFromLoadedClass(access, method)) {
                compiledForLoadedClasses.add(method);
                /* Forced, to compile methods of classes that nothing in the image extends, too. */
                access.getBigBang().forcedAddRootMethod(method, true, "callable from classes loaded at run time");
                if (method.isConstructor() && method.isPublic() && !method.getDeclaringClass().isAbstract()) {
                    registerForCreation(method);
                }
                access.requireAnalysisIteration();
            }
        }
    }

    private static void registerForCreation(AnalysisMethod constructor) {
        Executable executable = OriginalMethodProvider.getJavaMethod(constructor);
        if (executable == null) {
            /* The signature of the constructor names a class that is missing. */
            return;
        }
        /* Frameworks create objects of classes that they are given by name. */
        RuntimeReflection.register(executable);
        /* A method handle of a constructor allocates the object first. */
        ImageSingletons.lookup(RuntimeReflectionSupport.class).registerUnsafeAllocation(AccessCondition.unconditional(), true,
                        OriginalClassProvider.getJavaClass(constructor.getDeclaringClass()));
    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        LogUtils.info("Run-time class loading keeps " + compiledForLoadedClasses.size() + " used methods callable from loaded classes and makes " + instantiatedForLoadedClasses.get() +
                        " classes instantiable by them. It keeps " + keptFields.get() + " fields for them, " + keptPrivateFields.get() + " of them private.");
        if (RuntimeClassLoading.jdkBodiesFromClassFile()) {
            LogUtils.info("JDK classes whose methods without code run the bodies of their class files in java.home: " + JDK_CLASS_FILES.values().stream().filter(c -> c >= 0).count() +
                            ". Classes that cannot, by cause: " + new TreeMap<>(JDK_EXCLUSIONS));
        }
    }

    /** CRC-32 of the class files of the JDK classes of the image, or a negative value for the classes that cannot run their bodies. */
    private static final Map<AnalysisType, Long> JDK_CLASS_FILES = new ConcurrentHashMap<>();
    /** How many JDK classes cannot run the bodies of their class files, by cause. */
    private static final Map<String, Integer> JDK_EXCLUSIONS = new ConcurrentHashMap<>();
    /** How many methods of JDK classes with class-file bodies the image changes, so that they run no body of the class file. */
    private static final AtomicInteger JDK_CHANGED_METHODS = new AtomicInteger();

    /**
     * Whether the methods of an image class that the image has no code for run the bodies of its
     * class file: an application class from the class path, or a JDK class with
     * {@link RuntimeClassLoading.Options#JDKBodiesFromClassFile}. The image must then keep all
     * fields and make the class instantiable, as for the code that a class loaded at run time has.
     */
    public static boolean runsBodiesFromClassFile(AnalysisType type) {
        return isFromClassPath(type) || jdkClassFileChecksum(type) >= 0;
    }

    /**
     * Returns the CRC-32 of the class file of a JDK class whose methods may run the bodies of that
     * file at run time, or -1 if they may not. They may not if the image changes the class, with a
     * substitution or an injected field, or if the class has no class file in the JDK, such as a
     * hidden class, or if the class belongs to the VM or the compiler.
     */
    public static long jdkClassFileChecksum(AnalysisType type) {
        if (!RuntimeClassLoading.jdkBodiesFromClassFile() || type.isArray() || type.isPrimitive()) {
            return -1;
        }
        return JDK_CLASS_FILES.computeIfAbsent(type, RuntimeClassLoadingFeature::computeJDKClassFileChecksum);
    }

    /** Counts a method of a JDK class that the image changes, so that it runs no body from the class file. */
    public static void countChangedJDKMethod() {
        JDK_CHANGED_METHODS.incrementAndGet();
    }

    private static long computeJDKClassFileChecksum(AnalysisType type) {
        Class<?> javaClass = OriginalClassProvider.getJavaClass(type);
        if (javaClass == null || javaClass.getClassLoader() != null && javaClass.getClassLoader() != ClassLoader.getPlatformClassLoader()) {
            return -1;
        }
        Module module = javaClass.getModule();
        if (!module.isNamed() || !isJDKModule(module.getName())) {
            return -1;
        }
        if (type.getWrapped() instanceof OriginalClassProvider) {
            return excludeJDKClass("changed by the image (substitution or injected fields)");
        }
        if (javaClass.isHidden()) {
            return excludeJDKClass("hidden");
        }
        byte[] bytes;
        try (InputStream stream = module.getResourceAsStream(javaClass.getName().replace('.', '/') + ".class")) {
            if (stream == null) {
                return excludeJDKClass("no class file");
            }
            bytes = stream.readAllBytes();
        } catch (IOException e) {
            return excludeJDKClass("no class file");
        }
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    private static long excludeJDKClass(String cause) {
        JDK_EXCLUSIONS.merge(cause, 1, Integer::sum);
        return -1;
    }

    /** The modules of the JDK, without those of the VM and the compiler, which applications cannot link against. */
    private static boolean isJDKModule(String name) {
        return (name.startsWith("java.") || name.startsWith("jdk.")) && !name.equals("jdk.internal.vm.ci") && !name.startsWith("jdk.graal.");
    }

    @Override
    public void afterCompilation(AfterCompilationAccess access) {
        if (RuntimeClassLoading.jdkBodiesFromClassFile()) {
            LogUtils.info("Methods of JDK classes with class-file bodies that the image changes, so that they keep no body: " + JDK_CHANGED_METHODS.get());
        }
    }

    private static boolean isCallableFromLoadedClass(DuringAnalysisAccessImpl access, AnalysisMethod method) {
        if (method.isAbstract() || method.isNative() || method.isClassInitializer() || method.isPrivate() || method.isPackagePrivate()) {
            return false;
        }
        AnalysisType declaringClass = method.getDeclaringClass();
        if (method.isProtected() && declaringClass.isFinalFlagSet() || !isAccessibleToLoadedClasses(declaringClass)) {
            return false;
        }
        return isSupported(access, method);
    }

    private static boolean isSupported(DuringAnalysisAccessImpl access, AnalysisMethod method) {
        try {
            return access.getHostVM().isSupportedAnalysisMethod(access.getBigBang(), method);
        } catch (LinkageError e) {
            /* The check looks up the enclosing classes, and one of them has a missing dependency. */
            return false;
        }
    }

    /**
     * A loaded class can create objects of each class with a public constructor, also of one that the
     * image itself never creates, and a body that is read from the class file of an application class
     * can create objects of any class of its package. The analysis must see such a class as
     * instantiated: then its dispatch table has code for the methods that the image calls on its
     * supertypes, and type checks in the image do not assume that it has no objects. Its other methods
     * run from its class file.
     */
    private void instantiateForLoadedClasses(DuringAnalysisAccessImpl access, AnalysisType type, boolean fromClassPath) {
        if (type.isAbstract() || type.isInterface() || type.isArray() || type.isInstantiated()) {
            return;
        }
        AnalysisMethod[] constructors;
        try {
            constructors = type.getDeclaredConstructors(false);
        } catch (LinkageError e) {
            /* The signature of a constructor names a class that is missing. */
            return;
        }
        for (AnalysisMethod constructor : constructors) {
            if ((fromClassPath || constructor.isPublic() && isAccessibleToLoadedClasses(type)) && isSupported(access, constructor)) {
                if (type.registerAsInstantiated("instantiable by classes loaded at run time")) {
                    instantiatedForLoadedClasses.incrementAndGet();
                    access.requireAnalysisIteration();
                }
                return;
            }
        }
    }

    private void keepConstructors(DuringAnalysisAccessImpl access, AnalysisType type) {
        if (!type.isAbstract()) {
            return;
        }
        AnalysisMethod[] constructors;
        try {
            constructors = type.getDeclaredConstructors(false);
        } catch (LinkageError e) {
            /* The signature of a constructor names a class that is missing. */
            return;
        }
        for (AnalysisMethod constructor : constructors) {
            if (!constructor.isReachable() && isCallableFromLoadedClass(access, constructor)) {
                /* The pass over the methods of the universe takes it from here. */
                access.getBigBang().forcedAddRootMethod(constructor, true, "constructor for classes loaded at run time");
                access.requireAnalysisIteration();
            }
        }
    }

    /**
     * Keeps the fields that loaded code can access. The methods of a class of the application that
     * the image has no code for run from its class file, and access its private fields too.
     */
    private void keepFields(DuringAnalysisAccessImpl access, ResolvedJavaField[] fields, boolean fromClassPath) {
        for (ResolvedJavaField resolved : fields) {
            AnalysisField field = (AnalysisField) resolved;
            if (!(field.isPublic() || field.isProtected() || fromClassPath) || !access.getHostVM().isSupportedAnalysisField(access.getBigBang(), field)) {
                continue;
            }
            keptFields.incrementAndGet();
            if (field.isPrivate()) {
                keptPrivateFields.incrementAndGet();
            }
            if (field.isFinal()) {
                access.registerAsAccessed(field, "accessible to classes loaded at run time");
            } else {
                /* A loaded class may write it, so the image must not fold its value. */
                access.registerAsUnsafeAccessed(field, "accessible to classes loaded at run time");
            }
            access.requireAnalysisIteration();
        }
    }

    private static boolean isFromClassPath(AnalysisType type) {
        Class<?> javaClass = type.isArray() ? null : OriginalClassProvider.getJavaClass(type);
        return javaClass != null && javaClass.getClassLoader() != null && !javaClass.getModule().isNamed();
    }

    private static boolean isAccessibleToLoadedClasses(AnalysisType type) {
        if (!type.isPublic()) {
            return false;
        }
        Class<?> javaClass = OriginalClassProvider.getJavaClass(type);
        return javaClass != null && isVisibleToLoadedClasses(javaClass);
    }

    /** Excludes the parts of the VM and of the compiler, which applications cannot link against. */
    private static boolean isVisibleToLoadedClasses(Class<?> clazz) {
        Module module = clazz.getModule();
        if (!module.isNamed()) {
            return true;
        }
        return isJDKModule(module.getName()) && module.isExported(clazz.getPackageName());
    }
}
