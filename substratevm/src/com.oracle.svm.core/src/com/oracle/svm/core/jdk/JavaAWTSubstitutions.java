/*
 * Copyright (c) 2023, 2023, Oracle and/or its affiliates. All rights reserved.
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

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.InjectAccessors;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.annotate.TargetElement;
import com.oracle.svm.shared.util.ReflectionUtil;
import com.oracle.svm.shared.util.SubstrateUtil;

/**
 * Substitutions for AWT, ported from Liberica Native Image Kit. NIK pairs the font configuration
 * part with a patched JDK ({@code sun.awt.FontPropertiesLoader}), which is expressed as
 * substitutions here.
 */
public final class JavaAWTSubstitutions {
    @Platforms({Platform.DARWIN.class, Platform.WINDOWS.class})
    @TargetClass(className = "sun.awt.FontConfiguration", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_awt_FontConfiguration_Embedded {
        @Alias private static boolean isProperties;
        @Alias private File fontConfigFile;
        @Alias private boolean foundOsSpecificFile;

        @Alias
        public static native void loadBinary(InputStream in) throws IOException;

        @Alias
        public static native void loadProperties(InputStream in) throws IOException;

        @Substitute
        private void findFontConfigFile() {
            foundOsSpecificFile = true;
            String userConfigFile = System.getProperty("sun.awt.fontconfig");
            if (userConfigFile != null) {
                fontConfigFile = new File(userConfigFile);
            }
        }

        @SuppressWarnings("static-method")
        @Substitute
        private void readFontConfigFile(File file) {
            try (InputStream in = file != null ? new FileInputStream(file.getPath()) : new ByteArrayInputStream(EmbeddedFontConfiguration.properties())) {
                if (file != null && isProperties) {
                    loadProperties(in);
                } else {
                    loadBinary(in);
                }
            } catch (IOException e) {
                throw new Error("Failed to read the logical font configuration", e);
            }
        }
    }

    /* On Linux, fonts come from fontconfig. Not yet verified on a Linux host. */

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.awt.FontConfiguration", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_awt_FontConfiguration_Linux {
        @Alias protected Target_sun_font_SunFontManager fontManager;

        /* Prevents an attempt to load fonts from java.home. */
        @SuppressWarnings("static-method")
        @Substitute
        public boolean foundOsSpecificFile() {
            return false;
        }

        /* The original method throws if java.home is null. */
        @SuppressWarnings("static-method")
        @Substitute
        private void findFontConfigFile() {
        }

        @Alias
        protected native void setFontConfiguration();
    }

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.font.SunFontManager", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_font_SunFontManager {
    }

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.awt.FcFontManager", onlyWith = DynamicFontconfig.class)
    static final class Target_sun_awt_FcFontManager {
        @Alias
        public synchronized native Target_sun_font_FontConfigManager getFontConfigManager();
    }

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.font.FontConfigManager", innerClass = "FcCompFont", onlyWith = DynamicFontconfig.class)
    static final class Target_sun_font_FontConfigManager_FcCompFont {
    }

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.font.FontConfigManager", onlyWith = DynamicFontconfig.class)
    static final class Target_sun_font_FontConfigManager {
        @Alias
        native Target_sun_font_FontConfigManager_FcCompFont[] loadFontConfig();

        @Alias
        native void populateFontConfig(Target_sun_font_FontConfigManager_FcCompFont[] fcInfo);
    }

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.font.FontUtilities", onlyWith = DynamicFontconfig.class)
    static final class Target_sun_font_FontUtilities {
        @Alias
        public static native boolean debugFonts();
    }

    @Platforms(Platform.LINUX.class)
    @TargetClass(className = "sun.font.FcFontConfiguration", onlyWith = DynamicFontconfig.class)
    static final class Target_sun_font_FcFontConfiguration {
        @Alias private Target_sun_font_FontConfigManager_FcCompFont[] fcCompFonts;

        @Alias
        private native void readFcInfo();

        @Alias
        private native void writeFcInfo();

        @Alias
        private static native void warning(String message);

        /*
         * The original method then installs the fallback fonts shipped with the JDK, which requires
         * java.home. A native executable has no JDK next to it.
         */
        @Substitute
        public synchronized boolean init() {
            if (fcCompFonts != null) {
                return true;
            }
            Target_sun_awt_FontConfiguration_Linux configuration = SubstrateUtil.cast(this, Target_sun_awt_FontConfiguration_Linux.class);
            configuration.setFontConfiguration();
            readFcInfo();
            Target_sun_font_FontConfigManager manager = SubstrateUtil.cast(configuration.fontManager, Target_sun_awt_FcFontManager.class).getFontConfigManager();
            if (fcCompFonts == null) {
                fcCompFonts = manager.loadFontConfig();
                if (fcCompFonts != null) {
                    try {
                        writeFcInfo();
                    } catch (Exception e) {
                        if (Target_sun_font_FontUtilities.debugFonts()) {
                            warning("Exception writing fcInfo " + e);
                        }
                    }
                } else if (Target_sun_font_FontUtilities.debugFonts()) {
                    warning("Failed to get info from libfontconfig");
                }
            } else {
                manager.populateFontConfig(fcCompFonts);
            }
            return fcCompFonts != null;
        }
    }

    /** fontconfig is reached through dlsym, which does not work in a static executable. */
    private static final class DynamicFontconfig implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            return !SubstrateOptions.StaticExecutable.getValue() && new JavaDesktopModuleAvailable().getAsBoolean();
        }
    }

    /* The Metal shader library is a file of the JDK, which a native executable keeps next to it. */

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.java2d.metal.MTLGraphicsConfig", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_java2d_metal_MTLGraphicsConfig {
        @Alias @InjectAccessors(MetalShaderLibraryPath.class) //
        @TargetElement(onlyWith = DeclaresMetalShaderLibraryField.class) //
        private static String mtlShadersLib;
    }

    /** JDKs differ in the class that holds the path of the library. */
    static final class DeclaresMetalShaderLibraryField implements Predicate<Class<?>> {
        @Override
        public boolean test(Class<?> originalClass) {
            return ReflectionUtil.lookupField(true, originalClass, "mtlShadersLib") != null;
        }
    }

    @Platforms(Platform.DARWIN.class)
    static final class MetalShaderLibraryPath {
        @SuppressWarnings("unused")
        static String get() {
            File besideImage = new File(NativeLibraries.getImageDirectory(), "shaders.metallib");
            String javaHome = System.getProperty("java.home");
            return besideImage.exists() || javaHome == null ? besideImage.getPath() : javaHome + "/lib/shaders.metallib";
        }

        /* The class initializer assigns a path below java.home, which is ignored. */
        @SuppressWarnings("unused")
        static void set(String value) {
        }
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.java2d.SurfaceData", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_java2d_SurfaceData {
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.java2d.pipe.Region", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_java2d_pipe_Region {
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "java.awt.Composite", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_java_awt_Composite {
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "java.awt.geom.AffineTransform", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_java_awt_geom_AffineTransform {
    }

    /*
     * The JDK shapes text with HarfBuzz either through the foreign function API or through JNI. Its
     * downcalls, upcalls, and symbol lookups of the former are not registered, so the image always
     * takes the latter.
     */

    @TargetClass(className = "sun.font.SunLayoutEngine", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_font_SunLayoutEngine {
        @Alias @InjectAccessors(ShapeThroughJNI.class) //
        private static boolean useFFM;
    }

    private static final class ShapeThroughJNI {
        @SuppressWarnings("unused")
        static boolean get() {
            return false;
        }

        /* The class initializer assigns a value from a system property, which is ignored. */
        @SuppressWarnings("unused")
        static void set(boolean value) {
        }
    }

    /* The native methods below are declared in Java but missing from the JDK's static libraries. */

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.java2d.loops.TransformBlit", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_java2d_loops_TransformBlit {
        // Checkstyle: stop method name check
        @SuppressWarnings({"static-method", "unused"})
        @Substitute
        public void Transform(Target_sun_java2d_SurfaceData src, Target_sun_java2d_SurfaceData dst, Target_java_awt_Composite comp, Target_sun_java2d_pipe_Region clip,
                        Target_java_awt_geom_AffineTransform at, int hint, int srcx, int srcy, int dstx, int dsty, int width, int height) {
            throw new UnsupportedOperationException();
        }
        // Checkstyle: resume method name check
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.font.FileFontStrike", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_font_FileFontStrike {
        // Checkstyle: stop method name check
        @SuppressWarnings({"static-method", "unused"})
        @Substitute
        @TargetElement(onlyWith = OpenJdkWindowsGlyphMethod.class)
        private long _getGlyphImageFromWindows(String family, int style, int size, int glyphCode, boolean fracMetrics, int fontDataSize) {
            throw new UnsupportedOperationException();
        }
        // Checkstyle: resume method name check
    }

    /** Other JDKs, such as JetBrains Runtime, declare this method with more parameters. */
    private static final class OpenJdkWindowsGlyphMethod implements Predicate<Class<?>> {
        @Override
        public boolean test(Class<?> originalClass) {
            return ReflectionUtil.lookupMethod(true, originalClass, "_getGlyphImageFromWindows", String.class, int.class, int.class, int.class, boolean.class, int.class) != null;
        }
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.font.CStrikeDisposer", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_font_CStrikeDisposer {
        @SuppressWarnings({"static-method", "unused"})
        @Substitute
        private void freeNativeScalerContext(long context) {
            throw new UnsupportedOperationException();
        }
    }

    @Platforms(Platform.DARWIN.class)
    @TargetClass(className = "sun.java2d.metal.MTLSurfaceData", onlyWith = JavaDesktopModuleAvailable.class)
    static final class Target_sun_java2d_metal_MTLSurfaceData {
        @SuppressWarnings({"static-method", "unused"})
        @Substitute
        @TargetElement(onlyWith = OpenJdkFlipBackbufferMethod.class)
        protected boolean initFlipBackbuffer(long data) {
            throw new UnsupportedOperationException();
        }
    }

    /** JetBrains Runtime declares and implements this method with more parameters. */
    private static final class OpenJdkFlipBackbufferMethod implements Predicate<Class<?>> {
        @Override
        public boolean test(Class<?> originalClass) {
            return ReflectionUtil.lookupMethod(true, originalClass, "initFlipBackbuffer", long.class) != null;
        }
    }
}
