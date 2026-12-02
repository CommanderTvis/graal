# /// script
# requires-python = ">=3.12"
# dependencies = ["pyobjc-framework-Quartz"]
# ///
"""Compares the start of IntelliJ IDEA on its own JetBrains Runtime with the start of the native image.

Both load the same plugins. Two metrics, of a start with an existing configuration that opens the
welcome window: the time until the first window is on screen, and the physical memory footprint of
the idle IDE. With --script, each start opens a copy of the sample project instead and runs the
script, so that the footprint covers what the IDE and the plugins of --plugin do in it.
"""

import argparse
import ctypes
import datetime
import json
import os
import re
import shutil
import signal
import statistics
import subprocess
import time
from pathlib import Path

import Quartz

HERE = Path(__file__).resolve().parent
BUILD = Path(os.environ.get("INTELLIJ_MVP_BUILD", Path.home() / "TereditorProjects" / "intellij-mvp-build"))


def launcher(mode: str, options: argparse.Namespace, extra: list[str]) -> list[str]:
    """The command that launch.py would run."""
    java_home = options.app / "Contents" / "jbr" / "Contents" / "Home" if mode == "jvm" else options.java_home
    arguments = ["nosplash"]
    installed = [argument for plugin in options.plugin for argument in ("--plugin", str(plugin))]
    if options.script:
        project = project_of(mode, options)
        arguments += [str(project), str(project / "src" / "Main.java")]
        installed += ["--script", str(options.script)]
    printed = subprocess.run(
        ["uv", "run", "--no-project", str(HERE / "launch.py"), mode, "--print", "--app", str(options.app),
         "--java-home", str(java_home), "--plugins", options.plugins, "--image", str(options.image),
         "--run-dir", run_name(mode, options), *installed,
         *[f"--vm-option={option}" for option in extra], "--", *arguments],
        check=True, capture_output=True, text=True)
    return printed.stdout.splitlines()


def run_name(mode: str, options: argparse.Namespace) -> str:
    return "-".join(part for part in ("bench", options.name, mode) if part)


def project_of(mode: str, options: argparse.Namespace) -> Path:
    return BUILD / "projects" / run_name(mode, options)


def commands(options: argparse.Namespace) -> dict[str, list[str]]:
    native = launcher("native", options, [])
    # The same list of plugins for the JVM, which otherwise loads every bundled one.
    selection = next(argument for argument in native if argument.startswith("-Didea.load.plugins.id="))
    quiet = ["-Dide.show.tips.on.startup.default.value=false"]
    jvm = launcher("jvm", options, [selection, *quiet])
    # The distribution enables assertions, which the image does not check.
    jvm = [jvm[0], "-da", *(argument for argument in jvm[1:] if argument != "-ea")]
    if options.plugins == "core":
        # Without the essential plugins the IDE starts only with the description that the harness provides.
        position = jvm.index("-cp") + 1
        jvm[position] = os.pathsep.join([str(BUILD / "core" / "application-info.jar"), jvm[position]])
        jvm.insert(1, "-Dintellij.platform.load.app.info.from.resources=true")
    native = launcher("native", options, [*quiet, *options.native_option])
    if options.script:
        # launch.py already trusts the sample project for the other modes. Without this the JVM stops at a dialog.
        jvm.insert(1, "-Didea.trust.all.projects=true")
    return {"jvm": jvm, "native": native}


def windows_of(pid: int) -> list[str]:
    """The sizes of the windows of a process that are on screen, without those that are too small to be seen as one."""
    sizes = []
    windows = Quartz.CGWindowListCopyWindowInfo(Quartz.kCGWindowListOptionOnScreenOnly, Quartz.kCGNullWindowID)
    for window in windows:
        bounds = window.get("kCGWindowBounds", {})
        if (window.get("kCGWindowOwnerPID") == pid and window.get("kCGWindowLayer") == 0
                and window.get("kCGWindowAlpha", 0) > 0 and bounds.get("Width", 0) >= 300 and bounds.get("Height", 0) >= 200):
            sizes.append(f"{bounds['Width']:.0f}x{bounds['Height']:.0f}")
    return sizes


def process_tree(pid: int) -> list[int]:
    table = subprocess.run(["ps", "-axo", "pid=,ppid="], check=True, capture_output=True, text=True).stdout
    children: dict[int, list[int]] = {}
    for line in table.splitlines():
        child, parent = map(int, line.split())
        children.setdefault(parent, []).append(child)
    tree = [pid]
    for process in tree:
        tree += children.get(process, [])
    return tree


