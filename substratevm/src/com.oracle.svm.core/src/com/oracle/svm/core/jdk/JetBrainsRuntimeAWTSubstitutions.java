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
package com.oracle.svm.core.jdk;

import java.io.File;
import java.util.function.Predicate;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.InjectAccessors;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.annotate.TargetElement;
import com.oracle.svm.shared.util.ReflectionUtil;

/** Substitutions that apply only to an image built from a JDK with JetBrains Runtime's AWT. */
public final class JetBrainsRuntimeAWTSubstitutions {
    /* Windows-only native methods that the static libraries of macOS lack. */
    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.font.FileFontStrike", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_font_FileFontStrike_JetBrains {
        // Checkstyle: stop method name check
        @SuppressWarnings({"static-method", "unused"})
        @Substitute
        @TargetElement(onlyWith = JetBrainsWindowsGlyphMethods.class)
        private long _getGlyphImageFromWindows(String family, int style, int size, int glyphCode, boolean fracMetrics, int rotation, byte charset, int fontDataSize) {
            throw new UnsupportedOperationException();
        }

        @SuppressWarnings({"static-method", "unused"})
        @Substitute
        @TargetElement(onlyWith = JetBrainsWindowsGlyphMethods.class)
        private long _getGlyphImageFromWindowsUsingDirectWrite(String family, int style, int size, int glyphCode, int rotation, int measuringMode, int renderingMode,
                        float clearTypeLevel, float enhancedContrast, float gamma, int pixelGeometry, byte charset) {
            throw new UnsupportedOperationException();
        }
        // Checkstyle: resume method name check
    }

    /* JetBrains Runtime keeps the path of the Metal shader library in another class than OpenJDK. */
    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.awt.CGraphicsEnvironment", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_awt_CGraphicsEnvironment_JetBrains {
        @Alias @InjectAccessors(JavaAWTSubstitutions.MetalShaderLibraryPath.class) //
        @TargetElement(onlyWith = JavaAWTSubstitutions.DeclaresMetalShaderLibraryField.class) //
        private static String mtlShadersLib;
    }

    /*
     * JetBrains Runtime bundles fonts in a directory of the JDK, which a native executable keeps
     * next to it.
     */
    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.font.SunFontManager", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_font_SunFontManager_JetBrains {
        @Alias @InjectAccessors(BundledFontDirectory.class) //
        public static String jreFontDirName;
    }

    @Platforms(Platform.DARWIN.class)
    private static final class BundledFontDirectory {
        @SuppressWarnings("unused")
        static String get() {
            File besideImage = new File(NativeLibraries.getImageDirectory(), "fonts");
            String javaHome = System.getProperty("java.home");
            return besideImage.isDirectory() || javaHome == null ? besideImage.getPath() : javaHome + "/lib/fonts";
        }

        /* The class initializer assigns a path below java.home, which is ignored. */
        @SuppressWarnings("unused")
        static void set(String value) {
        }
    }

    private static final class JetBrainsWindowsGlyphMethods implements Predicate<Class<?>> {
        @Override
        public boolean test(Class<?> originalClass) {
            return ReflectionUtil.lookupMethod(true, originalClass, "_getGlyphImageFromWindowsUsingDirectWrite", String.class, int.class, int.class, int.class, int.class, int.class,
                            int.class, float.class, float.class, float.class, int.class, byte.class) != null;
        }
    }
}
