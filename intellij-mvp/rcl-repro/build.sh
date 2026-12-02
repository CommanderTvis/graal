#!/bin/bash
# Compiles the host, the plugin jar and the class-path-only classes into out/.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
javac=$1/bin/javac
jar=$1/bin/jar
out=$here/out
rm -rf "$out" && mkdir -p "$out/host" "$out/plugin" "$out/extra"
"$javac" -d "$out/extra" "$here"/extra/extra/JarMarker.java
"$javac" -g -cp "$out/extra" -d "$out/host" "$here"/host/Main.java "$here"/host/lib/*.java "$here"/host/com/jetbrains/*.java
cp -r "$here/host/META-INF" "$out/host/"
cp "$here/host/lib/data.txt" "$out/host/lib/"
"$javac" -cp "$out/host" -d "$out/extra" "$here"/extra/extra/*.java
cp -r "$here/extra/META-INF" "$out/extra/"
"$javac" -g -cp "$out/host:$out/extra" -d "$out/plugin" "$here"/plugin/plugin/*.java "$here"/xt-src/*.java
"$jar" cf "$out/plugin.jar" -C "$out/plugin" .
# The JBR API for the Jbr* cases, where the JDK lacks it: from the sources in JBR_SRC, by default the labs-openjdk/
# submodule of the fork, see README.md.
jbr_src=${JBR_SRC:-$here/../../labs-openjdk}
if ! "$1/bin/java" --describe-module java.base 2>/dev/null | grep -qx "exports com.jetbrains.exported" &&
        [ -d "$jbr_src/src/java.base/share/classes/com/jetbrains/internal/jbrapi" ]; then
    "$here/jbr/patch.sh" "$1" "$jbr_src"
fi
