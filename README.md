# GraalVM Fork: Desktop Java and IntelliJ IDEA in Native Image

This is a fork of [GraalVM](https://github.com/oracle/graal) that works toward running a real desktop IDE as a native image.
For GraalVM itself, see the [upstream repository and its README](https://github.com/oracle/graal#readme).

## Goals

1. Port AWT and Swing support from Liberica Native Image Kit (NIK) to GraalVM with run-time class loading (Project Crema).
2. Compile the open-source build of IntelliJ IDEA into a native image.
   The core platform and the bundled plugins are compiled ahead of time.
   Plugins that you install are to be loaded at run time through Project Crema and compiled just in time.

## Status

macOS on AArch64 comes first.

| Area | State |
|---|---|
| AWT and Swing on macOS | Statically linked. A Swing window renders with the Metal pipeline |
| AWT and Swing with run-time class loading | A window created by code loaded at run time was verified, with restrictions on the JDK methods that such code can call |
| AWT and Swing on Linux and Windows | Ported and compiled, never run on those platforms |
| JetBrains Runtime AWT and Swing on macOS | Ported to the _labs-openjdk/_ submodule. IntelliJ IDEA runs on that JDK, and a native Swing window renders with Metal |
| JavaFX | Not ported |
| IntelliJ IDEA on a JVM, set up the way the native image needs it | A project opens and a scripted edit is saved |
| IntelliJ IDEA as a native image | Builds with the platform and the core plugins listed below. A scripted run opens a Java project, highlights, navigates, and completes. Features that no run has used can fail, see [CUTS.md](intellij-mvp/CUTS.md) |
| User-installed plugins at run time | An image with the platform and the core plugins listed below loads Key Promoter X from JetBrains Marketplace and a sample plugin, built without any information about them. Project Crema interprets their classes and compiles the hot methods just in time: a hot loop of a test plugin took 0.36 ms, against 0.21 ms on JetBrains Runtime. A method of the IDE that nothing in the image calls is interpreted from the jars of the IDE. JetBrains Air, a separate external plugin, also loads in the image: a check from inside the IDE opens its window and its agents page and opens a file by a double-click in the project tree without errors. Features that need an account were not tried |

## Startup of IntelliJ IDEA

The core plugins loaded in every profile are Java, Java IDE Customization, Aether Dependency Resolver, Markdown, Web Browser (JCEF), JSON, Terminal, Agent Client Protocol, Structure View, Structural Search, TODO Comments, Test Runner, Library Modules: Misc, and Performance Testing.
JetBrains Air is not part of this core set.
It is installed separately as an external plugin and included only in the With Air profile.

![IntelliJ IDEA start-up on JetBrains Runtime and as a GraalVM native image](intellij-mvp/bench-startup.svg)

| Profile | Runtime | IDE platform | Core-plugin compilation | JetBrains Air (external plugin) | JIT compiler | Garbage collector | First window | First type | Footprint | Peak footprint | Runs |
|---|---|---|---|---|---|---|---:|---:|---:|---:|---:|
| With Air | JetBrains Runtime 25.0.4.1 | JIT-compiled | JIT-compiled | Installed separately; JIT-loaded | HotSpot (C1, C2) | G1 | 879 ± 73 ms | 2279 ± 288 ms | 1119 ± 110 MB | 1234 ± 26 MB | 10 |
| With Air | GraalVM native image | AOT-compiled | AOT-compiled | Installed separately; JIT-loaded | Graal in Substrate VM (Ristretto) | Parallel | 531 ± 506 ms | 1382 ± 518 ms | 717 ± 80 MB | 815 ± 12 MB | 10 |
| Without Air | JetBrains Runtime 25.0.4.1 | JIT-compiled | JIT-compiled | Not installed | HotSpot (C1, C2) | G1 | 805 ± 12 ms | 2070 ± 115 ms | 1139 ± 85 MB | 1214 ± 40 MB | 10 |
| Without Air | GraalVM native image | AOT-compiled | AOT-compiled | Not installed | Graal in Substrate VM (Ristretto) | Parallel | 310 ± 12 ms | 1014 ± 22 ms | 578 ± 77 MB | 715 ± 7 MB | 10 |

- Scenario: open a sample project, open `src/Main.java`, and type one character.
- First window: time from launch until a window is on screen.
- First type: time from launch until the typed character appears in the editor.
- Values are the mean ± standard deviation of 10 measured starts for each runtime and profile on macOS, 12 cores, and 24 GB.
- [Method](intellij-mvp/README.md#compare-the-start-with-the-jvm)

## Try AWT and Swing on macOS

Build Substrate VM as described in the upstream documentation, then build your application:

```shell
mx -p substratevm build
mx -p substratevm native-image -cp <classpath> <main-class>
```

An image that uses AWT needs the files that the build places next to the executable, such as _shaders.metallib_, _libjsound.dylib_, and, with the patched JDK, the _fonts/_ directory.

## Where to Look

- [Licensing basis for the NIK port](NIK_PORT_LICENSING.md): sources, licenses, obligations, and open points
- [IntelliJ IDEA harness](intellij-mvp/README.md): input, how to run it, and milestones
- _intellij/_: submodule with the IntelliJ IDEA sources and the changes to them
- _labs-openjdk/_: submodule with the JDK and the JetBrains Runtime changes to it
- [Cut and changed parts of IntelliJ IDEA](intellij-mvp/CUTS.md)
- [JetBrains Runtime features and the cost of porting them](intellij-mvp/JBR_FEATURES.md), in Russian
- [Agent and contributor notes](AGENTS.md), including the commit layout of this fork

## License

The fork keeps the licenses of the upstream components.
Most of GraalVM, including Substrate VM, is under GNU General Public License version 2 with the Classpath Exception.
See _LICENSE_ and the license files of the individual suites.
