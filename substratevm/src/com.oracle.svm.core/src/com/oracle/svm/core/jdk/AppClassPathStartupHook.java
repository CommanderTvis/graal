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

import com.oracle.svm.guest.staging.jdk.RuntimeSupport;
import com.oracle.svm.shared.util.SubstrateUtil;

/// Appends the class path of the run to the application class loader, which starts without one in an
/// image. With run-time class loading, the application then loads the classes that the image does not
/// contain from the same files as on a JVM.
public final class AppClassPathStartupHook implements RuntimeSupport.Hook {
    @Override
    public void execute(boolean isFirstIsolate) {
        String classPath = System.getProperty("java.class.path");
        if (classPath == null || classPath.isEmpty()) {
            return;
        }
        var appClassLoader = SubstrateUtil.cast(Target_jdk_internal_loader_ClassLoaders.appClassLoader(), Target_jdk_internal_loader_ClassLoaders_AppClassLoader.class);
        for (String element : classPath.split(File.pathSeparator)) {
            if (!element.isEmpty()) {
                appClassLoader.appendToClassPathForInstrumentation(element);
            }
        }
    }
}
