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

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.CRC32;

import com.oracle.svm.core.hub.RuntimeClassLoading;
import com.oracle.svm.core.hub.registry.ClassRegistries;
import com.oracle.svm.core.hub.registry.SVMSymbols;
import com.oracle.svm.core.jdk.JRTSupport;
import com.oracle.svm.core.jdk.RuntimeBootModuleLayerSupport;
import com.oracle.svm.espresso.classfile.ClassfileParser;
import com.oracle.svm.espresso.classfile.ClassfileStream;
import com.oracle.svm.espresso.classfile.ParserKlass;
import com.oracle.svm.espresso.classfile.ParserMethod;
import com.oracle.svm.espresso.classfile.attributes.Attribute;
import com.oracle.svm.espresso.classfile.attributes.CodeAttribute;
import com.oracle.svm.espresso.classfile.attributes.NestMembersAttribute;
import com.oracle.svm.espresso.classfile.descriptors.Name;
import com.oracle.svm.espresso.classfile.descriptors.Symbol;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.interpreter.metadata.CremaMethodAccess;
import com.oracle.svm.interpreter.metadata.InterpreterConstantPool;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedObjectType;
import com.oracle.svm.shared.NeverInline;

import jdk.vm.ci.meta.ExceptionHandler;
import jdk.vm.ci.meta.JavaType;

/// Reads the bodies of methods that the image has no code for from the class files that the
/// application ships, so that classes loaded at run time can call any method of the classes in the
/// image, as they can on a JVM. The interpreter runs such a body.
public final class ClassFileMethodBodies {
    /** A parsed class file of an image class, with the constant pool that its code indexes. */
    record ParsedClass(ParserKlass parsed, InterpreterConstantPool pool) {
    }

    private static final ConcurrentHashMap<InterpreterResolvedObjectType, ParsedClass> CLASSES = new ConcurrentHashMap<>();

    private ClassFileMethodBodies() {
    }

