# Licensing Basis for the NIK AWT/Swing Port

This document records why this fork may combine GraalVM with AWT/Swing support from Liberica Native Image Kit (NIK), where the sources come from, and which obligations remain.
It is an engineering summary of the license texts, written with an AI assistant.
Facts were checked on November 29, 2026.

## Sources

| Source | Used for | Location |
|---|---|---|
| GraalVM | Base of this fork | [oracle/graal](https://github.com/oracle/graal), branch `master`, starting at commit `aad1849331b` |
| NIK 25.0.5.1+1 source archive | Ported code | [BellSoft download](https://download.bell-sw.com/vm/25.0.5.1/bellsoft-liberica-vm-openjdk25.0.5.1+6-25.0.5.1+1-src.tar.gz), also a [GitHub release asset](https://github.com/bell-sw/LibericaNIK/releases/download/25.0.5.1+1-25.0.5.1+6/bellsoft-liberica-vm-openjdk25.0.5.1+6-25.0.5.1+1-src.tar.gz) |
| labsjdk CE 25.0.5.1+2-jvmci-25.7-b28 | JDK used to build, including static AWT libraries | [graalvm/labs-openjdk](https://github.com/graalvm/labs-openjdk/releases/tag/jvmci-25.7-b28) |

Both NIK downloads have the SHA-1 checksum `550b5cf16eb6ba2f08df9c26ab27783022d9397f`.
The _bell-sw/LibericaNIK_ repository itself contains only a README, so the archive is the source of the ported code.
The archive has no Git history.
The ported parts were identified by comparing the _graal/_ directory of the archive with the upstream tag `graal-25.0.5.0.3`, and its _openjdk-sources/_ directory with the `src.zip` of labsjdk.

## What Permits the Fork

### GraalVM

The root _LICENSE_ file places GraalVM Community Edition as a whole under GNU General Public License version 2 (GPLv2) with the "Classpath" Exception.
Individual suites have their own licenses, listed in _README.md_: for example, _substratevm_ uses GPLv2 with the Classpath Exception, and _sdk_ and _truffle_ use the Universal Permissive License.
GPLv2 allows copying (section 1), modification and distribution of modified versions under GPLv2 (section 2), and distribution of binaries together with the corresponding source (section 3).

### NIK

The _graal/LICENSE_ and _graal/substratevm/LICENSE_ files in the NIK archive are identical to the files in this repository.
The ported NIK files carry file headers that place them under GPLv2 only, with the Classpath Exception.
The [Liberica NIK End User License Agreement](https://bell-sw.com/liberica_nik_eula/) states:

> Liberica Native Image Kit is copyrighted software based on OpenJDK and GraalVM and is 100% Open Source Software.
> Notwithstanding anything to the contrary stated in this EULA, installation or use of Open Source Software shall be subject to the following license terms in its applicable version and the Terms and Conditions of Open Source Software License and Third Party Licenses which prevail over this EULA:

The listed terms are [GPLv2 with the Classpath Exception](https://openjdk.java.net/legal/gplv2+ce.html), the [GraalVM license](https://github.com/oracle/graal/blob/master/LICENSE), and the [BellSoft third-party licenses](https://bell-sw.com/third_party_licenses/).
This fork uses NIK source code only and does not redistribute NIK binaries.

### The Classpath Exception

The exception, as reproduced in _substratevm/LICENSE_, reads:

> As a special exception, the copyright holders of this library give you permission to link this library with independent modules to produce an executable, regardless of the license terms of these independent modules, and to copy and distribute the resulting executable under terms of your choice, provided that you also meet, for each linked independent module, the terms and conditions of the license of that module.

It covers linking.
It does not relax the GPLv2 terms for the library code itself, so changes to GPLv2 files stay under GPLv2.

## Ported and Derived Code

All paths are relative to _substratevm/src/_.

| File in this fork | Origin | License of the origin |
|---|---|---|
| _com.oracle.svm.core/.../core/jdk/JavaAWTSubstitutions.java_ | NIK file of the same name (macOS and Linux parts), and the NIK JDK patch to `sun.awt.FontConfiguration` (macOS and Windows) rewritten as a substitution | GPLv2 with Classpath Exception |
| _com.oracle.svm.core/.../core/jdk/EmbeddedFontConfiguration.java_ | New code that replaces `sun.awt.FontPropertiesLoader` from the NIK JDK | GPLv2 with Classpath Exception |
| _com.oracle.svm.core/.../core/DarwinMainRunLoop.java_ | Reworked from the NIK changes to `JavaMainWrapper` | GPLv2 with Classpath Exception |
| _com.oracle.svm.native.darwin/src/foundation.c_ | Adapted from the NIK change, which is adapted from the JDK launcher (_java_md_macosx.m_) | GPLv2 with Classpath Exception |
| _com.oracle.svm.hosted/.../hosted/jdk/JNIRegistrationAwt.java_ and _jniRegistration/_ | NIK files of the same names, adapted to current upstream APIs | GPLv2 with Classpath Exception |
| _JavaMainWrapper.java_, _NativeLibraries.java_, _JNILibraryLinkagePlan.java_, _JNIRegistrationAWTSupport.java_ | Changes to upstream files, partly modeled on NIK behavior | GPLv2 with Classpath Exception |
| _com.oracle.svm.core.genscavenge/.../genscavenge/parallel/ParallelGC.java_ | NIK file of the same name (parallel GC), adapted to current upstream APIs and extended: worker setup, allocation buffers carved from shared chunks, parallel marking and reference fix-up for the compacting old generation, no deferred chunk release | GPLv2 with Classpath Exception |
| _com.oracle.svm.core.genscavenge/.../genscavenge/parallel/ChunkQueue.java_ | NIK file of the same name, adapted to current upstream APIs | GPLv2 with Classpath Exception |
| _com.oracle.svm.core.genscavenge/.../genscavenge/ObjectPromoter.java_ | Parallel copying and allocation reworked from the NIK changes to `Space` | GPLv2 with Classpath Exception |
| _com.oracle.svm.core.genscavenge/.../genscavenge/ObjectHeaderImpl.java_, _com.oracle.svm.core/.../core/hub/LayoutEncoding.java_ | Atomic forwarding and size from a header snapshot, reworked from the NIK changes to the same files | GPLv2 with Classpath Exception |
| _GCImpl.java_, _HeapImpl.java_, _CompactingOldGeneration.java_, _compacting/ObjectMoveInfo.java_, _compacting/ObjectFixupVisitor.java_, _Space.java_, _YoungGeneration.java_, _GreyToBlackObjectVisitor.java_, _ReferenceObjectProcessing.java_, _SerialGCOptions.java_, _SerialGCPerfData.java_ (all in _com.oracle.svm.core.genscavenge_), _SubstrateOptions.java_, _GCOptionValue.java_, _NativeGCOptions.java_, _IdentityHashCodeSupport.java_, _VMErrorSubstitutions.java_ | Changes to upstream files for the parallel GC, partly modeled on the NIK changes to the same files | GPLv2 with Classpath Exception |

The parallel GC of NIK was identified the same way: the _parallel/_ package and the changes to the _com.oracle.svm.core.genscavenge_ and _com.oracle.svm.core_ projects.
JavaFX support from NIK is not ported.
The Linux and Windows parts are compiled and checked against the classes of the labsjdk for those platforms, but have not been run there.
Add a row to this table with each newly ported file.

## Obligations

### Publishing This Fork

- Keep existing copyright and license headers unaltered, and keep the _LICENSE_ and third-party license files.
- Publish changes under the license of the files they modify.
- GPLv2 section 2(a) requires modified files to carry prominent notices stating that they were changed, and the date of the change.
- Provide the corresponding source with any binary that you distribute (GPLv2 section 3).

### Distributing Applications Built With This Fork

On macOS, this fork links the JDK AWT libraries statically, so their code becomes part of each executable.
The Oracle-authored native files in those libraries carry the Classpath Exception, which allows the application to keep its own license.
The bundled third-party components keep their own licenses, which still apply to the executable.
The authoritative texts are in the _legal/java.desktop/_ and _legal/java.base/_ directories of the JDK used for the build.
Ship the relevant notices with the application, in particular:

- FreeType offers the FreeType License or GPLv2. The FreeType License requires a credit in the documentation. Choosing plain GPLv2 would not include the Classpath Exception.
- The Independent JPEG Group license requires binary distributions to state that "this software is based in part on the work of the Independent JPEG Group".
- HarfBuzz, Little CMS, GIFLIB, libpng, and the color management code have their own notice requirements.

The executable also embeds _lib/fontconfig.bfc_ from the JDK.
On macOS, the JDK file _lib/shaders.metallib_ is copied next to the executable.

## Trademarks

The licenses above do not grant trademark rights.
BellSoft claims "BellSoft" and "Liberica" as trademarks, and Oracle owns trademarks such as "Java" and "GraalVM".
Use these names only to describe origin and compatibility.
Do not present builds of this fork as products of Oracle or BellSoft.

## Open Points

- Modified upstream files do not yet carry the change notices of GPLv2 section 2(a). The Git history records the changes, but a notice in each file is the literal reading of the license.
- New files written for this fork reuse the Oracle copyright header that the repository style requires. Oracle did not write them, so the copyright holder in those headers needs a decision.
- NIK files name Oracle as the copyright holder in their headers. Ported headers are preserved as they are.
- Contributing this work upstream requires the Oracle Contributor Agreement, which covers only code that the contributor has the right to contribute. Do not assume that it covers code taken from NIK.
