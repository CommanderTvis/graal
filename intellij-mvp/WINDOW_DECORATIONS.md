# WindowDecorations in the Native Image

The IDE merges its toolbar into the title bar of a macOS window only through `JBR.getWindowDecorations()`: `IdeFrameDecorator.isCustomDecorationAvailable` and `MacToolbarFrameHeader` take a fallback when it returns null.
This page lists what the service needs from the JDK and from the image, what was checked on Linux with _rcl-repro/_, and what remains to be checked on a Mac.

The paths below are those of JetBrains Runtime at tag `jbr-release-25.0.5.1b508.47`, which _labs-openjdk/_ ports, read on GitHub because the submodule was not available.
The reproducer was built from branch `jbr25` at `c6b01c5669be`, whose JBR API, `Window.java`, `MethodHandleImpl.java` and `JavaLangInvokeAccess.java` are identical to those of the tag.

## How a Call Reaches the Window

1. `com.jetbrains.JBR` of the client (the IDE's `jbr-api` library) calls `com.jetbrains.exported.JBRApiSupport.bootstrap` of `java.base`.
2. `com.jetbrains.internal.jbrapi.ProxyRepository` reads the registry `META-INF/jbrapi.public` of `java.base`, which binds `com.jetbrains.WindowDecorations` to the private class `java.awt.Window.WindowDecorations` and `WindowDecorations.CustomTitleBar` to `java.awt.Window.CustomTitleBar`.
3. `ProxyGenerator` writes a proxy class with the class-file API and defines it with `Lookup.defineHiddenClass` as a nestmate of the client interface. The proxy calls the private members of `java.desktop` through `invokedynamic`, whose bootstrap method `JBRApiSupport.bootstrapDynamic` returns method handles that a full-privilege lookup (`JavaLangInvokeAccess.lookupIn`) found.
4. Creating the service runs the private constructor of `Window.WindowDecorations`, which initializes `Window.CustomTitleBarPeer`: `JBRApi.internalService()` reads the private registry `META-INF/jbrapi.private` and binds `CustomTitleBarPeer.update` to the platform's static method.
5. `WindowDecorations.setCustomTitleBar(frame, titleBar)` runs `Window.setCustomTitleBar`, which calls `CustomTitleBarPeer.update(peer)`. On macOS, that is `CPlatformWindow.updateCustomTitleBar`, which calls the native `nativeUpdateCustomTitleBar` on the AppKit thread.
6. The native code of `AWTWindow.m` reads the title bar back from `java.awt.Window` through JNI.

## What the Service Needs

| Part | Files | Platform | Status |
| --- | --- | --- | --- |
| JBR API backend | `src/java.base/share/classes/com/jetbrains/exported/{JBRApi,JBRApiSupport}.java`, `src/java.base/share/classes/com/jetbrains/internal/jbrapi/*.java` | All | Linux: compiled against a stock JDK 25 and tested in the image, the JVM and the image agree |
| Full-privilege lookup | `src/java.base/share/classes/jdk/internal/access/JavaLangInvokeAccess.java`, `src/java.base/share/classes/java/lang/invoke/MethodHandleImpl.java` (`lookupIn`) | All | Linux: tested |
| Exports of the backend | `src/java.base/share/classes/module-info.java`: `exports com.jetbrains.exported`, `opens com.jetbrains.bootstrap` | All | Linux: emulated with `--add-exports` and `--add-opens` |
| Registry | `META-INF/jbrapi.public`, `META-INF/jbrapi.private` of `java.base`, written at JDK build time by `make/jdk/src/classes/build/tools/jbrapi/JBRApiPlugin.java` | All | Linux: a registry of the reproducer, written by hand in that format |
| Java side of the title bar | `src/java.desktop/share/classes/java/awt/Window.java`: `WindowDecorations`, `CustomTitleBar`, `CustomTitleBarPeer`, `setCustomTitleBar`, the fields `customTitleBarHitTest`, `pendingCustomTitleBarHitTest`, `customTitleBarHitTestQuery`, and `internalCustomTitleBarHeight`, `internalCustomTitleBarControlsVisible`, `internalCustomTitleBarUpdateInsets` | All | Linux: grafted into a stock `Window.java` and tested headless and on an X server (Xvfb) |
| Hit test from mouse events | `src/java.desktop/share/classes/java/awt/Component.java`: `updateCustomTitleBarHitTest`, called from `dispatchEventImpl` | All | Not tested: the reproducer leaves `Component` unpatched |
| Peer | `src/java.desktop/macosx/classes/sun/lwawt/macosx/CPlatformWindow.java`: `updateCustomTitleBar(ComponentPeer)` with `@JBRApi.Provides("java.awt.Window.CustomTitleBarPeer#update")`, native `nativeUpdateCustomTitleBar(long)` | macOS | Mac only. On Linux, the reproducer binds `sun.awt.ReproTitleBarPeer` instead |
| Native title bar | `src/java.desktop/macosx/native/libawt_lwawt/awt/AWTWindow.m`: `Java_sun_lwawt_macosx_CPlatformWindow_nativeUpdateCustomTitleBar`, `updateCustomTitleBar`, `setUpCustomTitleBar`, `resetCustomTitleBar`, `updateCustomTitleBarInsets`, `areCustomTitleBarNativeActionsAllowed`; header `java_awt_Window_CustomTitleBar.h` generated from the `@Native` constants of `Window.CustomTitleBar` | macOS | Mac only |
| JNI access of the image | `substratevm/src/com.oracle.svm.hosted/src/com/oracle/svm/hosted/jdk/JNIRegistrationJetBrainsAwt.java`: `Window.customTitleBarHitTest`, `internalCustomTitleBarHeight`, `internalCustomTitleBarControlsVisible`, `internalCustomTitleBarUpdateInsets(float, float)`; `JNIRegistrationAwt.java`: `CPlatformWindow.target` | macOS | Registered already; the calls are not checked |

In the image of the IDE, `-H:Preserve=module=java.base,module=java.desktop` (_build-native.py_) keeps the backend, the private members that the proxies call, and the registry resources of `java.base`, which the image includes with the rest of the resources of a preserved module.

## Checklist for a Mac

Run these with the JDK of _labs-openjdk/_, which has the JBR API built in, so _rcl-repro/build.sh_ does not patch anything.

1. [ ] Reproducer, JVM against image, both modes, in a logged-in session so that `JbrWindow` opens windows:

   ```shell
   cd intellij-mvp/rcl-repro && ./build.sh $JAVA_HOME
   mx -p substratevm native-image -H:+UnlockExperimentalVMOptions -H:+RuntimeClassLoading -H:Preserve=module=java.base,module=java.desktop \
     -H:+GraalJITCompileAtRuntime -H:+AllowJRTFileSystem --add-exports=java.desktop/sun.swing=ALL-UNNAMED -cp out/host -o app Main
   CASES="JbrFromImage JbrDecorations JbrStatic JbrCallback JbrDenied JbrWindow" ./run.sh $JAVA_HOME ./app
   CASES="JbrFromImage JbrDecorations JbrStatic JbrCallback JbrDenied JbrWindow" ./run.sh $JAVA_HOME ./app -XX:+JITXComp
   ```

   Expected: `JbrFromImage`, `JbrDecorations`, `JbrDenied`, and `JbrWindow` pass; `JbrStatic` and `JbrCallback` are skipped, because the registry of the JDK has neither `ReproDesktop` nor `ReproCallbacks`.
   `JbrWindow` shows the frame and dialog of the title bar; `repro.titleBar` stays null, because `CPlatformWindow.updateCustomTitleBar` replaces the stand-in.
2. [ ] With `-Djetbrains.runtime.api.verbose=true` on the image, the output has no `Couldn't generate method`, `not eligible`, or `cannot be resolved` for `com.jetbrains.WindowDecorations`.
3. [ ] The IDE: `python3 intellij-mvp/build-native.py --crema …`, then `python3 intellij-mvp/launch.py native`. The main window shows the toolbar in the title bar, as `launch.py jvm` does.
4. [ ] `nativeUpdateCustomTitleBar` and the JNI upcalls: the traffic lights sit in the toolbar (`internalCustomTitleBarUpdateInsets`), dragging the empty part of the toolbar moves the window and a double click zooms it (`customTitleBarHitTest`), and clicking a toolbar button does not move the window.
5. [ ] Full screen and back (`AWTWindow.m` resets and sets up the custom title bar around full screen), and a second project window.
6. [ ] `idea.log` of the native run has no `JBR API` warnings, and `-Djetbrains.runtime.api.enabled=false` on the image restores the separate title strip, so the switch still works as a fallback.