    /** Gives an image-built method its body, if it can have one. Returns whether it has one now. */
    @NeverInline("Slow path of invocations")
    public static boolean load(InterpreterResolvedJavaMethod method) {
        if (method.hasBytecodes()) {
            return true;
        }
        InterpreterResolvedObjectType declaringClass = method.getDeclaringClass();
        if (!method.allowsBodyFromClassFile() || method.isAbstract() || method.isNative()) {
            return false;
        }
        ParsedClass parsedClass = parsedClass(declaringClass);
        if (parsedClass == null) {
            return false;
        }
        for (ParserMethod candidate : parsedClass.parsed().getMethods()) {
            if (candidate.getName() == method.getSymbolicName() && candidate.getSignature() == method.getSymbolicSignature()) {
                CodeAttribute code = (CodeAttribute) candidate.getAttribute(CodeAttribute.NAME);
                if (code == null) {
                    return false;
                }
                publish(method, parsedClass.pool(), code);
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the method that a receiver of a class inherits for a method that its dispatch table
     * knows as abstract only: a table built into the image lacks implementations that nothing in the
     * image uses. Returns the given method if there is no other.
     */
    @NeverInline("Slow path of virtual invocations")
    static InterpreterResolvedJavaMethod implementation(InterpreterResolvedObjectType receiver, InterpreterResolvedJavaMethod method) {
        for (InterpreterResolvedObjectType type = receiver; type != null; type = type.getSuperclass()) {
            InterpreterResolvedJavaMethod found = declaredImplementation(type, method);
            if (found != null) {
                return found;
            }
        }
        for (InterpreterResolvedObjectType type = receiver; type != null; type = type.getSuperclass()) {
            InterpreterResolvedJavaMethod found = defaultImplementation(type.getInterfaces(), method);
            if (found != null) {
                return found;
            }
        }
        return method;
    }

    private static InterpreterResolvedJavaMethod defaultImplementation(InterpreterResolvedObjectType[] interfaces, InterpreterResolvedJavaMethod method) {
        for (InterpreterResolvedObjectType type : interfaces) {
            InterpreterResolvedJavaMethod found = declaredImplementation(type, method);
            if (found == null) {
                found = defaultImplementation(type.getInterfaces(), method);
            }
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static InterpreterResolvedJavaMethod declaredImplementation(InterpreterResolvedObjectType type, InterpreterResolvedJavaMethod method) {
        InterpreterResolvedJavaMethod[] declared = type.getAllDeclaredMethods();
        if (declared != null) {
            for (InterpreterResolvedJavaMethod candidate : declared) {
                if (candidate.getSymbolicName() == method.getSymbolicName() && candidate.getSymbolicSignature() == method.getSymbolicSignature() &&
                                !candidate.isAbstract() && !candidate.isStatic() && !candidate.isPrivate()) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /**
     * Whether the class file of an image class lists {@code memberName} in its {@code NestMembers}
     * attribute. The image keeps no nest members, so the class file decides, as it does on a JVM.
     */
    static boolean listsNestMember(InterpreterResolvedObjectType host, Symbol<Name> memberName) {
        if (!host.allowsBodiesFromClassFile()) {
            return false;
        }
        ParsedClass parsedClass = parsedClass(host);
        if (parsedClass == null) {
            return false;
        }
        for (Attribute attribute : parsedClass.parsed().getAttributes()) {
            if (attribute instanceof NestMembersAttribute members) {
                for (int classIndex : members.getClasses()) {
                    if (parsedClass.pool().className(classIndex) == memberName) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static ParsedClass parsedClass(InterpreterResolvedObjectType type) {
        ParsedClass result = CLASSES.get(type);
        if (result != null) {
            return result;
        }
        Class<?> javaClass = type.getJavaClass();
        String resourceName = javaClass.getName().replace('.', '/') + ".class";
        byte[] bytes;
        if (type.hasJDKClassFile()) {
            bytes = jdkClassFile(type, javaClass, resourceName);
            if (bytes == null) {
                return null;
            }
        } else {
            try (InputStream stream = javaClass.getClassLoader().getResourceAsStream(resourceName)) {
                if (stream == null) {
                    return null;
                }
                bytes = stream.readAllBytes();
            } catch (IOException e) {
                return null;
            }
        }
        ParserKlass parsed;
        try {
            parsed = ClassfileParser.parse(ClassRegistries.getParsingContext(), new ClassfileStream(bytes, null), false, false, null, false, false, false);
        } catch (Exception e) {
            /* A class file that the parser rejects cannot provide bodies. */
            return null;
        }
        result = new ParsedClass(parsed, new RuntimeInterpreterConstantPool(type, parsed));
        /* The same file gives the same version to a thread that parsed it concurrently. */
        type.recordClassFileMajorVersion(result.pool().getMajorVersion());
        ParsedClass previous = CLASSES.putIfAbsent(type, result);
        return previous != null ? previous : result;
    }

    /**
     * Reads the class file of a JDK class from where the boot loader finds it: the
     * {@code --patch-module} locations of its module, then the {@code lib/modules} file of
     * {@code java.home}. Returns null if there is none, or if it is not the file that the image was
     * built from: the fields, methods and constants of the image follow that file.
     */
    private static byte[] jdkClassFile(InterpreterResolvedObjectType type, Class<?> javaClass, String resourceName) {
        String module = javaClass.getModule().getName();
        byte[] bytes = null;
        if (javaClass.getClassLoader() == null) {
            try {
                RuntimeBootModuleLayerSupport.PatchedModuleClass patched = RuntimeBootModuleLayerSupport.loadPatchedModuleBootLoaderClass(module, resourceName);
                bytes = patched == null ? null : patched.bytes();
            } catch (IOException e) {
                return null;
            }
        }
        if (bytes == null) {
            bytes = JRTSupport.readRuntimeImageResource(module, resourceName);
        }
        if (bytes == null) {
            return null;
        }
        CRC32 crc = new CRC32();
        crc.update(bytes);
        if (crc.getValue() != type.getJDKClassFileChecksum()) {
            if (!warnedAboutOtherJDK) {
                warnedAboutOtherJDK = true;
                Log.log().string("The class file of ").string(javaClass.getName()).string(" in java.home ").string(System.getProperty("java.home"))
                                .string(" differs from the one that the image was built from, so its methods that the image has no code for cannot run. Run with the java.home of the JDK that built the image.")
                                .newline();
            }
            return null;
        }
        return bytes;
    }

    private static volatile boolean warnedAboutOtherJDK;

    /**
     * Explains why a method of an image class that the image has no code for cannot run the body of
     * its class file.
     */
    static String whyNoBody(InterpreterResolvedJavaMethod method) {
        InterpreterResolvedObjectType type = method.getDeclaringClass();
        Class<?> javaClass = type.getJavaClass();
        if (!type.allowsBodiesFromClassFile()) {
            if (javaClass.getModule().isNamed() || javaClass.getClassLoader() == null) {
                if (!RuntimeClassLoading.jdkBodiesFromClassFile()) {
                    return "its class is in the named module " + javaClass.getModule().getName() + ", and the image was built without -H:+JDKBodiesFromClassFile";
                }
                return "its class is in the named module " + javaClass.getModule().getName() + ", and the image changes the class or the class has no class file in the JDK";
            }
            return "the image substitutes its class";
        }
        if (method.isChangedByImage()) {
            return "the image substitutes the method";
        }
        if (type.hasJDKClassFile()) {
            if (System.getProperty("java.home") == null) {
                return "java.home is not set, so the class files of the JDK cannot be read";
            }
            if (parsedClass(type) == null) {
                return "the lib/modules file of java.home " + System.getProperty("java.home") + " lacks the class file or has another one than the JDK that built the image";
            }
            return "the class file in java.home has no such method with code";
        }
        return "the class file was not found on the class path of the class loader or has no such method";
    }

    private static synchronized void publish(InterpreterResolvedJavaMethod method, InterpreterConstantPool pool, CodeAttribute code) {
        if (method.hasBytecodes()) {
            return;
        }
        com.oracle.svm.espresso.classfile.ExceptionHandler[] declared = code.getExceptionHandlers();
        ExceptionHandler[] handlers = new ExceptionHandler[declared.length];
        for (int i = 0; i < declared.length; i++) {
            int catchTypeCPI = declared[i].catchTypeCPI();
            JavaType catchType = null;
            if (SVMSymbols.SVMTypes.java_lang_Throwable.equals(declared[i].getCatchType())) {
                catchTypeCPI = 0;
            } else if (catchTypeCPI != 0) {
                catchType = pool.findClassAt(catchTypeCPI);
            }
            handlers[i] = new ExceptionHandler(declared[i].getStartBCI(), declared[i].getEndBCI(), declared[i].getHandlerBCI(), catchTypeCPI, catchType);
        }
        method.publishLoadedBody(pool, code.getMaxLocals(), code.getMaxStack() + 1, code.getOriginalCode().clone(), handlers,
                        CremaMethodAccess.toJVMCI(code.getLineNumberTableAttribute()));
    }
}
