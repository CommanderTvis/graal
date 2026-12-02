#!/usr/bin/env python3
"""Launches the open-source IntelliJ IDEA distribution, isolated from any installed IDE.

Modes:
  jvm     the launch described by product-info.json
  single  the core product and bundled plugins with every class in one class loader, which is what a
          native image needs
  native  the native image built by build-native.py, set up like single
"""

import argparse
import json
import os
import shutil
import sys
import zipfile
from pathlib import Path
from xml.etree import ElementTree

BUILD = Path(os.environ.get("INTELLIJ_MVP_BUILD", Path.home() / "TereditorProjects" / "intellij-mvp-build"))
APP = BUILD / "dist" / "IntelliJ IDEA OSS.app"
IMAGE = BUILD / "native" / "idea"
# A file that build-native.py puts next to an image with run-time class loading.
CREMA_MARKER = "run-time-class-loading"
# The plugins of a small image: Java, Markdown with its preview in the embedded browser, what the
# editing scenario needs, and their dependencies.
MINIMAL_PLUGINS = (
    "com.intellij.java",
    "com.intellij.modules.jcef",
    "org.intellij.plugins.markdown",
    "com.intellij.java.ide",
    "com.intellij.modules.json",
    "intellij.java.aetherDependencyResolver.plugin",
    "intellij.libraries.misc.plugin",
    "intellij.structuralSearch.plugin",
    "intellij.structureView.plugin",
    "intellij.testRunner.plugin",
    "intellij.todo.plugin",
    "com.jetbrains.performancePlugin",
    # Agent Client Protocol and Terminal: JetBrains Air shows its catalog of agents only with both.
    "com.intellij.platform.acp",
    "org.jetbrains.plugins.terminal",
)
# The platform alone, with what runs the scripts, for an image that has little room.
CORE_PLUGINS = (
    "com.jetbrains.performancePlugin",
    "intellij.structureView.plugin",
)


def product(app: Path) -> dict:
    return json.loads((app / "Contents" / "Resources" / "product-info.json").read_text())


def application_info_without_essential_plugins(app: Path) -> Path:
    """The IDE does not start without the plugins that its description calls essential, such as Java. A jar with a copy of
    the description that calls none of them essential, to come first on the class path."""
    resource = "idea/IdeaApplicationInfo.xml"
    with zipfile.ZipFile(app / "Contents" / "lib" / "intellij.idea.community.customization.jar") as archive:
        description = archive.read(resource).decode()
    # The distribution build fills these in elsewhere; the copy in the jar is the template.
    description = description.replace("__BUILD_DATE__", "202601010000").replace("IC-__BUILD__", "IC-" + product(app)["buildNumber"])
    description = "".join(line for line in description.splitlines(keepends=True) if "<essential-plugin>" not in line)
    jar = BUILD / "core" / "application-info.jar"
    jar.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(jar, "w") as archive:
        archive.writestr(resource, description)
    return jar


def single_loader_layout(app: Path, selection: str) -> tuple[list[str], list[dict], list[str]]:
    """The class path of the single class loader, the plugins on it, and their directories."""
    contents = app / "Contents"
    info = product(app)
    # The core product (the boot class path plus the modules of the platform itself) comes first,
    # so that its libraries win where a plugin brings its own copy of a class.
    classpath = [str(application_info_without_essential_plugins(app))] if selection == "core" else []
    classpath += [str(contents / "lib" / jar) for jar in info["launch"][0]["bootClassPathJarNames"]]
    # IntelliJ's default file system provider jar, which a JVM would have on the boot class path.
    classpath.append(str(contents / "lib" / "nio-fs.jar"))
    for entry in info["layout"]:
        if entry["kind"] == "productModuleV2":
            classpath += [str(contents / jar) for jar in entry.get("classPath", [])]
    plugins = [entry for entry in info["layout"]
               if entry["kind"] == "plugin" and entry.get("classPath")
               and (selection == "all" or entry["name"] in (CORE_PLUGINS if selection == "core" else MINIMAL_PLUGINS))]
    plugin_dirs = []
    for entry in plugins:
        classpath += [str(contents / jar) for jar in entry["classPath"]]
        plugin_dirs.append(str(contents / Path(entry["classPath"][0]).parent.parent))
    # The content modules of those plugins live in jars of their own.
    for plugin_dir in plugin_dirs:
        classpath += sorted(str(jar) for jar in Path(plugin_dir, "lib", "modules").glob("*.jar"))
    return list(dict.fromkeys(classpath)), plugins, plugin_dirs


def plugin_id(directory: Path) -> str:
    for jar in sorted(directory.glob("lib/*.jar")):
        with zipfile.ZipFile(jar) as archive:
            if "META-INF/plugin.xml" in archive.namelist():
                descriptor = ElementTree.fromstring(archive.read("META-INF/plugin.xml"))
                # The name stands for the identifier of a plugin that has none.
                found = descriptor.findtext("id") or descriptor.findtext("name")
                if found:
                    return found.strip()
    raise SystemExit(f"no plugin with an id in {directory}/lib")


def jvm_options(app: Path, mode: str) -> list[str]:
    """The options of the distribution's own launch."""
    contents = app / "Contents"
    expand = lambda value: value.replace("$APP_PACKAGE", str(app))
    jvm_args = [expand(a) for a in product(app)["launch"][0]["additionalJvmArguments"]]
    vm_options = (contents / "bin" / "idea.vmoptions").read_text().split()
    if mode != "jvm":
        # A native image has neither IntelliJ's system class loader nor its default file system provider.
        dropped = ("-Djava.system.class.loader=", "-Dintellij.platform.runtime.repository.path=", "-Xbootclasspath/a:",
                   "-Djava.nio.file.spi.DefaultFileSystemProvider=")
        jvm_args = [a for a in jvm_args if not a.startswith(dropped)]
        vm_options = [a for a in vm_options if not a.startswith(dropped)]
    return [*vm_options, *jvm_args]


