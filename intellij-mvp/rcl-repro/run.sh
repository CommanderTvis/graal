#!/bin/bash
# Builds the reproducer, runs every case on the JVM and on an image, and compares the outputs.
# usage: run.sh <java-home> <image> [image options...]
set -u
here=$(cd "$(dirname "$0")" && pwd)
java_home=$1; shift
image=$1; shift
out=$here/out
cases=${CASES:-$(cd "$here/plugin/plugin" && grep -l "public String run()" *.java | sed "s/\.java$//" | sort) FromClassPath}
cp=$out/host:$out/extra
# The JDK classes that the Jdk* cases use: the image gets the same module access when it is built, see README.md.
jvm_options="--add-exports=java.desktop/sun.swing=ALL-UNNAMED"
# The JBR API that jbr/patch.sh adds to a stock JDK, with the exports of JBR's java.base. The image has it from its build.
if [ -d "$out/jbr" ]; then
    jvm_options="$jvm_options --patch-module java.base=$out/jbr/java.base --patch-module java.desktop=$out/jbr/java.desktop"
    jvm_options="$jvm_options --add-exports java.base/com.jetbrains.exported=ALL-UNNAMED,java.desktop --add-opens java.base/com.jetbrains.bootstrap=ALL-UNNAMED"
fi
status=0
for c in $cases; do
    # JbrWindow opens windows where it can: on macOS, or with an X server in DISPLAY.
    headless=-Djava.awt.headless=true
    if [ "$c" = JbrWindow ] && { [ -n "${DISPLAY:-}" ] || [ "$(uname)" = Darwin ]; }; then
        headless=
    fi
    expected=$("$java_home/bin/java" $jvm_options $headless -cp "$cp" Main "$out/plugin.jar" "plugin.$c" 2>&1 | grep -v '^Picked up' | grep '^loaded:' | sed -E 's/ [0-9]+:[0-9]+us//g; s/ once:[0-9]+ms//')
    actual=$("$image" "-Djava.class.path=$cp" "-Djava.home=$java_home" $headless "$@" "$out/plugin.jar" "plugin.$c" 2>&1)
    line=$(printf '%s\n' "$actual" | grep '^loaded:' | sed -E 's/ [0-9]+:[0-9]+us//g; s/ once:[0-9]+ms//')
    if [[ "$expected" == *"JBR API unavailable"* ]]; then
        status=1
        echo "FAIL $c: the JVM has no JBR API, so the case shows nothing: '$expected'"
    elif [[ "$expected" == "loaded: skip:"* ]]; then
        echo "SKIP $c: ${expected#loaded: skip: }"
    elif [ -n "$line" ] && [ "$line" = "$expected" ]; then
        echo "PASS $c: $line"
    else
        status=1
        echo "FAIL $c: expected '$expected'"
        printf '%s\n' "$actual" | grep -v '^built in' | head -${FAIL_LINES:-8} | sed 's/^/    /'
    fi
done
exit $status
