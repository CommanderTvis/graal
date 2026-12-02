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
package com.oracle.svm.interpreter;

import static com.oracle.svm.espresso.classfile.Constants.JVM_RECOGNIZED_FIELD_MODIFIERS;
import static com.oracle.svm.espresso.classfile.Constants.JVM_RECOGNIZED_METHOD_MODIFIERS;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.oracle.svm.core.hub.DynamicHub;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.crema.CremaSupport;
import com.oracle.svm.core.hub.registry.SymbolsSupport;
import com.oracle.svm.core.reflect.CremaConstructorAccessor;
import com.oracle.svm.core.reflect.CremaMethodAccessor;
import com.oracle.svm.espresso.classfile.ParserField;
import com.oracle.svm.espresso.classfile.ParserMethod;
import com.oracle.svm.espresso.classfile.attributes.Attribute;
import com.oracle.svm.espresso.classfile.attributes.AttributedElement;
import com.oracle.svm.espresso.classfile.attributes.CodeAttribute;
import com.oracle.svm.espresso.classfile.attributes.ExceptionsAttribute;
import com.oracle.svm.espresso.classfile.attributes.MethodParametersAttribute;
import com.oracle.svm.espresso.classfile.attributes.SignatureAttribute;
import com.oracle.svm.espresso.classfile.descriptors.Name;
import com.oracle.svm.espresso.classfile.descriptors.ParserSymbols.ParserNames;
import com.oracle.svm.espresso.classfile.descriptors.SignatureSymbols;
import com.oracle.svm.espresso.classfile.descriptors.Symbol;
import com.oracle.svm.espresso.classfile.descriptors.Type;
import com.oracle.svm.guest.staging.configure.RuntimeDynamicAccessMetadata;
import com.oracle.svm.guest.staging.reflect.target.ReflectionObjectFactory;
import com.oracle.svm.interpreter.metadata.InterpreterConstantPool;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaField;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaType;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedObjectType;
import com.oracle.svm.shared.singletons.MultiLayeredImageSingleton;

import jdk.vm.ci.meta.ResolvedJavaType;

/// Reflection over a class of the application that the image contains, from the class file that the
/// application ships, as on a JVM. The image keeps reflection metadata only for what was registered
/// at build time; the members that it lacks are read here lazily, when reflection asks for them. The
/// interpreter runs their invocations: it calls the compiled code of a method that the image has, and
/// runs the body of the class file otherwise (see [ClassFileMethodBodies]). Fields use the storage that
/// the image gives them.
///
/// The reflection objects carry [ReflectionObjectFactory#CLASS_FILE_LAYER_ID], so that their annotations
/// are decoded with the constant pool of the class file instead of the metadata of the image.
final class ClassFileReflection {
    /** Image classes that have no class file at run time, so that lookups do not repeat. */
    private static final Set<InterpreterResolvedObjectType> WITHOUT_CLASS_FILE = ConcurrentHashMap.newKeySet();

    private ClassFileReflection() {
    }

    /** Returns the interpreter type of an image class whose class file may describe it, or null. */
    static InterpreterResolvedObjectType eligibleType(DynamicHub hub) {
        if (!RuntimeClassLoading.isSupported() || hub.isRuntimeLoaded() || hub.isPrimitive() || hub.isArray()) {
            return null;
        }
        ResolvedJavaType type = DynamicHubUtils.getInterpreterType(hub);
        if (type instanceof InterpreterResolvedObjectType objectType && objectType.allowsBodiesFromClassFile()) {
            return objectType;
        }
        return null;
    }

    private static ClassFileMethodBodies.ParsedClass parsedClass(DynamicHub hub) {
        InterpreterResolvedObjectType type = eligibleType(hub);
        if (type == null || WITHOUT_CLASS_FILE.contains(type)) {
            return null;
        }
        ClassFileMethodBodies.ParsedClass parsed = ClassFileMethodBodies.parsedClass(type);
        if (parsed == null) {
            WITHOUT_CLASS_FILE.add(type);
        }
        return parsed;
    }