def command(mode: str, java_home: Path, run_dir: Path, app: Path, selection: str, image: Path) -> list[str]:
    options = jvm_options(app, mode)
    isolation = [f"-Didea.{name}.path={run_dir / name}" for name in ("config", "system", "plugins", "log")]
    # No update checks, data sharing prompt, or settings import. The end user agreement is left to the user.
    quiet = ["-Dide.no.platform.update=true", "-Djb.consents.confirmation.enabled=false", "-Didea.initially.ask.config=never",
             # No modal tour of the user interface on the first start, which would block the scenario.
             "-Dide.experimental.ui.onboarding=false",
             # An unreachable plugin repository, so that nothing is looked up on the marketplace.
             "-Didea.plugins.host=http://127.0.0.1:1"]
    # The IDE also writes to directories under the home directory that no idea.*.path property covers.
    isolation.append(f"-Duser.home={run_dir / 'home'}")
    contents = app / "Contents"
    launch = product(app)["launch"][0]

    if mode == "jvm":
        classpath = [str(contents / "lib" / jar) for jar in launch["bootClassPathJarNames"]]
    else:
        classpath, plugins, plugin_dirs = single_loader_layout(app, selection)
        quiet += [
            "-Didea.force.use.core.classloader=true",
            "-Didea.load.plugins.id=" + ",".join(entry["name"] for entry in plugins),
            "-Dplugin.path=" + ",".join(plugin_dirs),
            "-Didea.use.core.classloader.for.plugin.path=true",
            # Only ever opens the sample project of the harness.
            "-Didea.trust.all.projects=true",
        ]
        if selection == "core":
            # Reads the description of the application from the class path, where the copy is.
            quiet.append("-Dintellij.platform.load.app.info.from.resources=true")

    if mode == "native" and (image.parent / CREMA_MARKER).exists():
        # The JBR API works in such an image: it defines its proxy classes at run time, and the image preserves java.base and
        # java.desktop, whose members the proxies call (rcl-repro/, the Jbr* cases). --vm-option=-Djetbrains.runtime.api.enabled=false
        # turns it off again.
        options = [*options,
                   # Where the application class loader of the image finds the classes that the image does not contain.
                   "-Djava.class.path=" + os.pathsep.join(single_loader_layout(app, selection)[0])]

    if mode == "native":
        # An executable takes system properties and heap sizes, and no other options of a JVM.
        options = [a for a in options if a.startswith(("-D", "-Xms", "-Xmx"))]
        # The IDE cannot derive its home from its classes, and its AWT still reads files of the JDK.
        return [str(image), *options, *isolation, *quiet, f"-Didea.home.path={contents}", f"-Djava.home={java_home}"]

    return [str(java_home / "bin" / "java"), *options, *isolation, *quiet,
            "-cp", os.pathsep.join(classpath), launch["mainClass"]]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=["jvm", "single", "native"])
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--app", type=Path, default=APP, help="application bundle to run, the downloaded distribution by default")
    parser.add_argument("--plugins", choices=["all", "minimal", "core"], default="all", help="bundled plugins of the single and native modes")
    parser.add_argument("--image", type=Path, default=IMAGE, help="executable of the native mode")
    parser.add_argument("--print", action="store_true", help="print the command instead of running it")
    parser.add_argument("--run-dir", help="name of the directory under <build>/run for this run, the mode by default; "
                        "two running instances need different ones")
    parser.add_argument("--script", type=Path, help="Performance Testing script to run once the project is open, for example edit-scenario.ijperf")
    parser.add_argument("--plugin", action="append", type=Path, default=[], help="directory of a plugin to install for this run, "
                        "which the IDE loads at run time; may be repeated")
    parser.add_argument("--vm-option", action="append", default=[], help="additional option for the runtime, may be repeated")
    parser.add_argument("arguments", nargs="*", help="arguments for the IDE, for example a project directory")
    options = parser.parse_args()
    if options.java_home is None:
        parser.error("set JAVA_HOME or pass --java-home")
    run_dir = BUILD / "run" / (options.run_dir or options.mode)
    # A config directory with settings is not a first start, so the IDE neither runs its startup wizard
    # nor looks for settings of other installed IDEs.
    general = run_dir / "config" / "options" / "ide.general.xml"
    general.parent.mkdir(parents=True, exist_ok=True)
    (run_dir / "home").mkdir(exist_ok=True)
    if not general.exists():
        general.write_text("<application/>\n")
    full = command(options.mode, Path(options.java_home), run_dir, options.app.resolve(), options.plugins, options.image.resolve())
    extra = list(options.vm_option)
    if options.script:
        # A script may name the JDK of the run, for example to make it the SDK of a project.
        script = run_dir / options.script.name
        script.write_text(options.script.read_text().replace("@JAVA_HOME@", str(options.java_home)))
        extra.append(f"-Dtestscript.filename={script.resolve()}")
    full[1:1] = extra
    for directory in options.plugin:
        installed = plugin_id(directory)
        shutil.copytree(directory, run_dir / "plugins" / directory.name, dirs_exist_ok=True)
        # The IDE loads only the plugins of this list, where there is one.
        full = [f"{argument},{installed}" if argument.startswith("-Didea.load.plugins.id=") else argument for argument in full]
    full += options.arguments
    if options.print:
        print("\n".join(full))
        return
    sys.stdout.flush()
    # Processes that the IDE starts, such as the embedded browser, find the home directory through macOS.
    os.environ["CFFIXED_USER_HOME"] = str(run_dir / "home")
    os.execv(full[0], full)


if __name__ == "__main__":
    main()
