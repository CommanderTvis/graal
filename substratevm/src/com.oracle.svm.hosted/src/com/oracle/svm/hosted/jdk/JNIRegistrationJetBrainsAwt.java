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
package com.oracle.svm.hosted.jdk;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.stream.Stream;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeJNIAccess;

import com.oracle.svm.core.BuildArtifacts;
import com.oracle.svm.core.BuildArtifacts.ArtifactType;
import com.oracle.svm.core.LinkerInvocation;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl.AfterImageWriteAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeImageWriteAccessImpl;
import com.oracle.svm.hosted.jni.JNILibraryLinkagePlan;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.shared.util.ReflectionUtil;

/**
 * JNI registrations for the calls that only the native code of JetBrains Runtime's AWT makes into
 * Java, in addition to those of {@link JNIRegistrationAwt}. Only macOS is covered.
 */
@Platforms(Platform.DARWIN.class)
@AutomaticallyRegisteredFeature
@SuppressWarnings({"unused"})
public class JNIRegistrationJetBrainsAwt implements InternalFeature {

    @Override
    public boolean isInConfiguration(IsInConfigurationAccess access) {
        /* A class that OpenJDK does not have. */
        return access.findClassByName("java.awt.desktop.SystemHotkey") != null;
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        access.registerReachabilityHandler(JNIRegistrationJetBrainsAwt::register, access.findClassByName("java.awt.Toolkit"));
    }

    @Override
    public void beforeImageWrite(BeforeImageWriteAccess access) {
        if (JNILibraryLinkagePlan.singleton().isReachableStaticLibrary("awt")) {
            ((BeforeImageWriteAccessImpl) access).registerLinkerInvocationTransformer(JNIRegistrationJetBrainsAwt::addFrameworks);
        }
    }

    /* The fonts that JetBrains Runtime bundles, with their licenses, which must stay with them. */
    @Override
    public void afterImageWrite(AfterImageWriteAccess access) {
        Path source = Path.of(System.getProperty("java.home"), "lib", "fonts");
        if (!JNILibraryLinkagePlan.singleton().isReachableStaticLibrary("awt") || !Files.isDirectory(source)) {
            return;
        }
        Path target = ((AfterImageWriteAccessImpl) access).getImagePath().resolveSibling("fonts");
        try (Stream<Path> files = Files.list(source)) {
            Files.createDirectories(target);
            for (Path file : files.filter(JNIRegistrationJetBrainsAwt::isFontOrLicense).sorted().toList()) {
                Path copy = target.resolve(file.getFileName().toString());
                Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
                BuildArtifacts.singleton().add(ArtifactType.JDK_LIBRARY, copy);
            }
        } catch (IOException e) {
            throw UserError.abort(e, "Cannot copy the bundled fonts of %s", source);
        }
    }