    static boolean hasClassFile(DynamicHub hub) {
        return parsedClass(hub) != null;
    }

    static InterpreterConstantPool constantPool(DynamicHub hub) {
        ClassFileMethodBodies.ParsedClass parsed = parsedClass(hub);
        return parsed == null ? null : parsed.pool();
    }

    static byte[] rawAnnotations(DynamicHub hub) {
        ClassFileMethodBodies.ParsedClass parsed = parsedClass(hub);
        return parsed == null ? null : data(parsed.parsed(), ParserNames.RuntimeVisibleAnnotations);
    }

    static Field[] declaredFields(DynamicHub hub) {
        ClassFileMethodBodies.ParsedClass parsed = parsedClass(hub);
        if (parsed == null) {
            return null;
        }
        InterpreterResolvedObjectType type = (InterpreterResolvedObjectType) DynamicHubUtils.getInterpreterType(hub);
        Class<?> declaringClass = DynamicHub.toClass(hub);
        ParserField[] fields = parsed.parsed().getFields();
        ArrayList<Field> result = new ArrayList<>(fields.length);
        for (ParserField field : fields) {
            if (field.isHidden()) {
                continue;
            }
            Class<?> fieldType = resolve(field.getType(), type);
            int modifiers = field.getFlags() & JVM_RECOGNIZED_FIELD_MODIFIERS;
            boolean trustedFinal = Modifier.isFinal(modifiers) && (Modifier.isStatic(modifiers) || hub.isRecord() || hub.isHidden());
            InterpreterResolvedJavaField stored = storedField(type, field);
            int offset = ReflectionObjectFactory.FIELD_OFFSET_NONE;
            int layer = MultiLayeredImageSingleton.LAYER_NUM_UNINSTALLED;
            String deletedReason = "the image keeps no storage for it";
            if (stored != null && hasStorage(stored)) {
                offset = stored.getOffset();
                layer = stored.getInstalledLayerNum();
                deletedReason = null;
            }
            result.add(ReflectionObjectFactory.newField(RuntimeDynamicAccessMetadata.unmodifiableEmptyMetadata(), declaringClass, field.getName().toString().intern(), fieldType,
                            modifiers, trustedFinal, signature(field, parsed.pool()), data(field, ParserNames.RuntimeVisibleAnnotations), offset, layer, deletedReason, null,
                            ReflectionObjectFactory.CLASS_FILE_LAYER_ID));
        }
        return result.toArray(new Field[0]);
    }

    static Method[] declaredMethods(DynamicHub hub) {
        ClassFileMethodBodies.ParsedClass parsed = parsedClass(hub);
        if (parsed == null) {
            return null;
        }
        InterpreterResolvedObjectType type = (InterpreterResolvedObjectType) DynamicHubUtils.getInterpreterType(hub);
        Class<?> declaringClass = DynamicHub.toClass(hub);
        ArrayList<Method> result = new ArrayList<>();
        for (ParserMethod method : parsed.parsed().getMethods()) {
            if (method.getName() == ParserNames._init_ || method.getName() == ParserNames._clinit_) {
                continue;
            }
            Symbol<Type>[] signature = SymbolsSupport.getSignatures().parsed(method.getSignature());
            Class<?>[] parameterTypes = parameterTypes(signature, type);
            Class<?> returnType = resolve(SignatureSymbols.returnType(signature), type);
            InterpreterResolvedJavaMethod target = declaredMethod(type, method);
            Object accessor = invocable(target, method) ? new CremaMethodAccessor(target, declaringClass, parameterTypes, false) : null;
            result.add(ReflectionObjectFactory.newMethod(RuntimeDynamicAccessMetadata.unmodifiableEmptyMetadata(), declaringClass, method.getName().toString().intern(), parameterTypes,
                            returnType, exceptionTypes(method, parsed.pool(), type), method.getFlags() & JVM_RECOGNIZED_METHOD_MODIFIERS, signature(method, parsed.pool()),
                            data(method, ParserNames.RuntimeVisibleAnnotations), data(method, ParserNames.RuntimeVisibleParameterAnnotations), data(method, ParserNames.AnnotationDefault),
                            accessor, method.getAttribute(MethodParametersAttribute.NAME, MethodParametersAttribute.class), null, ReflectionObjectFactory.CLASS_FILE_LAYER_ID));
        }
        return result.toArray(new Method[0]);
    }

