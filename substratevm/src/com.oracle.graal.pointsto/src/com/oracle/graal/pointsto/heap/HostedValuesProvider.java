/*
 * Copyright (c) 2024, 2024, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.graal.pointsto.heap;

import com.oracle.graal.pointsto.heap.value.ValueSupplier;
import com.oracle.graal.pointsto.util.AnalysisError;
import com.oracle.graal.pointsto.meta.AnalysisField;
import com.oracle.graal.pointsto.meta.AnalysisMetaAccess;
import com.oracle.graal.pointsto.meta.AnalysisUniverse;
import com.oracle.svm.util.GuestAccess;

import jdk.vm.ci.meta.JavaConstant;
import jdk.vm.ci.meta.JavaKind;

public class HostedValuesProvider {
    protected final AnalysisMetaAccess metaAccess;
    protected final AnalysisUniverse universe;

    public HostedValuesProvider(AnalysisMetaAccess metaAccess, AnalysisUniverse universe) {
        this.metaAccess = metaAccess;
        this.universe = universe;
    }

    public ValueSupplier<JavaConstant> readFieldValue(AnalysisField field, JavaConstant receiver) {
        return ValueSupplier.eagerValue(doReadValue(field, receiver));
    }

    /**
     * Marks an instance field value of an image heap object that is not available yet. It is
     * stored in place of a {@link ValueSupplier} that would hold the field and the receiver, which
     * the image heap can supply again when the value is needed, see
     * {@link #readInstanceFieldValue} and {@link #bindUnavailableFieldValue}.
     */
    public static final ValueSupplier<JavaConstant> UNAVAILABLE_FIELD_VALUE = new ValueSupplier<>() {
        @Override
        public boolean isAvailable() {
            throw AnalysisError.shouldNotReachHere("The value of the field must be bound to its receiver first.");
        }

        @Override
        public JavaConstant get() {
            throw AnalysisError.shouldNotReachHere("The value of the field must be bound to its receiver first.");
        }

        @Override
        public String toString() {
            return "unavailable field value";
        }
    };

    /**
     * Like {@link #readFieldValue}, for an instance field of an image heap object, but may return
     * {@link #UNAVAILABLE_FIELD_VALUE} instead of a lazy value. The caller then passes the field
     * and the receiver to {@link #bindUnavailableFieldValue} when it needs the value.
     */
    public ValueSupplier<JavaConstant> readInstanceFieldValue(AnalysisField field, JavaConstant receiver) {
        return readFieldValue(field, receiver);
    }

    /**
     * Returns the lazy value that {@link #readFieldValue} would have returned for a field value
     * that {@link #readInstanceFieldValue} returned as {@link #UNAVAILABLE_FIELD_VALUE}.
     */
    public ValueSupplier<JavaConstant> bindUnavailableFieldValue(AnalysisField field, JavaConstant receiver) {
        throw AnalysisError.shouldNotReachHere("This provider does not return " + UNAVAILABLE_FIELD_VALUE);
    }

    public JavaConstant readFieldValueWithReplacement(AnalysisField field, JavaConstant receiver) {
        return replaceObject(doReadValue(field, receiver));
    }

    private JavaConstant doReadValue(AnalysisField field, JavaConstant receiver) {
        field.beforeFieldValueAccess();
        return interceptHosted(GuestAccess.get().getProviders().getConstantReflection().readFieldValue(field.wrapped, receiver));
    }

    public Integer readArrayLength(JavaConstant array) {
        return GuestAccess.get().getProviders().getConstantReflection().readArrayLength(array);
    }

    public JavaConstant readArrayElement(JavaConstant array, int index) {
        return GuestAccess.get().getProviders().getConstantReflection().readArrayElement(array, index);
    }

    /**
     * Runs all registered object replacers on a constant while preserving already wrapped
     * image-heap constants.
     */
    public JavaConstant replaceObject(JavaConstant value) {
        if (value.equals(JavaConstant.NULL_POINTER)) {
            return JavaConstant.NULL_POINTER;
        }
        if (value instanceof ImageHeapConstant) {
            /* The value is replaced when the object is snapshotted. */
            return value;
        }
        if (value.getJavaKind() == JavaKind.Object) {
            JavaConstant replacedConstant = universe.replaceConstantWithAllReplacers(value);
            if (!replacedConstant.equals(value)) {
                return replacedConstant;
            }
        }
        return value;
    }

    /** Hook to canonicalize a constant for this hosted provider. */
    public JavaConstant canonicalizeConstant(JavaConstant value) {
        return value;
    }

    public JavaConstant forObject(Object object) {
        return GuestAccess.get().getSnippetReflection().forObject(object);
    }

    /**
     * Converts an ordinary object-replacer result to the provider's intermediate constant
     * representation. The result must remain materializable by subsequent legacy replacers. Final
     * provider-specific canonicalization happens after the complete replacer chain.
     */
    public JavaConstant forObjectReplacerResult(Object object) {
        return GuestAccess.get().getSnippetReflection().forObject(object);
    }

    public <T> T asObject(Class<T> type, JavaConstant constant) {
        return GuestAccess.get().getSnippetReflection().asObject(type, constant);
    }

    /** Hook to allow subclasses to intercept hosted constants. */
    public JavaConstant interceptHosted(JavaConstant constant) {
        return constant;
    }
}
