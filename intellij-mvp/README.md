# IntelliJ IDEA in a Native Image (MVP)

This directory holds the harness for compiling the open-source build of IntelliJ IDEA into a native image with this fork.
The goal of the MVP is a real IDE process: the welcome window, then opening a small project and editing a file.
The core platform and the bundled plugins are compiled ahead of time.
Plugins that you install are to be loaded at run time through run-time class loading (Project Crema) and compiled just in time.
Parts that stand in the way are cut, and every cut is recorded in [CUTS.md](CUTS.md).

## Definition of Done

The MVP is done when the native executable:

- shows the welcome window, opens a small project, and edits a file in it
- loads at least one very simple plugin that is not compiled into the image, and that plugin lives in the type world of the IDE: its classes extend and implement classes that are compiled ahead of time, and the IDE calls them through its extension points and actions
- has the 12 bundled plugins of the minimal set compiled ahead of time, and loads at least one plugin from JetBrains Marketplace without errors, with nothing about that plugin in the build

The second item needs run-time class loading (Project Crema) in the image.
It cannot be cut.
The last two items work, see [Load a Plugin into the Native Image](#load-a-plugin-into-the-native-image).

## Input

The input is the open-source distribution, product code `IC`, version 2026.2.5.1 (build 262.12573.58).
It is not part of this repository.

- Download: _idea-2026.2.5.1-aarch64.dmg_ from the [JetBrains/intellij-community release](https://github.com/JetBrains/intellij-community/releases/tag/idea%2F2026.2.5.1)
- SHA-256: the digest published with the release asset, starting with `ca627802bc2147cd`
- License: Apache License 2.0, distributed under the JetBrains Open-Source Build Terms (_LICENSE.txt_ in the distribution)

Copy the application from the disk image to _\~/TereditorProjects/intellij-mvp-build/dist/_.
Set `INTELLIJ_MVP_BUILD` to use another build directory.

## Sources and Patches

The IntelliJ IDEA sources are the _intellij/_ submodule: [a fork of intellij-community](https://github.com/CommanderTvis/intellij-community), pinned to the tag `idea/2026.2.5.1`, the sources of the input distribution.
Changes to IntelliJ IDEA are commits on the branch `native-image` of that fork, not patch files.
Push that branch before you push a commit here that points to it.

To check out the submodule:

```shell
git submodule update --init --depth 1 intellij
```

## Build IntelliJ IDEA from the Sources

The harness runs the downloaded distribution by default.
A change in _intellij/_ takes effect only in an IDE that you build from these sources.

The build also needs the Android plugin sources inside the submodule, at the same tag.
Git ignores them there.

```shell
cd intellij
git clone --depth 1 --branch idea/2026.2.5.1 https://github.com/JetBrains/android.git android
```

From _intellij/_, build the macOS distribution into the build directory.
The separate home directory keeps the build caches, about 12 GB, away from your own.
The build downloads its own dependencies, including builds of JetBrains Runtime and JCEF.

```shell
BUILD="$HOME/TereditorProjects/intellij-mvp-build"
HOME="$BUILD/home" ./installers.cmd \
  -Dintellij.build.target.os=mac -Dintellij.build.target.arch=aarch64 \
  -Dintellij.build.output.root="$BUILD/out" \
  -Dintellij.build.skip.build.steps=mac_dmg,mac_sit,mac_sign,mac_notarize,cross_platform_dist,sources_archive,maven_artifacts,search_index,non_bundled_plugins,software_bill_of_materials
mkdir -p "$BUILD/built"
ditto -x -k "$BUILD/out/artifacts/ideaIC-262.12573.SNAPSHOT.mac.aarch64.zip" "$BUILD/built"
```

Remove _$BUILD/built_ before you unpack a newer build.
To run the result, pass `--app "$BUILD/built/IntelliJ IDEA OSS.app"` to the harness.

## Build the Patched JDK

The _labs-openjdk/_ submodule is labsjdk at the tag `jvmci-25.7-b28`.
The AWT and Swing sources of JetBrains Runtime (tag `jbr-release-25.0.5.1b508.47`) are applied to it.

From JetBrains Runtime, the port takes _src/java.desktop_, the `com.jetbrains` package and module descriptor of _java.base_, two `lookupIn` accessors in `java.lang.invoke`, parts of _libjava_, and the related files under _make/_ and _jb/_.
The other changes to _java.base_, such as its file system code, and the HotSpot changes are not ported.
The upstream fix 8368882, which JetBrains Runtime does not contain as a commit, needs no reapplication: its version of `CompositeFont` already defers the same font slots.

The build needs Xcode, a boot JDK, and GNU Autoconf 2.69 or later.
To install Autoconf, run `brew install autoconf`.
The build was verified with Autoconf 2.73.
Warnings must not stop the build, because Clang of Xcode 27 reports warnings in unchanged HotSpot files.

```shell
BUILD="$HOME/TereditorProjects/intellij-mvp-build"
git submodule update --init --depth 1 labs-openjdk
mkdir -p "$BUILD/jdk-build"
cd "$BUILD/jdk-build"
bash <repository>/labs-openjdk/configure --with-boot-jdk="$JAVA_HOME" --with-debug-level=release \
  --with-native-debug-symbols=none --with-version-pre= --with-version-build=2 \
  --with-version-opt=jvmci-25.7-b28 --disable-warnings-as-errors
make graal-builder-image
```

Substrate VM looks for the static libraries in a subdirectory, so copy the image and move them:

```shell
cp -R images/graal-builder-jdk "$BUILD/jdk-jbr"
mkdir -p "$BUILD/jdk-jbr/lib/static/darwin-aarch64"
mv "$BUILD"/jdk-jbr/lib/*.a "$BUILD/jdk-jbr/lib/static/darwin-aarch64/"
```

To use the JDK, set `JAVA_HOME` to _$BUILD/jdk-jbr_ for `mx`, or pass it to the harness as `--java-home`.
An incremental JDK build can keep classes whose sources the build no longer includes.
After such a change, remove the module's directory under _jdk/modules_ in the build directory.

## Run on a JVM

Every run keeps its configuration, caches, plugins, and logs under the build directory, away from any installed IDE.

To start the distribution as shipped, on the JDK that builds the image:

```shell
uv run --no-project intellij-mvp/launch.py jvm --java-home "$JAVA_HOME"
```

To start it the way the native image needs it, with every class in one class loader, and open a project:

```shell
uv run --no-project intellij-mvp/launch.py single --java-home "$JAVA_HOME" -- <project-directory> <file>
```

To run the editing scenario, pass `--script intellij-mvp/edit-scenario.ijperf` and a project that contains _notes.txt_ and _src/Greeting.kt_.
The scenario duplicates the first line of _notes.txt_, comments out the second line of _src/Greeting.kt_, saves, and exits.
It uses editor actions rather than typing, because typing fails when the IDE window does not have keyboard focus.

To run the Java scenario, copy _intellij-mvp/sample-java_, because the IDE writes into the project that it opens.
The scenario makes the JDK of the run the SDK of the project, checks that _Main.java_ has no errors, goes to the declaration of a JDK method, completes a method call, and inspects a file with errors.

```shell
cp -R intellij-mvp/sample-java <copy>
uv run --no-project intellij-mvp/launch.py single --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal \
  --java-home "$BUILD/jdk-jbr" --vm-option=-Dcompletion.command.report.dir=<empty-directory> \
  --script intellij-mvp/java-scenario.ijperf -- <copy> <copy>/src/Main.java
```

## Build the Native Image

The steps below use the patched JDK for `mx` and an IDE that you built from the sources.

```shell
BUILD="$HOME/TereditorProjects/intellij-mvp-build"
export JAVA_HOME="$BUILD/jdk-jbr"
mx -p substratevm --native-images=native-image,lib:native-image-agent build
```

Reachability metadata comes from runs on a JVM under the tracing agent.
Do a run that stops at the welcome window, one with the editing scenario, one with the Java scenario, and one with _markdown-scenario.ijperf_, each with its own output directory.
The Markdown scenario leaves the IDE open: stop it after the preview appears.
For the editing scenario:

```shell
AGENT=sdk/mxbuild/darwin-aarch64/libnative-image-agent.dylib.image/libnative-image-agent.dylib
uv run --no-project intellij-mvp/launch.py single --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal \
  --vm-option="-agentpath:$PWD/$AGENT=config-output-dir=$BUILD/metadata/edit,experimental-class-define-support" \
  --script intellij-mvp/edit-scenario.ijperf -- <project-directory>
```

Then build the image:

```shell
uv run --no-project intellij-mvp/build-native.py \
  --native-image "$(mx -p substratevm graalvm-home)/bin/native-image" \
  --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal \
  --metadata "$BUILD/metadata/welcome" --metadata "$BUILD/metadata/edit" --metadata "$BUILD/metadata/java" \
  --metadata "$BUILD/metadata/markdown" \
  --builder-memory 18g --build-option=-Ob
```

On a machine with 12 cores and 24 GB, a build of this set took about 30 minutes, most of it in garbage collection, before the builder was set to leave its live data more of the heap. It was not measured since.
A tool that limits the memory of a terminal can stop it, which shows as exit status 143.
The option `-Ob` makes the build faster at the cost of the speed of the executable.
The image collects garbage with the parallel collector, which shortens pauses with several threads; `--gc=serial` selects the serial one.

The build also uses what the harness holds:

- _intellij-mvp/metadata/_: registrations that traced runs miss
- _intellij-mvp/feature/_: build features and substitutions, such as the registration of services and the reading of the modules of a project JDK

A feature that no run has used can fail in the executable.
To add what a run of the executable reports as missing, pass its output and its _idea.log_ to the collector, then build again:

```shell
uv run --no-project intellij-mvp/collect-metadata.py <output-of-the-run> "$BUILD/run/native/log/idea.log"
```

To run the executable, pass `native` to the harness, with the same application bundle and the patched JDK:

```shell
uv run --no-project intellij-mvp/launch.py native --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal \
  --java-home "$BUILD/jdk-jbr" -- <project-directory>
```

## The Sample Plugin

_sample-plugin/_ is the smallest plugin that the IDE calls through an extension point and an action.
It is no part of the image.

```shell
uv run --no-project intellij-mvp/build-sample-plugin.py --java-home "$BUILD/jdk-jbr"
uv run --no-project intellij-mvp/launch.py single --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal \
  --java-home "$BUILD/jdk-jbr" --plugin "$BUILD/sample-plugin/hello" \
  --script intellij-mvp/plugin-scenario.ijperf -- <project-directory> <project-directory>/src/Main.java
```

The script expects a project with _src/Main.java_, such as a copy of _sample-java/_.
In _idea.log_, the extension and the action each say which class loader loaded them and which class of the IDE they implement or extend.
This was verified on a JVM and in the native image below.

### Load a Plugin into the Native Image

This image has the platform and the 12 bundled plugins of the minimal set, with run-time class loading (Project Crema).
Build it with the patched JDK and the metadata of the traced runs; _java2_ is a second run of the Java scenario, and _jcef_ a run with the Markdown preview:

```shell
uv run --no-project intellij-mvp/build-native.py \
  --native-image "$(mx -p substratevm graalvm-home)/bin/native-image" \
  --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal --crema \
  --metadata "$BUILD/metadata/welcome" --metadata "$BUILD/metadata/edit" --metadata "$BUILD/metadata/java" \
  --metadata "$BUILD/metadata/java2" --metadata "$BUILD/metadata/jcef" \
  --output "$BUILD/native-crema/idea" --builder-memory 20g --parallelism 6 \
  --build-option=-Ob --build-option=-H:-PreserveIncludesJNI
```

The build took 26 minutes on a machine with 12 cores and 24 GB, with a peak resident size of 14.6 GiB and 15 GB of live data at its largest.
With `--plugins core` the image has the platform, Structure View, and Performance Testing only, and needs less memory.

Such an image has Graal's just-in-time compiler for the classes that are loaded at run time (`-H:+GraalJITCompileAtRuntime`), which `--no-jit` leaves out.
A hot loop of a test plugin took about 21 ms per pass when interpreted, 0.36 ms when compiled just in time, and 0.21 ms on JetBrains Runtime.

Nothing about a plugin that you install goes into the build.
Then run a plugin in the image, here the sample plugin; `--plugin` takes the directory of any other plugin as well:

```shell
uv run --no-project intellij-mvp/launch.py native --app "$BUILD/built/IntelliJ IDEA OSS.app" --plugins minimal \
  --image "$BUILD/native-crema/idea" --java-home "$BUILD/jdk-jbr" --plugin "$BUILD/sample-plugin/hello" \
  --script intellij-mvp/plugin-scenario.ijperf -- <project-directory> <project-directory>/src/Main.java
```

With `--vm-option=-XX:+TraceClassLoading`, the output shows the classes of the plugin as loaded at run time by its `PluginClassLoader`.

Two plugins from JetBrains Marketplace were tried:

- Key Promoter X 2026.1.2 loads, and a script that opens a Java file, duplicates a line, reformats, saves, and exits reports no error.
  Its tool window and notifications were not looked at.
  With an existing configuration, the image fails to create the error reporter that the plugin names, see [Compare the Start with the JVM](#compare-the-start-with-the-jvm).
- JetBrains Air 262.8665.562 loads in the image with the 12 plugins.
  A check from inside the IDE opens its window and its agents page, closes the editors, which makes it build its prompt, and opens a file by a double-click in the project tree, without errors.
  The agents page lists no catalog, as on JetBrains Runtime in the same check.
  Features that need an account were not tried.
  This needs the whole modules `java.desktop` and `java.datatransfer` of the JDK in the image, which _build-native.py_ preserves.

### What the VM Does for Loaded Classes

A class that is loaded at run time may use what a JVM would let it use.
With `-H:+RuntimeClassLoading`, the fork's Substrate VM therefore does the following:

- Compiles every used method that such a class can call, also where all calls in the image were inlined.
- Keeps the public and protected fields of used classes, all fields of used classes of the application, and the constructors of used abstract classes.
- Registers the public constructors that it compiles for reflection.
- Gives the application class loader the `java.class.path` of the run, so that classes that are not in the image load from the jars of the IDE.

- Interprets a method that has no code in the image from the class file in its jar, for classes of the application that the image does not substitute. The hot ones are compiled just in time.
- Does the same for the JDK classes of the image, from the _lib/modules_ file of `java.home`, with `-H:+JDKBodiesFromClassFile`, which `build-native.py` does not pass yet: it was verified with the reproducer, not with the IDE image. Reflection over these classes reads the members that the image did not register from there, with the access checks of a JVM. The image keeps all fields of these classes and a checksum of each class file: with another JDK in `java.home`, such a method throws `NoSuchMethodError` that names the cause.

A method of the JDK that nothing uses is still missing, outside the modules that the image preserves.

### Memory of the Build

The builder is set to need little memory at the cost of time in garbage collection: a young generation of 1 GB, so that live data can take the rest of the heap, and no dead objects left in place by full collections.
The fork's builder also creates the objects that read a field or an array element of the image heap only when something asks for the value.
Together with that collector option, this left 17% less live data on a small program.
In this fork, the builder by default keeps the graphs of methods in temporary files and releases debug information early, see [builder-memory/README.md](builder-memory/README.md).
The log of collections is _builder-gc.log_ next to the executable.

## Compare the Start with the JVM

```shell
uv run intellij-mvp/bench-startup.py
```

Measure on AC power only; the script stops on battery power.
The script starts the IDE that you built from the sources on its bundled JetBrains Runtime, with the class loaders and options of the distribution, and the native image, in turns.
With `--plugin` and `--script`, each start installs a plugin, opens a copy of the sample project, and runs a Performance Testing script before the memory reading.
With `--milestone`, it also reports how long after the launch the IDE logs a line, such as one of a plugin.
Both load the plugins of the minimal set; the script prints how the loaded plugins and excluded modules of the two differ.
Without a script, each opens the welcome window with the splash screen disabled. Each starts with an existing configuration, and the first run of each is discarded.

Only images that can load a plugin at run time are listed here.
Results are from a machine with 12 cores and 24 GB, with other applications running.
Both loaded the same plugins and excluded the same modules.

Starts that open the sample project, run a short editing script, and read the memory 60 seconds after the first window, with the 12 bundled plugins, as the median of 3 runs:

| Setup | Runtime | First window | Air library loaded | Footprint | Peak footprint | Resident size |
|---|---|---|---|---|---|---|
| Without Air | JetBrains Runtime | 838 ms | | 988 MB | 1248 MB | 1255 MB |
| Without Air | Native image | 328 ms | | 428 MB | 739 MB | 1007 MB |
| With JetBrains Air | JetBrains Runtime | 893 ms | 1360 ms | 1045 MB | 1298 MB | 1350 MB |
| With JetBrains Air | Native image | 609 ms | 959 ms | 594 MB | 907 MB | 1375 MB |

- The native image uses the parallel garbage collector, JetBrains Runtime G1.
- Air adds 57 MB to the footprint on JetBrains Runtime and 166 MB in the image.
- The first start of each setup is discarded.
- The time is until the window appears, which does not tell when it is drawn or responds.
- The JVM runs with the options of the distribution, except that `-da` replaces `-ea`: the image does not check assertions either. It has no class data sharing archive or AOT cache for the classes of the IDE. The image takes only the system properties and heap sizes.
- The image lacks parts of the IDE, see [CUTS.md](CUTS.md).

## Status

| Milestone | State |
|---|---|
| M0: the distribution runs on labsjdk instead of JetBrains Runtime | Done: the welcome window appears |
| M1: one class loader for the bundled plugins | Done: the project opens, indexing finishes, and scripted editor actions in a text file and a Kotlin file are verified on disk. JCEF joined later, and is checked with the minimal set only |
| M2: collect reachability metadata | Done for the welcome window and the editing, Java, and Markdown scenarios, with the minimal set of plugins |
| M3: build the native image | Done with the minimal set of plugins |
| M4: fix or cut failures until the MVP works | In progress. The image with run-time class loading passes the Java, editing, and Markdown scenarios. The fix of a crash on a trackpad gesture over the window is not verified. Features outside the scenarios are not verified, and some fail |
| M5: a simple plugin loads at run time into the type world of the IDE | Done in the image with the minimal set of plugins: the sample plugin loads, and the IDE calls its extension and its action |
| M6: a plugin from JetBrains Marketplace loads without errors into that image | Done with Key Promoter X on its first start; later starts log an error that a JVM does not. JetBrains Air loads in the image with the 12 plugins and opens its windows without errors in a check from inside the IDE; features that need an account were not tried |
