#!/usr/bin/env python3
"""Builds the native image of the IDE from an application bundle and the metadata of traced runs."""

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

sys.dont_write_bytecode = True
import launch  # noqa: E402

FEATURES = Path(__file__).resolve().parent / "feature"
# Registrations that traced runs miss, such as those of the first moments of the startup.
METADATA = Path(__file__).resolve().parent / "metadata"
# The internals of the image builder that the features use.
FEATURE_EXPORTS = ("org.graalvm.nativeimage.builder/com.oracle.svm.core.jdk.buildtimeinit=ALL-UNNAMED",)


# Run-time class loading (Project Crema), so that a plugin that is not in the image loads into it. A method that the build finds unused is not in the image, and a loaded class may call any method, so the
# image preserves what such classes need.
CREMA = (
    "-H:+RuntimeClassLoading",
    # Whole modules of the JDK: loaded classes may call anything in them, and so does the IDE through method handles, whose
    # target Crema cannot call where the build compiled no code for it. java.desktop and java.datatransfer are compiled too:
    # interpreting their bodies from class files instead made the first window about 120 ms later.
    "-H:Preserve=module=java.base,module=java.management,module=java.desktop,module=java.datatransfer",
    # Methods of the other JDK classes of the image that the image has no code for run the bodies of the class files of
    # java.home, and reflection reads their members from there, so that a plugin can use any member of them.
    "-H:+JDKBodiesFromClassFile",
    # What the compiler of Kotlin makes the classes of a plugin call.
    "-H:Preserve=" + ",".join(f"package={name}" for name in ("kotlin", "kotlin.jvm.internal", "kotlin.coroutines",
                                                             "kotlin.coroutines.intrinsics", "kotlin.coroutines.jvm.internal")),
    # Parts of the platform API that most plugins call, including methods that the IDE itself never calls.
    "-H:Preserve=" + ",".join(f"package={name}" for name in (
        "com.intellij.openapi.actionSystem", "com.intellij.openapi.diagnostic", "com.intellij.openapi.startup")),
)


# Build options that jars carry and that the image cannot take, as pairs of jar and resource patterns.
EXCLUDED_CONFIGURATIONS = (
    # Names a feature class that the jar does not contain.
    (r".*/intellij\.ide\.startup\.importSettings\.jar", r"META-INF/native-image/org\.xerial/sqlite-jdbc/.*"),
    # Initialize netty at build time, which puts the loggers of the IDE into the image heap.
    (r".*/intellij\.libraries\.netty\..*\.jar", r"META-INF/native-image/io\.netty/.*"),
    (r".*/intellij\.libraries\.grpc\.netty\.shaded\.jar", r"META-INF/native-image/io\.grpc\.netty\.shaded\.io\.netty/.*"),
)


def excluded_configurations() -> list[str]:
    return [argument for jar, resource in EXCLUDED_CONFIGURATIONS for argument in ("--exclude-config", jar, resource)]


def feature_classes(options: argparse.Namespace) -> Path:
    return options.output.resolve().parent / "feature-classes"


def compile_features(options: argparse.Namespace) -> None:
    """Compiles the build features of feature/ with the compiler that native-image comes with."""
    sources = [str(source) for source in sorted(FEATURES.rglob("*.java"))]
    # Without resolving: bin/native-image is a link into another directory.
    javac = options.native_image.absolute().parent / "javac"
    builder = javac.parent.parent / "lib" / "svm" / "builder"
    modules = ["--module-path", str(builder), "--add-modules", "org.graalvm.nativeimage,org.graalvm.nativeimage.builder"]
    exports = [argument for export in FEATURE_EXPORTS for argument in ("--add-exports", export)]
    subprocess.run([str(javac), *modules, *exports, "-d", str(feature_classes(options)), *sources], check=True)


def without_predefined_classes(directory: Path, copy: Path) -> Path:
    """A copy of a metadata directory without the classes that the tracing agent recorded as predefined, which an image
    with run-time class loading excludes."""
    copy.mkdir(parents=True, exist_ok=True)
    shutil.copy(directory / "reachability-metadata.json", copy)
    return copy