def memory(pid: int) -> tuple[int, int, int]:
    """The physical footprint in bytes, what Activity Monitor shows as Memory, the resident size, and the largest
    footprint of the life of the process."""
    usage = (ctypes.c_uint64 * 64)()
    # RUSAGE_INFO_V4: a UUID of 16 bytes, then six counters before ri_resident_size and ri_phys_footprint.
    if ctypes.CDLL("/usr/lib/libproc.dylib").proc_pid_rusage(pid, 4, ctypes.byref(usage)) != 0:
        return 0, 0, 0
    return usage[9], usage[8], usage[30]


def footprint(pid: int) -> int:
    return memory(pid)[0]


def loaded_plugins(log: Path) -> tuple[list[str], list[str]]:
    """The names of the loaded plugins, and the excluded modules, of the last start in the log."""
    text = log.read_text(errors="replace")
    text = text[text.rfind("IDE STARTED"):]
    names = set()
    for line in re.findall(r"Loaded (?:bundled|custom) plugins: (.*)", text):
        names.update(re.sub(r" \([^()]*\)$", "", name) for name in re.split(r"(?<=\)), ", line))
    excluded = set(re.findall(r"dependent module (\S+) excluded", text))
    return sorted(names), sorted(excluded)


def reached(text: str, pattern: str, started: datetime.datetime) -> float | None:
    """The milliseconds from the launch until the first line of the log that matches the pattern."""
    for line in text.splitlines():
        if re.search(pattern, line):
            stamp = re.match(r"\d{4}-\d\d-\d\d \d\d:\d\d:\d\d,\d{3}", line)
            if stamp:
                logged = datetime.datetime.strptime(stamp.group(), "%Y-%m-%d %H:%M:%S,%f")
                return (logged - started).total_seconds() * 1000
    return None


def require_wall_power() -> None:
    """Numbers measured on battery power are not comparable, so there are none."""
    source = subprocess.run(["pmset", "-g", "batt"], check=True, capture_output=True, text=True).stdout.splitlines()[0]
    if "'AC Power'" not in source:
        raise SystemExit(f"Connect the power adapter and start again. {source}")


