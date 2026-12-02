# Run-Time Class Loading Reproducer

A small application whose classes are compiled into a native image with run-time class loading, and a plugin jar that the image loads at run time.
Each class in _plugin/plugin/_ that has a `run()` method is one case, and so is `FromClassPath`.
The `Reflect*` cases and `UnsafeAllocation` use the classes of the image through reflection.
Most cases call methods of _host/lib/_ that the image contains without code, so the image runs their bodies from the class files and Ristretto compiles them when they get hot.

Build the classes, build the image, and compare every case with the JVM:

```shell
./build.sh $JAVA_HOME
mx -p substratevm native-image -H:+UnlockExperimentalVMOptions -H:+RuntimeClassLoading -H:Preserve=module=java.base -H:+GraalJITCompileAtRuntime \
  -H:+AllowJRTFileSystem -H:+JDKBodiesFromClassFile --add-exports=java.desktop/sun.swing=ALL-UNNAMED -cp out/host -o app Main
./run.sh $JAVA_HOME ./app
./run.sh $JAVA_HOME ./app -XX:+JITXComp
```

The `Jdk*` cases use JDK classes of the image, of `java.desktop` and `java.datatransfer`, the way that plugins of the IDE do: they call a method that the image has no code for, directly and through a method handle, make image code call a JDK method through reflection that the image registered for queries only, look one up themselves, and write a private field that only an unreached setter writes and that compiled code reads.
`JdkReflectDenied` checks that reflection denies what a JVM denies.
Without `-H:+JDKBodiesFromClassFile`, all six fail, with and without `-XX:+JITXComp`: `JdkUnreached` and `JdkReflectInvoke` with the two errors that JetBrains Air met in the IDE, and `JdkReflectDenied` because the image reports the members as missing.
_run.sh_ runs the image with `java.home` set to the JDK that it is given, which has to be the one that built the image, and runs both the JVM and the image headless.

Set `CASES` to run some cases only, for example `CASES="HotImage HotPlugin"`.
`HotImage` and `HotPlugin` print the time of each round, so you can compare the code that Ristretto compiles from an image class with the code it compiles from a loaded class.
_extra/_ holds classes that are only on `java.class.path`, and _xt-src/_ holds the `FromClassPath` case, which calls one of them.

## JBR API Cases

The `Jbr*` cases use the JBR API of JetBrains Runtime the way that the IDE does: a client, here the small one in _host/com/jetbrains/_, which follows the bootstrap protocol of JetBrains' `jbr-api` library, asks `java.base` for a service, and the JBR API generates proxy classes at run time (`Lookup.defineHiddenClass`) that call into `java.desktop`.
`JbrDecorations` and `JbrWindow` use `WindowDecorations`, whose Java side is that of JBR's `java.awt.Window`. `JbrWindow` sets a custom title bar on a frame and a dialog, which reaches the platform peer through the internal service `Window.CustomTitleBarPeer`; it needs a display, so _run.sh_ skips it unless on macOS or with `DISPLAY` set (`xvfb-run -a ./run.sh …` on Linux).
`JbrStatic` uses `ReproDesktop`, which the registry binds to static methods of `sun.swing`, which the cases export to the class path, so the proxy calls it directly, and of `sun.awt`, which it calls through `invokedynamic`.
`JbrCallback` passes objects of the plugin and of the image into the JDK, which calls them back through proxies of a JDK interface, as the listeners of some JBR services are called.
`JbrFromImage` uses the API from code of the image, and `JbrDenied` checks that a plugin still cannot reach the backend of the JBR API or the targets of its proxies.
See _../WINDOW_DECORATIONS.md_ for what `WindowDecorations` needs on macOS.

A JDK with the JBR API built in, such as the one of _labs-openjdk/_ on macOS, needs nothing more; `JbrStatic` and `JbrCallback` are then skipped, since only the registry of this reproducer, whose version is `repro`, has `ReproDesktop` and `ReproCallbacks`.
On a stock JDK, _build.sh_ runs _jbr/patch.sh_, which compiles the JBR API from the sources in `JBR_SRC` (by default _labs-openjdk/_) into _out/jbr/java.base_, with `lookupIn`, the change of JBR to `JavaLangInvokeAccess`, and the registry _jbr/base/META-INF/_.
It also grafts the custom title bar part of JBR's `java.awt.Window` onto the `Window.java` of the JDK, and adds _jbr/desktop/sun/awt/ReproTitleBarPeer.java_, which stands in for `CPlatformWindow.updateCustomTitleBar` of macOS.
_run.sh_ gives the JVM the result with `--patch-module`, and with the exports of JBR's `java.base`, `exports com.jetbrains.exported` and `opens com.jetbrains.bootstrap`.
These are plumbing for a JDK without the JBR API, not module access that the JBR API needs beyond a JVM.
The image gets the same from its build:

```shell
JBR_SRC=<JetBrains Runtime checkout, branch jbr25> ./build.sh $JAVA_HOME
mx -p substratevm native-image -H:+UnlockExperimentalVMOptions -H:+RuntimeClassLoading -H:Preserve=module=java.base,module=java.desktop -H:+GraalJITCompileAtRuntime \
  -H:+AllowJRTFileSystem --add-exports=java.desktop/sun.swing=ALL-UNNAMED \
  -J--patch-module=java.base=out/jbr/java.base -J--patch-module=java.desktop=out/jbr/java.desktop -J--add-exports=java.base/com.jetbrains.exported=java.desktop \
  --add-exports=java.base/com.jetbrains.exported=ALL-UNNAMED,java.desktop --add-opens=java.base/com.jetbrains.bootstrap=ALL-UNNAMED -cp out/host -o app Main
```

The image keeps the `--patch-module` locations of its build. An image that preserves `java.desktop`, as above, does not need them at run time.
One built with `-H:+JDKBodiesFromClassFile` and only `java.base` preserved, as at the top of this page, runs the bodies of the patched `Window` from those locations, so _out/jbr_ has to stay where it was; without it, `WindowDecorations` is not available.

What failed on Linux before the fixes of this fork, with the image built as at the top of this page plus the JBR options above, one stage after another:

1. The build stopped with `IOException: Is a directory`: a module patched with `--patch-module` lists its directories as resources.
2. The JBR API initialized and defined its proxies, but `JbrStatic` ended with `InternalError: should not get here` from `ModulePatcher$PatchedModuleReader`, loading a boot class that the patch lacks, and the `WindowDecorations` cases with `IllegalAccessError` from `Window$WindowDecorations` to `Window$CustomTitleBar#assertSupported`: the bodies and nest members of the patched `Window` came from `lib/modules` of `java.home`, not from the patch.
3. The `WindowDecorations` cases ended with `IllegalAccessError` from `Window$CustomTitleBarPeer` to `com.jetbrains.exported.JBRApi`: the image dropped `java.desktop` from `--add-exports=java.base/com.jetbrains.exported=ALL-UNNAMED,java.desktop`.

All four are faults of `--patch-module` and option handling, which a JDK with the JBR API built in does not reach; the failure that made _launch.py_ disable the JBR API was not reproduced on Linux.