    static Constructor<?>[] declaredConstructors(DynamicHub hub) {
        ClassFileMethodBodies.ParsedClass parsed = parsedClass(hub);
        if (parsed == null) {
            return null;
        }
        InterpreterResolvedObjectType type = (InterpreterResolvedObjectType) DynamicHubUtils.getInterpreterType(hub);
        Class<?> declaringClass = DynamicHub.toClass(hub);
        ArrayList<Constructor<?>> result = new ArrayList<>();
        for (ParserMethod method : parsed.parsed().getMethods()) {
            if (method.getName() != ParserNames._init_) {
                continue;
            }
            Class<?>[] parameterTypes = parameterTypes(SymbolsSupport.getSignatures().parsed(method.getSignature()), type);
            InterpreterResolvedJavaMethod target = declaredMethod(type, method);
            Object accessor = invocable(target, method) && !Modifier.isAbstract(hub.getModifiers()) ? new CremaConstructorAccessor(target, declaringClass, parameterTypes) : null;
            result.add(ReflectionObjectFactory.newConstructor(RuntimeDynamicAccessMetadata.unmodifiableEmptyMetadata(), declaringClass, parameterTypes,
                            exceptionTypes(method, parsed.pool(), type), method.getFlags() & JVM_RECOGNIZED_METHOD_MODIFIERS, signature(method, parsed.pool()),
                            data(method, ParserNames.RuntimeVisibleAnnotations), data(method, ParserNames.RuntimeVisibleParameterAnnotations), accessor,
                            method.getAttribute(MethodParametersAttribute.NAME, MethodParametersAttribute.class), null, ReflectionObjectFactory.CLASS_FILE_LAYER_ID));
        }
        return result.toArray(new Constructor<?>[0]);
    }

    /**
     * Returns an accessor that invokes a method or constructor of an image class through the
     * interpreter, for an executable that the image registered for queries only. Returns null if the
     * interpreter does not know the executable.
     */
    static Object accessor(Executable executable) {
        DynamicHub hub = DynamicHub.fromClass(executable.getDeclaringClass());
        InterpreterResolvedObjectType type = eligibleType(hub);
        if (type == null) {
            return null;
        }
        Class<?>[] parameterTypes = executable.getParameterTypes();
        Symbol<Name> name = executable instanceof Constructor<?> ? ParserNames._init_ : SymbolsSupport.getNames().lookup(executable.getName());
        if (name == null) {
            return null;
        }
        InterpreterResolvedJavaMethod[] declared = type.getAllDeclaredMethods();
        if (declared == null) {
            return null;
        }
        for (InterpreterResolvedJavaMethod candidate : declared) {
            if (candidate.getSymbolicName() == name && matches(candidate, executable, parameterTypes)) {
                if (!invocable(candidate)) {
                    return null;
                }
                if (executable instanceof Constructor<?>) {
                    return Modifier.isAbstract(hub.getModifiers()) ? null : new CremaConstructorAccessor(candidate, executable.getDeclaringClass(), parameterTypes);
                }
                return new CremaMethodAccessor(candidate, executable.getDeclaringClass(), parameterTypes, false);
            }
        }
        return null;
    }

    /**
     * Whether the interpreter can run an invocation of a method: it has compiled code, or a body from
     * the class file. An abstract method is selected on the receiver.
     */
    private static boolean invocable(InterpreterResolvedJavaMethod method, ParserMethod classFileMethod) {
        /* The interpreter loads the body on the first invocation, so listing stays lazy. */
        return method != null && (method.isAbstract() || InterpreterToVM.canInvoke(method) || classFileMethod.getAttribute(CodeAttribute.NAME) != null);
    }