def run(mode: str, command: list[str], options: argparse.Namespace) -> dict:
    settle = options.settle
    run_dir = BUILD / "run" / run_name(mode, options)
    if options.script:
        # The script changes the project.
        shutil.rmtree(project_of(mode, options), ignore_errors=True)
        shutil.copytree(HERE / "sample-java", project_of(mode, options))
    environment = dict(os.environ, CFFIXED_USER_HOME=str(run_dir / "home"))
    with open(run_dir / "output.txt", "w") as output:
        started = datetime.datetime.now()
        start = time.monotonic()
        process = subprocess.Popen(command, env=environment, stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
        window = None
        while window is None and process.poll() is None and time.monotonic() - start < 120:
            sizes = windows_of(process.pid)
            if sizes:
                window = (time.monotonic() - start) * 1000
            else:
                time.sleep(0.005)
        result = {"mode": mode, "window_ms": window}
        if window is not None:
            result["first_window"] = sizes
            time.sleep(settle)
            result["idle_windows"] = windows_of(process.pid)
        tree = process_tree(process.pid)
        result["alive"] = process.poll() is None
        result["footprint_mb"], result["resident_mb"], result["peak_mb"] = (value / 2**20 for value in memory(process.pid))
        children = {}
        for child in tree[1:]:
            name = subprocess.run(["ps", "-o", "comm=", "-p", str(child)], capture_output=True, text=True).stdout.strip()
            children[f"{Path(name).name} {child}"] = round(footprint(child) / 2**20)
        result["children_mb"] = children
        for pid in reversed(tree):
            try:
                os.kill(pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
        try:
            process.wait(20)
        except subprocess.TimeoutExpired:
            pass
        for pid in reversed(tree):
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        process.wait()
    output = (run_dir / "output.txt").read_text(errors="replace")
    result["pauses_ms"] = [float(value) for value in re.findall(r"Pause .* ([0-9.]+)ms", output)]
    log = run_dir / "log" / "idea.log"
    result["plugins"], result["excluded"] = loaded_plugins(log)
    text = log.read_text(errors="replace")
    text = text[text.rfind("IDE STARTED"):]
    result["commands"] = re.findall(r"CommandLogger - (%\S+)", text)
    result["severe"] = [line[:300] for line in text.splitlines() if " SEVERE - " in line]
    result["milestones_ms"] = {pattern: reached(text, pattern, started) for pattern in options.milestone}
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--app", type=Path, default=BUILD / "built" / "IntelliJ IDEA OSS.app")
    parser.add_argument("--image", type=Path, default=BUILD / "native" / "idea")
    parser.add_argument("--java-home", type=Path, default=BUILD / "jdk-jbr", help="java.home of the native image")
    parser.add_argument("--plugins", choices=["minimal", "core"], default="minimal", help="bundled plugins, those of the image")
    parser.add_argument("--plugin", action="append", type=Path, default=[], help="directory of a plugin to install, may be repeated")
    parser.add_argument("--script", type=Path, help="Performance Testing script to run in the sample project; it must not "
                        "exit the IDE, and has to end before --settle does")
    parser.add_argument("--name", default="", help="distinguishes the run directories of one kind of measurement")
    parser.add_argument("--native-option", action="append", default=[], help="additional option for the image, may be repeated, "
                        "for example -XX:+PrintGC, whose pauses are then recorded")
    parser.add_argument("--milestone", action="append", default=[], help="regular expression of a line of the log of the "
                        "IDE, whose time after the launch is reported, may be repeated")
    parser.add_argument("--modes", nargs="+", choices=["jvm", "native"], default=["jvm", "native"])
    parser.add_argument("--runs", type=int, default=5, help="measured runs of each mode, after one that is discarded")
    parser.add_argument("--settle", type=float, default=30, help="idle seconds between the first window and the memory reading")
    parser.add_argument("--output", type=Path, default=BUILD / "logs" / "bench-startup.json")
    options = parser.parse_args()
    all_commands = commands(options)
    results = []
    for iteration in range(options.runs + 1):
        for mode in options.modes:
            require_wall_power()
            result = run(mode, all_commands[mode], options)
            require_wall_power()
            result["measured"] = iteration > 0
            results.append(result)
            print(f"{mode:6} run {iteration}: window {result['window_ms'] and round(result['window_ms'])} ms, "
                  f"footprint {result['footprint_mb']:.0f} MB, peak {result['peak_mb']:.0f} MB, "
                  f"children {sum(result['children_mb'].values())} MB, alive {result['alive']}, "
                  f"{len(result['commands'])} commands, {len(result['severe'])} severe", flush=True)
            options.output.write_text(json.dumps(results, indent=1))
    reference = None
    for mode in options.modes:
        good = [r for r in results if r["mode"] == mode and r["measured"] and r["alive"] and r["window_ms"]]
        if not good:
            print(f"{mode}: no successful run")
            continue
        sets = {(tuple(r["plugins"]), tuple(r["excluded"])) for r in good}
        print(f"{mode}: {len(good)} runs, {len(good[0]['plugins'])} plugins, {len(good[0]['excluded'])} excluded modules, "
              f"{'the same in every run' if len(sets) == 1 else 'DIFFERENT between runs'}")
        if reference is None:
            reference = good[0]
        else:
            for key in ("plugins", "excluded"):
                difference = set(reference[key]) ^ set(good[0][key])
                print(f"  {key} that differ from {reference['mode']}: {sorted(difference) or 'none'}")
        for key, unit in (("window_ms", "ms"), ("footprint_mb", "MB"), ("peak_mb", "MB"), ("resident_mb", "MB")):
            values = [r[key] for r in good]
            print(f"  {key}: median {statistics.median(values):.0f} {unit}, range {min(values):.0f}-{max(values):.0f}")
        for pattern in options.milestone:
            values = [r["milestones_ms"][pattern] for r in good if r["milestones_ms"][pattern] is not None]
            if values:
                print(f"  {pattern!r}: median {statistics.median(values):.0f} ms, range {min(values):.0f}-{max(values):.0f}, "
                      f"in {len(values)} runs")
            else:
                print(f"  {pattern!r}: not logged")
        totals = [r["footprint_mb"] + sum(r["children_mb"].values()) for r in good]
        print(f"  with child processes: median {statistics.median(totals):.0f} MB; children of the first run: {good[0]['children_mb']}")


if __name__ == "__main__":
    main()