    private static boolean isFontOrLicense(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".ttf") || name.endsWith(".otf") || name.endsWith("LICENSE.txt");
    }

    /* Frameworks that only JetBrains Runtime's AWT needs. */
    private static LinkerInvocation addFrameworks(LinkerInvocation linkerInvocation) {
        linkerInvocation.addNativeLinkerOption("-Wl,-framework,IOKit");
        linkerInvocation.addNativeLinkerOption("-Wl,-framework,UniformTypeIdentifiers");
        return linkerInvocation;
    }

    private static void register(DuringAnalysisAccess access) {
        Class<?> component = type(access, "java.awt.Component");

        method(access, "java.awt.desktop.SystemHotkey", "onChange");
        /* Reading the system shortcuts, which the JBR API offers, and logging while doing that. */
        fields(access, "java.awt.desktop.SystemHotkey", "ourLog");
        method(access, "java.awt.desktop.SystemHotkeyReader", "add", int.class, String.class, int.class, String.class, String.class);

        /* The native code describes exceptions thrown on the AppKit thread. */
        method(access, "java.lang.Object", "toString");
        method(access, "java.lang.Throwable", "getStackTrace");
        method(access, "java.lang.Throwable", "toString");
        type(access, "java.lang.StackTraceElement");
        type(access, "java.lang.OutOfMemoryError");
        method(access, "java.lang.Runnable", "run");

        method(access, "sun.java2d.SunGraphicsEnvironment", "getDebugScale");
        constructor(access, "java.lang.RuntimeException", String.class);
        constructor(access, "java.lang.NoSuchMethodException", String.class);

        method(access, "javax.swing.RootPaneContainer", "getRootPane");
        method(access, "javax.swing.JComponent", "getClientProperty", Object.class);

        fields(access, "sun.font.GlyphRenderData", "outline", "colorLayers");
        method(access, "sun.font.GlyphRenderData", "setColorLayersList", int.class);
        method(access, "sun.font.GlyphRenderData", "addColorLayers", int.class, int.class, int.class, int.class, type(access, "java.awt.geom.GeneralPath"));
        method(access, "sun.font.GlyphRenderData", "addColorLayers", type(access, "java.awt.geom.GeneralPath"));
        method(access, "sun.font.GlyphRenderData", "addBitmap", double.class, double.class, double.class, double.class, double.class, double.class,
                        int.class, int.class, int.class, int.class, int[].class);
        method(access, "sun.font.CFontManager", "registerFont", String.class, String.class, String.class);

        fields(access, "java.awt.Window", "customTitleBarHitTest");
        method(access, "java.awt.Window", "hasTabbingMode");
        method(access, "java.awt.Window", "internalCustomTitleBarControlsVisible");
        method(access, "java.awt.Window", "internalCustomTitleBarHeight");
        method(access, "java.awt.Window", "internalCustomTitleBarUpdateInsets", float.class, float.class);
        method(access, "java.awt.Window", "isIgnoreMouseEvents");
        method(access, "java.awt.Window", "runMoveTabToNewWindowCallback");
        constructor(access, "java.awt.DisplayMode", int.class, int.class, int.class, int.class, boolean.class);

        method(access, "sun.awt.CGraphicsEnvironment", "_displayReconfiguration", int.class, int.class);
        method(access, "sun.awt.CGraphicsEnvironment", "_displayReconfigurationFinished");

        method(access, "sun.lwawt.macosx.CCursorManager", "resetCurrentCursor");
        method(access, "sun.lwawt.macosx.CInputMethod", "selectRange", int.class, int.class);
        method(access, "sun.lwawt.macosx.CInputMethod", "unmarkText", component);
        method(access, "sun.lwawt.macosx.CPlatformView", "deliverChangeBackingProperties", float.class);
        method(access, "sun.lwawt.macosx.CPlatformWindow", "checkBlockingAndOrder");
        method(access, "sun.lwawt.macosx.CPlatformWindow", "displayChanged", boolean.class);

        method(access, "sun.java2d.metal.MTLLayer", "addStat", int.class, double.class);
        method(access, "sun.java2d.metal.MTLLayer", "countDroppedFrame");
        method(access, "sun.java2d.metal.MTLLayer", "countNewFrame");
        method(access, "sun.java2d.metal.MTLSurfaceData", "dispose", long.class);
    }

    private static Class<?> type(Feature.FeatureAccess access, String className) {
        Class<?> found = access.findClassByName(className);
        if (found == null) {
            throw new IllegalStateException("The JDK lacks the class " + className);
        }
        RuntimeJNIAccess.register(found);
        return found;
    }

    /* Lookups fail the build, so that a change of the JDK does not go unnoticed. */

    private static void method(Feature.FeatureAccess access, String className, String methodName, Class<?>... parameterTypes) {
        Method found = ReflectionUtil.lookupMethod(type(access, className), methodName, parameterTypes);
        RuntimeJNIAccess.register(found);
    }

    private static void constructor(Feature.FeatureAccess access, String className, Class<?>... parameterTypes) {
        RuntimeJNIAccess.register(ReflectionUtil.lookupConstructor(type(access, className), parameterTypes));
    }

    private static void fields(Feature.FeatureAccess access, String className, String... fieldNames) {
        Class<?> declaringClass = type(access, className);
        Arrays.stream(fieldNames).forEach(name -> RuntimeJNIAccess.register(ReflectionUtil.lookupField(declaringClass, name)));
    }
}
