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

/**
 * Classes of the image that {@link RuntimeClassLoadingAotAccessTest} uses from classes that it loads
 * at run time. The image itself uses each of them less than the loaded classes do, and nothing
 * registers them for reflection.
 */
public final class RuntimeClassLoadingAotFixtures {
    private RuntimeClassLoadingAotFixtures() {
    }

    /** Small enough that the image inlines every call of it. */
    public static final class InlinedOnly {
        private InlinedOnly() {
        }

        public static int twice(int value) {
            return value * 2;
        }
    }

    /** The image writes these fields but never reads them. */
    public static final class FieldHolder {
        public static String label = "aot";

        public int counter;

        public FieldHolder(int counter) {
            this.counter = counter;
        }
    }

    /** Nothing in the image extends this class. */
    public abstract static class AbstractBase {
        protected final int seed;

        protected AbstractBase(int seed) {
            this.seed = seed;
        }

        public abstract int compute();

        public int twiceComputed() {
            return 2 * compute();
        }
    }

    /** The image creates this class only with its constructor. */
    public static final class Created {
        private final String origin;

        public Created(String origin) {
            this.origin = origin;
        }

        public String origin() {
            return origin;
        }
    }
}
