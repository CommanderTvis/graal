#!/bin/bash
# Builds out/jbr/java.base and out/jbr/java.desktop, which add the JBR API and the Java side of WindowDecorations to
# a stock JDK through --patch-module, for the Jbr* cases. See README.md.
# usage: patch.sh <java-home> <jbr-source-root>
# <jbr-source-root> is a checkout of labs-openjdk/ of this fork or of JetBrains Runtime, with the JBR API in
# src/java.base/share/classes/com/jetbrains/.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
java_home=$1
jbr=$(cd "$2" && pwd)
out=$here/../out/jbr
rm -rf "$out" && mkdir -p "$out/jdk" "$out/src" "$out/java.base" "$out/java.desktop"
(cd "$out/jdk" && unzip -q "$java_home/lib/src.zip" java.base/java/lang/invoke/MethodHandleImpl.java \
    java.base/jdk/internal/access/JavaLangInvokeAccess.java java.desktop/java/awt/Window.java)
python3 -I "$here/graft.py" "$jbr" "$out/jdk" "$out/src"
api=$jbr/src/java.base/share/classes/com/jetbrains
"$java_home/bin/javac" -g --patch-module "java.base=$out/src/java.base:$jbr/src/java.base/share/classes" -d "$out/java.base" \
    "$out/src/java.base/java/lang/invoke/MethodHandleImpl.java" "$out/src/java.base/jdk/internal/access/JavaLangInvokeAccess.java" \
    "$api"/exported/*.java "$api"/bootstrap/*.java "$api"/internal/jbrapi/*.java
# javac compiles the module-info.java of the JBR sources too, which a patch cannot change.
rm "$out/java.base/module-info.class"
cp -r "$here/base/META-INF" "$out/java.base/"
# java.desktop reads com.jetbrains.exported, which JBR's java.base exports to every module.
"$java_home/bin/javac" -g --patch-module "java.base=$out/java.base" --add-exports java.base/com.jetbrains.exported=java.desktop \
    --patch-module "java.desktop=$out/src/java.desktop:$here/desktop" -d "$out/java.desktop" \
    "$out/src/java.desktop/java/awt/Window.java" "$here"/desktop/sun/awt/*.java
rm -rf "$out/jdk" "$out/src"
