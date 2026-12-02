#!/usr/bin/env python3
"""Compiles sample-plugin/ against the jars of the IDE into a plugin directory under <build>/sample-plugin."""

import argparse
import os
import shutil
import subprocess
import tempfile
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
BUILD = Path(os.environ.get("INTELLIJ_MVP_BUILD", Path.home() / "TereditorProjects" / "intellij-mvp-build"))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app", type=Path, default=BUILD / "built" / "IntelliJ IDEA OSS.app", help="application bundle to compile against")
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"), help="JDK whose javac compiles the plugin")
    parser.add_argument("--output", type=Path, default=BUILD / "sample-plugin" / "hello")
    options = parser.parse_args()
    if options.java_home is None:
        parser.error("set JAVA_HOME or pass --java-home")
    source = HERE / "sample-plugin"
    classpath = os.pathsep.join(str(jar) for jar in sorted((options.app / "Contents" / "lib").rglob("*.jar")))
    shutil.rmtree(options.output, ignore_errors=True)
    (options.output / "lib").mkdir(parents=True)
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run([str(Path(options.java_home) / "bin" / "javac"), "-proc:none", "-d", classes, "-cp", classpath,
                        *map(str, sorted((source / "src").rglob("*.java")))], check=True)
        with zipfile.ZipFile(options.output / "lib" / "hello.jar", "w") as archive:
            archive.write(source / "META-INF" / "plugin.xml", "META-INF/plugin.xml")
            for compiled in sorted(Path(classes).rglob("*.class")):
                archive.write(compiled, compiled.relative_to(classes).as_posix())
    print(options.output)


if __name__ == "__main__":
    main()
