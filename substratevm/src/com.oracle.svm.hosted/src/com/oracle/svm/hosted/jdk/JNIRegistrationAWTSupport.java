/*
 * Copyright (c) 2021, 2021, Oracle and/or its affiliates. All rights reserved.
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;

import com.oracle.svm.core.BuildArtifacts;
import com.oracle.svm.core.BuildArtifacts.ArtifactType;
import com.oracle.svm.core.DarwinMainRunLoop;
import com.oracle.svm.core.LinkerInvocation;
import com.oracle.svm.core.feature.InternalFeature;
import com.oracle.svm.core.imagelayer.ImageLayerBuildingSupport;
import com.oracle.svm.core.jdk.EmbeddedFontConfiguration;
import com.oracle.svm.core.jdk.JNIRegistrationUtil;
import com.oracle.svm.core.util.UserError;
import com.oracle.svm.hosted.FeatureImpl.AfterImageWriteAccessImpl;
import com.oracle.svm.hosted.FeatureImpl.BeforeImageWriteAccessImpl;
import com.oracle.svm.hosted.jni.JNILibraryLinkagePlan;
import com.oracle.svm.shared.feature.AutomaticallyRegisteredFeature;
import com.oracle.svm.util.dynamicaccess.JVMCIRuntimeJNIAccess;

import jdk.vm.ci.meta.ResolvedJavaMethod;

@Platforms({Platform.WINDOWS.class, Platform.LINUX.class, Platform.DARWIN.class})
@AutomaticallyRegisteredFeature
public class JNIRegistrationAWTSupport extends JNIRegistrationUtil implements InternalFeature {
    private static final List<String> DARWIN_AWT_FRAMEWORKS = List.of("Accelerate", "AppKit", "ApplicationServices", "AudioToolbox", "Carbon", "Cocoa",
                    "CoreFoundation", "CoreGraphics", "CoreServices", "CoreText", "CoreVideo", "ExceptionHandling", "Foundation", "IOSurface", "JavaRuntimeSupport",
                    "Metal", "OpenGL", "QuartzCore", "Security", "SystemConfiguration");

    private ResolvedJavaMethod systemLoadMethod;
    private boolean headlessJavaDesktopSupportRegistered;

    @Override
    public void duringSetup(DuringSetupAccess access) {
        if ((isDarwin() || isWindows()) && !ImageLayerBuildingSupport.buildingExtensionLayer() && ModuleLayer.boot().findModule("java.desktop").isPresent()) {
            /* A data file: it is in `lib` also on Windows, where the JDK libraries are in `bin`. */
            Path fontConfiguration = Path.of(System.getProperty("java.home"), "lib", "fontconfig.bfc");
            try {
                ImageSingletons.add(EmbeddedFontConfiguration.class, new EmbeddedFontConfiguration(Files.readAllBytes(fontConfiguration)));
            } catch (IOException e) {
                throw UserError.abort(e, "Cannot read the JDK font configuration %s", fontConfiguration);
            }
        }
    }

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        systemLoadMethod = method(access, "java.lang.System", "load", String.class);

        JNIRegistrationSupport registrationSupport = JNIRegistrationSupport.singleton();
        registrationSupport.addLibraryRegistrationHandler(JNIRegistrationAWTSupport::registerLibrarySupport);

        if (isLinux() || isDarwin()) {
            registrationSupport.addLibraryRegistrationHandler(this::registerHeadlessJavaDesktopSupport);
            if (registrationSupport.isPreviousLayerRegisteredLibrary("awt")) {
                registerHeadlessJavaDesktopSupport("awt");
            }
        }

    }

    @Override
    public void afterAnalysis(AfterAnalysisAccess access) {
        super.afterAnalysis(access);
        if (isStaticDarwinAWT()) {
            DarwinMainRunLoop.require();
        }
    }

    @Override
    public void beforeImageWrite(BeforeImageWriteAccess access) {
        if (isStaticDarwinAWT()) {
            ((BeforeImageWriteAccessImpl) access).registerLinkerInvocationTransformer(JNIRegistrationAWTSupport::addDarwinAWTDependencies);
        }
    }

    @Override
    public void afterImageWrite(AfterImageWriteAccess access) {
        if (isStaticDarwinAWT()) {
            Path shaders = Path.of(System.getProperty("java.home"), "lib", "shaders.metallib");
            Path copy = ((AfterImageWriteAccessImpl) access).getImagePath().resolveSibling(shaders.getFileName());
            try {
                Files.copy(shaders, copy, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                throw UserError.abort(e, "Cannot copy the Metal shader library %s", shaders);
            }
            BuildArtifacts.singleton().add(ArtifactType.JDK_LIBRARY, copy);
        }
    }

    private static boolean isStaticDarwinAWT() {
        return isDarwin() && JNILibraryLinkagePlan.singleton().isReachableStaticLibrary("awt");
    }

    /** The system dependencies of the JDK's dynamic AWT libraries, as reported by `otool -L`. */
    private static LinkerInvocation addDarwinAWTDependencies(LinkerInvocation linkerInvocation) {
        /* JavaRuntimeSupport is only a subframework of the deprecated JavaVM framework. */
        linkerInvocation.addNativeLinkerOption("-F/System/Library/Frameworks/JavaVM.framework/Frameworks");
        for (String framework : DARWIN_AWT_FRAMEWORKS) {
            linkerInvocation.addNativeLinkerOption("-Wl,-framework," + framework);
        }
        for (String library : List.of("c++", "iconv", "objc")) {
            linkerInvocation.addNativeLinkerOption("-l" + library);
        }
        return linkerInvocation;
    }

    private static void registerLibrarySupport(String libname) {
        JNIRegistrationSupport registrationSupport = JNIRegistrationSupport.singleton();
        switch (libname) {
            case "awt" -> registerAWTDependencies(registrationSupport);
            case "javaaccessbridge" -> registrationSupport.registerJNILibrary("jawt");
        }
    }

    private static void registerAWTDependencies(JNIRegistrationSupport registrationSupport) {
        if (isLinux()) {
            /* Since `awt` loads either `awt_headless` or `awt_xawt`, we register them both. */
            registrationSupport.registerJNILibrary("awt_headless");
            registrationSupport.registerJNILibrary("awt_xawt");
        } else if (isDarwin()) {
            /*
             * Darwin AWT uses dynamically loaded JDK libraries as on Linux and Windows, but its
             * dependency chain is platform-specific.
             */
            registrationSupport.registerJNILibrary("awt_lwawt");
            registrationSupport.registerJNILibrary("osxapp");
            registrationSupport.registerJNILibrary("javajpeg");
            registrationSupport.registerJNILibrary("lcms");
            registrationSupport.registerJNILibrary("mlib_image");
            registrationSupport.registerJNILibrary("fontmanager");
            registrationSupport.registerJNILibrary("freetype");
        }
    }

    private void registerHeadlessJavaDesktopSupport(String libname) {
        if (!"awt".equals(libname) || headlessJavaDesktopSupportRegistered) {
            return;
        }
        headlessJavaDesktopSupportRegistered = true;
        JVMCIRuntimeJNIAccess.register(systemLoadMethod);
    }
}
