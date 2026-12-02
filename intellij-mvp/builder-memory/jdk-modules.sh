#!/bin/bash
# Measures what preserving JDK modules costs the builder, against reading JDK method bodies from class files at run time.
# The program is the reproducer of ../rcl-repro, which uses Swing and data transfer, built with run-time class loading.
# usage: jdk-modules.sh <variant> [--sample SECONDS]   (build the reproducer with ../rcl-repro/build.sh first)
# Variants:
#   base     -H:Preserve=module=java.base,module=java.management, as the IDE image
#   desktop  base, java.desktop and java.datatransfer
#   more     desktop and further modules that the IDE uses
#   bodies   base with -H:+JDKBodiesFromClassFile (GRAALVM_HOME_OVERRIDE must name a GraalVM with it)
set -eu
here=$(cd "$(dirname "$0")" && pwd)
variant=$1; shift
base="module=java.base,module=java.management"
case $variant in
    base) preserve=(-H:Preserve=$base) ;;
    desktop) preserve=(-H:Preserve=$base,module=java.desktop,module=java.datatransfer) ;;
    more) preserve=(-H:Preserve=$base,module=java.desktop,module=java.datatransfer,module=java.xml,module=java.logging,module=java.prefs,module=java.naming,module=java.net.http,module=java.sql,module=java.scripting,module=jdk.unsupported,module=jdk.httpserver,module=jdk.zipfs) ;;
    bodies) preserve=(-H:Preserve=$base -H:+JDKBodiesFromClassFile) ;;
    *) echo "unknown variant $variant" >&2; exit 2 ;;
esac
classes=${MEASURE_CLASSES:-$here/../rcl-repro/out/host}
exec python3 "$here/measure.py" "$variant" --xmx "${MEASURE_XMX:-8g}" "$@" -- \
    -H:+UnlockExperimentalVMOptions -H:+RuntimeClassLoading -H:+GraalJITCompileAtRuntime -H:+AllowJRTFileSystem \
    --add-exports=java.desktop/sun.swing=ALL-UNNAMED "${preserve[@]}" \
    -J-Xmn1g -J-XX:+UseCompactObjectHeaders -J-XX:SoftRefLRUPolicyMSPerMB=0 -J-XX:MarkSweepDeadRatio=0 --parallelism=4 \
    -cp "$classes" -o app Main