    private static boolean invocable(InterpreterResolvedJavaMethod method) {
        if (method == null) {
            return false;
        }
        return method.isAbstract() || InterpreterToVM.canInvoke(method) || ClassFileMethodBodies.load(method);
    }

    private static boolean matches(InterpreterResolvedJavaMethod candidate, Executable executable, Class<?>[] parameterTypes) {
        var signature = candidate.getSignature();
        if (signature.getParameterCount(false) != parameterTypes.length) {
            return false;
        }
        for (int i = 0; i < parameterTypes.length; i++) {
            if (!signature.getParameterType(i, null).getName().equals(parameterTypes[i].descriptorString())) {
                return false;
            }
        }
        return !(executable instanceof Method method) || signature.getReturnType(null).getName().equals(method.getReturnType().descriptorString());
    }

    private static InterpreterResolvedJavaMethod declaredMethod(InterpreterResolvedObjectType type, ParserMethod method) {
        InterpreterResolvedJavaMethod[] declared = type.getAllDeclaredMethods();
        if (declared != null) {
            for (InterpreterResolvedJavaMethod candidate : declared) {
                if (candidate.getSymbolicName() == method.getName() && candidate.getSymbolicSignature() == method.getSignature()) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static InterpreterResolvedJavaField storedField(InterpreterResolvedObjectType type, ParserField field) {
        InterpreterResolvedJavaField[] declared = type.getDeclaredFields();
        if (declared != null) {
            for (InterpreterResolvedJavaField candidate : declared) {
                if (candidate.getSymbolicName() == field.getName() && candidate.isStatic() == Modifier.isStatic(field.getFlags()) &&
                                candidate.getType().getName().equals(field.getType().toString())) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static boolean hasStorage(InterpreterResolvedJavaField field) {
        int offset = field.getOffset();
        return field.isStatic() ? offset >= 0 && field.getInstalledLayerNum() != MultiLayeredImageSingleton.LAYER_NUM_UNINSTALLED : offset > 0;
    }

    private static Class<?>[] parameterTypes(Symbol<Type>[] signature, InterpreterResolvedJavaType accessingClass) {
        Class<?>[] result = new Class<?>[SignatureSymbols.parameterCount(signature)];
        for (int i = 0; i < result.length; i++) {
            result[i] = resolve(SignatureSymbols.parameterType(signature, i), accessingClass);
        }
        return result;
    }

    /** Resolves a type that a member names. Like a JVM, throws a linkage error if it is missing. */
    private static Class<?> resolve(Symbol<Type> type, InterpreterResolvedJavaType accessingClass) {
        return CremaSupport.singleton().resolveOrThrow(type, accessingClass);
    }

    private static Class<?>[] exceptionTypes(ParserMethod method, InterpreterConstantPool pool, InterpreterResolvedObjectType type) {
        ExceptionsAttribute exceptions = method.getAttribute(ExceptionsAttribute.NAME, ExceptionsAttribute.class);
        if (exceptions == null || exceptions.entryCount() == 0) {
            return new Class<?>[0];
        }
        Class<?>[] result = new Class<?>[exceptions.entryCount()];
        for (int i = 0; i < result.length; i++) {
            result[i] = resolve(SymbolsSupport.getTypes().fromClassNameEntry(pool.className(exceptions.entryAt(i))), type);
        }
        return result;
    }

    private static String signature(AttributedElement element, InterpreterConstantPool pool) {
        SignatureAttribute signature = element.getAttribute(SignatureAttribute.NAME, SignatureAttribute.class);
        return signature == null ? null : pool.utf8At(signature.getSignatureIndex(), "signature").toString();
    }

    private static byte[] data(AttributedElement element, Symbol<Name> name) {
        Attribute attribute = element.getAttribute(name);
        return attribute == null ? null : Arrays.copyOf(attribute.getData(), attribute.getData().length);
    }
}
