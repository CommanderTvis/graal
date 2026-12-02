# Cut and Changed Parts

Every part of IntelliJ IDEA that the native image does not have, or has in a changed form.

## Bundled Plugins

### In the Native Image

The executable has the minimal set of plugins: Java, Java IDE Customization, JSON, Markdown, Web Browser (JCEF), Performance Testing, and the plugins that they depend on.
No other bundled plugin is in it, including Kotlin, Git, Maven, and Gradle.

| Plugin | What the scenarios verified in the executable, with the same results as on a JVM | What was not checked |
|---|---|---|
| Java | A project gets a JDK as its SDK and indexes it, highlighting finds no errors in a correct file, _Go to Declaration_ opens a JDK source, completion offers the 92 same items, and inspections report the same errors and warnings | Compiling, running, debugging, refactoring, project creation, and everything else |
| Markdown | The preview of a Markdown file renders a heading, a paragraph, and a table, with the same text as on a JVM | Editing, export, diagrams, and everything else. |
| Web Browser (JCEF) | It starts its server process and shows the Markdown preview | Every other web view |
| Performance Testing | It runs the scenarios | Its other commands |
| JSON and the other plugins of the set | They load | Their features |

### On a JVM

The rest of this section describes the IDE on a JVM, with all classes in one class loader, which is how the native image loads them.

The distribution bundles 61 plugins besides the platform.

| State | Plugins | Meaning |
|---|---|---|
| Checked | 4 | Loads, and a scenario observed something that the plugin does |
| Loads, not checked | 57 | Listed as loaded, and the scenario logged no severe errors. Whether its features work is unknown |

### Checked

| Plugin | What was observed | What was not checked |
|---|---|---|
| Kotlin | Its indexes are built when the project opens, and _Comment with Line Comment_ changes a _.kt_ file. The comment action alone would not prove that this plugin served it | Highlighting, completion, navigation, refactoring, compilation, and running |
| Performance Testing | It runs the scenario script that opens files, edits, saves, and exits | Its other commands |
| Markdown and Web Browser (JCEF), with the minimal set | The preview of a Markdown file renders its text | Everything else, and JCEF with all plugins loaded |

### Loads, Not Checked

Java is in this list: the sample project has a Java source file, but no Java feature was exercised and no project JDK was verified.

| Area | Plugins |
|---|---|
| Languages and file formats | Java, Groovy, Groovy Live Templates, Groovy Scripting, JavaFX, JSON, YAML, Toml, Properties, Mermaid, Shell Script, HTML Tools, TextMate Bundles, EditorConfig, Natural Languages |
| Build tools and dependencies | Gradle, Gradle for Java, Gradle DSL API, Gradle Declarative Support, Compose Multiplatform, Maven, Artifacts Repository Search, Aether Dependency Resolver, Eclipse Interoperability |
| Version control | Git, GitHub, GitLab, Modal Commit Interface |
| Running, testing, and terminal | JUnit, TestNG, Test Runner, Code Coverage for Java, Services View, Terminal |
| Java tools | Java IDE Customization, Java Bytecode Decompiler, Bytecode Viewer, Java Internationalization |
| Editing and navigation | Navbar, Recent Files, Structure View, Structural Search, TODO Comments, Bookmarks Manager |
| Keymaps | Eclipse Keymap, NetBeans Keymap, Visual Studio Keymap |
| Other | Configuration Script, Copyright, DevKit Runtime, Library Modules: Misc, Grid Core, Images, WebP, MCP Server, Agent Client Protocol, IDE Features Trainer |

### Modules That Do Not Load

The following modules are excluded in the distribution as shipped too, because the open-source distribution lacks something they depend on.

| Module | Missing dependency |
|---|---|
| `intellij.xml.langInjection.xpath` | Plugin `XPathView` |
| `intellij.compose.ide.plugin.resources.android` | Plugin `org.jetbrains.android` |
| `intellij.gradle.java.groovy.ml` | Plugin `com.intellij.completion.ml.ranking` |
| `intellij.kotlin.completion.ml` | Plugin `com.intellij.completion.ml.ranking` |
| `intellij.groovy.ant` | Plugin `AntSupport` |
| `intellij.sh.python` | Plugin `com.intellij.modules.python` |
| `intellij.vcs.github.tracker` | Plugin `com.intellij.tasks` |

### Plugins That You Install

They load only in an image that is built with `--crema`.
There `launch.py --plugin` installs one, it gets a class loader of its own, and Project Crema interprets its classes and compiles the hot methods just in time.
The sample plugin and Key Promoter X load, and their first scripted runs report no error.
With an existing configuration, the image fails to create the error reporter that Key Promoter X names, after an error that the IDE also logs on a JVM.
JetBrains Air loads in the image of the platform alone and logs two errors on its first start.

| Cut in that image | Why | Effect |
|---|---|---|
| Compiled code for methods of the IDE and its libraries that nothing in the image uses | Compiling all of them needs more memory to build than the build machine has | They are interpreted from the jars, and the hot ones are compiled just in time |
| Methods of the JDK that nothing uses | The VM reads method bodies from the jars of the application only. The image preserves _java.base_ and _java.management_ | A plugin that calls one of another module ends the process |
| Reflective invocation of methods of the IDE that are not registered | Only constructors are registered for all classes that loaded code can use | `MissingReflectionRegistrationError` |
| Reports of missing registrations | The mode that reports them rejects classes that the JDK defines for method handles | A missing registration looks like a missing class or member |