def arguments(options: argparse.Namespace) -> list[str]:
    app = options.app.resolve()
    classpath, _, _ = launch.single_loader_layout(app, options.plugins)
    module_access = [a for a in launch.jvm_options(app, "native") if a.startswith(("--add-opens=", "--add-exports="))]
    directories = [METADATA, *options.metadata]
    if options.crema:
        directories = [without_predefined_classes(directory, options.output.resolve().parent / "metadata" / str(index))
                       for index, directory in enumerate(directories)]
    metadata = [f"-H:ConfigurationFileDirectories={d.resolve()}" for d in directories]
    return [
        "-cp", os.pathsep.join([*classpath, str(feature_classes(options))]),
        *module_access,
        *excluded_configurations(),
        "-H:+UnlockExperimentalVMOptions",
        # A missing registration is reported and the program goes on, so that one run names many. With run-time class
        # loading, this mode rejects classes that the JDK defines for its method handles, so such an image does without it.
        *([] if options.crema else ["-H:ThrowMissingRegistrationErrors=", "-H:MissingRegistrationReportingMode=Warn"]),
        "--features=ideamvp.IdeResourcesFeature,ideamvp.IdeFileSystemsFeature,ideamvp.IdeCallbacksFeature,ideamvp.IdeClassLocationsFeature",
        # The IDE reads the classes of a project JDK through the jrt file system.
        "-H:+AllowJRTFileSystem",
        # The builder is set to need little memory, at the cost of time in garbage collection. Its live data has to fit into
        # the old generation, which by default may take only two thirds of the heap, because the young one takes the rest.
        "-J-Xmn1g",
        "-J-XX:+UseCompactObjectHeaders",
        "-J-XX:+UseStringDeduplication",
        # Frees caches at a full collection instead of keeping them for a time.
        "-J-XX:SoftRefLRUPolicyMSPerMB=0",
        # A full collection otherwise leaves some of the dead objects in place, up to a twentieth of the heap.
        "-J-XX:MarkSweepDeadRatio=0",
        # How much live data each phase of the build leaves, to tell what the memory limit has to be.
        f"-J-Xlog:gc:file={options.output.resolve().parent / 'builder-gc.log'}",
        *(f"-J--add-exports={export}" for export in FEATURE_EXPORTS),
        *metadata,
        f"--gc={options.gc}",
        "-H:+AddAllCharsets",
        "-H:+ReportExceptionStackTraces",
        "--enable-url-protocols=http,https,jar",
        "--enable-native-access=ALL-UNNAMED",
        "--no-fallback",
        f"-J-Xmx{options.builder_memory}",
        f"--parallelism={options.parallelism}",
        *(CREMA if options.crema else ()),
        # The features have more to do for an image with run-time class loading.
        *(["-J-Dideamvp.runtimeClassLoading=true", "-J--add-opens=java.base/java.nio.file.spi=ALL-UNNAMED"] if options.crema else []),
        # Without a just-in-time compiler, the classes that are loaded at run time would only be interpreted.
        *(["-H:+GraalJITCompileAtRuntime"] if options.crema and not options.no_jit else []),
        # The platform alone registers no actions and extensions beyond what traced runs recorded, to need less memory.
        *(["-J-Dideamvp.registerExtensions=false"] if options.plugins == "core" else []),
        *options.build_option,
        "-o", str(options.output.resolve()),
        launch.product(app)["launch"][0]["mainClass"],
    ]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native-image", type=Path, required=True, help="the native-image command of this repository's build")
    parser.add_argument("--app", type=Path, required=True, help="application bundle to compile")
    parser.add_argument("--plugins", choices=["all", "minimal", "core"], default="minimal")
    parser.add_argument("--metadata", type=Path, action="append", default=[], help="reachability metadata directory, may be repeated")
    parser.add_argument("--output", type=Path, default=launch.IMAGE)
    parser.add_argument("--builder-memory", default="16g")
    parser.add_argument("--gc", choices=["parallel", "serial"], default="parallel", help="garbage collector of the image")
    parser.add_argument("--parallelism", type=int, default=6)
    parser.add_argument("--crema", action="store_true", help="include run-time class loading, for plugins that are not in the image")
    parser.add_argument("--no-jit", action="store_true", help="with --crema, only interpret the classes that are loaded at run time")
    parser.add_argument("--build-option", action="append", default=[], help="additional native-image option, may be repeated")
    parser.add_argument("--print", action="store_true", help="print the arguments instead of building")
    options = parser.parse_args()
    full = [str(options.native_image), *arguments(options)]
    if options.print:
        print("\n".join(full))
        return
    options.output.parent.mkdir(parents=True, exist_ok=True)
    marker = options.output.parent / launch.CREMA_MARKER
    if options.crema:
        marker.touch()
    else:
        marker.unlink(missing_ok=True)
    compile_features(options)
    # native-image writes its argument and temporary files relative to the current directory.
    os.chdir(options.output.parent)
    os.execv(full[0], full)


if __name__ == "__main__":
    main()