## Other Cut and Changed Parts

| Part | Why | Effect for the user | Since |
|---|---|---|---|
| Parts of JetBrains Runtime (JBR) | Only its AWT and Swing (_java.desktop_) and the JBR API are ported, to the _labs-openjdk/_ submodule. Its HotSpot changes and most of its _java.base_ changes are not | No enhanced class redefinition, no `Jstack` or `SystemUtils` services, and no JBR file system behavior. On stock labsjdk, no JBR feature is available | M0 |
| HarfBuzz text shaping through the foreign function API (`sun.font.layout.ffm`) | Its downcalls, upcalls, and symbol lookups are not registered in an image | None seen: the image shapes through JNI and produced the same glyphs as the JVM. The property has no effect | M0 |
| JBR API in a native executable without run-time class loading | Its registry resources and the classes it looks up by name are not registered, and it defines proxy classes at run time. An image with run-time class loading has it, see [WindowDecorations in the Native Image](WINDOW_DECORATIONS.md); that is checked on Linux only | `JBR.isAvailable()` is false, so code that uses the JBR API takes its fallback | M0 |
| Vulkan classes of _java.desktop_ on macOS | JBR compiles a class that refers to classes it leaves out, which breaks an image that preserves the module | None on macOS, where JBR has no Vulkan rendering | M0 |
| Update checks, data sharing prompt, and settings import | The harness must not touch installed IDEs or send data | No update notifications and no import of existing settings | M0 |
| Duplicate classes between jars (81 class names differ between two jars of the distribution) | One class loader holds one version of a class; the core platform's jars come first | None seen so far. The affected jars include Kotlin compiler, ASM, JAXB, and Compose libraries | M1 |
| First-start tour of the user interface (`ide.experimental.ui.onboarding=false`) | Its modal dialog blocks the harness | No tour in harness runs | M1 |
| Per-plugin class loaders of bundled plugins (`idea.force.use.core.classloader`) | Bundled plugins are compiled ahead of time into one class loader | Bundled plugins cannot be unloaded. For plugins that you install, see [Plugins That You Install](#plugins-that-you-install) | M1 |
| IntelliJ's system class loader (`com.intellij.util.lang.PathClassLoader`) and the runtime module repository | Classes come from the image | None known | M1 |
| `LWCToolkit.invokeAndWait(Runnable, Component, boolean, int)` | The overload exists only in JetBrains Runtime | In an IDE built from _intellij/_, the macOS system menu uses the OpenJDK method, which neither processes events nor times out. The downloaded distribution logs an exception instead | M1 |
| IntelliJ's multi-routing file system provider and `-Xbootclasspath/a:nio-fs.jar` | A native image has a fixed default file system provider; the jar is on the class path instead | None seen with a local project | M1 |
| Plugin marketplace (`idea.plugins.host` points at an unreachable address) and an isolated `user.home` | The harness must not send data or write outside its build directory | No marketplace in harness runs; settings that live in your home directory are not seen | M1 |
| Project trust prompt (`idea.trust.all.projects`) | The harness only opens its own sample project | Every project is trusted. Do not open untrusted projects with this setup | M1 |
| Most bundled plugins, in the native image (`--plugins minimal`) | A first image has to fit into the memory of the build machine | Only Java, JSON, Performance Testing, and their dependencies. Temporary, until an image with them builds | M3 |
| IntelliJ's `ijent` file system provider, in the native image | The image captures installed providers while it is built, and this one cannot be captured | Expected: no access to remote file systems, such as those of containers | M3 |
| Build options that netty and SQLite carry, in the native image | netty initializes classes at build time, which captures the loggers of the IDE. The SQLite options name a class that the jar lacks | netty initializes at run time. SQLite may fail at run time; not checked | M3 |
| Missing reflection, resource, and JNI registrations, in the native image | The traced runs cover only what they did | A warning at run time, and the feature that needed the registration may fail | M3 |
| Properties of debug agents, in the native image | The JDK method that reads them ends the process in an image | The IDE cannot tell whether a debugger is attached to it | M3 |
| Classes that no traced run used, in the native image | Registering every class of the IDE needs more memory to build than the build machine has. Services, actions, listeners, classes of settings and extension points, the classes of the macOS menu, and the classes that plugin descriptors name for extensions are registered; an image of the platform alone leaves out actions and extensions | A feature can report an error or fail when you use it for the first time | M4 |
| Advice about the Java runtime and its code cache, in the native image | An executable has no runtime to switch to or to configure | Those two notifications never appear | M4 |
| The jar of a class (`PathManager.getJarForClass`), in the native image | Classes of an image have no class files. The build records the jar of each class instead | The IDE finds its files in the application bundle. Running or compiling a project is not verified | M4 |
| The file system of a project JDK, in the native image | The JDK loads it from the _jrt-fs.jar_ of that JDK, and an image cannot load classes. The built-in one reads the module image of the JDK instead | Works with the JDKs of version 25 that were tried. A JDK with another format of its module image is expected not to work | M4 |
| A self-contained executable | AWT reads files of the JDK, and the IDE cannot derive its home from its classes | The executable needs the application bundle and the patched JDK, which the harness passes as `idea.home.path` and `java.home` | M3 |
| JVM options of the distribution, in the native image | An executable takes only system properties and heap sizes | Garbage collector and compiler settings of the distribution have no effect | M3 |
