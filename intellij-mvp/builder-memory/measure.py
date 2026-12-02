#!/usr/bin/env python3
"""Runs one native-image build and records wall time, peak RSS (and swap) of the builder JVM, and, when asked,
the live heap sampled with forced full collections (jcmd GC.class_histogram).

usage: measure.py NAME [--sample SECONDS] [--xmx SIZE] -- <native-image arguments>

Writes out/NAME/{build.log,gc.log,result.json,histo-peak.txt,samples.tsv}.
"""
import json
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent


def graalvm_home() -> Path:
    """The GraalVM that `mx build` made in this repository, or the one that GRAALVM_HOME_OVERRIDE names."""
    home = os.environ.get("GRAALVM_HOME_OVERRIDE")
    if home:
        return Path(home)
    candidates = sorted(HERE.parents[1].glob("sdk/mxbuild/*/GRAALVM_*_JAVA*/graalvm-*"), key=lambda p: p.stat().st_mtime)
    return candidates[-1]


def builder_pid(driver_pid: int):
    """The builder JVM is a descendant of the driver whose command line names the generator runner."""
    try:
        out = subprocess.run(["ps", "-eo", "pid,ppid,args"], capture_output=True, text=True).stdout
    except OSError:
        return None
    children = {}
    args = {}
    for line in out.splitlines()[1:]:
        parts = line.split(None, 2)
        if len(parts) < 3:
            continue
        pid, ppid = int(parts[0]), int(parts[1])
        children.setdefault(ppid, []).append(pid)
        args[pid] = parts[2]
    todo = [driver_pid]
    while todo:
        pid = todo.pop()
        for child in children.get(pid, []):
            if any(marker in args.get(child, "") for marker in ("vminvocation.args", "--image-args-file", "NativeImageGeneratorRunner")):
                return child
            todo.append(child)
    return None


def status(pid: int) -> dict:
    values = {}
    try:
        for line in Path(f"/proc/{pid}/status").read_text().splitlines():
            if line.startswith(("VmRSS", "VmHWM", "VmSwap")):
                key, value = line.split(":")
                values[key] = int(value.split()[0])  # kB
    except OSError:
        pass
    return values


def main() -> None:
    argv = sys.argv[1:]
    split = argv.index("--")
    own, image_args = argv[:split], argv[split + 1:]
    name = own[0]
    sample = 0.0
    xmx = None
    index = 1
    while index < len(own):
        if own[index] == "--sample":
            sample = float(own[index + 1])
            index += 2
        elif own[index] == "--xmx":
            xmx = own[index + 1]
            index += 2
        else:
            raise SystemExit(f"unknown option {own[index]}")
    out = Path(os.environ.get("MEASURE_OUT", HERE / "out")) / name
    out.mkdir(parents=True, exist_ok=True)
    for stale in ("gc.log", "samples.tsv", "result.json", "build.log", *(p.name for p in out.glob("histo-*.txt")), *(p.name for p in out.glob("memdiag-*.txt"))):
        (out / stale).unlink(missing_ok=True)
    for stale in (out / "histos").glob("*.txt") if (out / "histos").exists() else ():
        stale.unlink()
    home = graalvm_home()
    command = [str(home / "bin" / "native-image"), *image_args, f"-J-Xlog:gc:file={out / 'gc.log'}"]
    if xmx:
        command.append(f"-J-Xmx{xmx}")
    env = dict(os.environ)
    env.pop("JAVA_TOOL_OPTIONS", None)
    env["JAVA_HOME"] = str(home)
    start = time.time()
    log = open(out / "build.log", "w")
    process = subprocess.Popen(command, cwd=out, stdout=log, stderr=subprocess.STDOUT, env=env)

    state = {"pid": None, "hwm": 0, "swap": 0, "rss_swap": 0, "live_peak": 0, "live_peak_at": 0.0, "samples": []}
    done = threading.Event()

    def watch() -> None:
        while not done.is_set():
            if state["pid"] is None:
                state["pid"] = builder_pid(process.pid)
            if state["pid"] is not None:
                values = status(state["pid"])
                if values:
                    state["hwm"] = max(state["hwm"], values.get("VmHWM", 0))
                    state["swap"] = max(state["swap"], values.get("VmSwap", 0))
                    state["rss_swap"] = max(state["rss_swap"], values.get("VmRSS", 0) + values.get("VmSwap", 0))
            done.wait(0.5)

    def stages_seen() -> int:
        try:
            return len(re.findall(r"^\[\d/8\] .+?\.\.\..*\(\d", (out / "build.log").read_text(errors="replace"), re.M))
        except OSError:
            return 0

    def sampler() -> None:
        """A histogram of live objects (after a full collection) at each interval, and one as soon as a stage ends."""
        jcmd = str(home / "bin" / "jcmd")
        seen = 0
        last = time.time()
        while not done.is_set():
            done.wait(0.5)
            pid = state["pid"]
            if pid is None or done.is_set():
                continue
            now_seen = stages_seen()
            stage_ended = now_seen > seen
            if not stage_ended and time.time() - last < sample:
                continue
            at = time.time() - start
            try:
                result = subprocess.run([jcmd, str(pid), "GC.class_histogram"], capture_output=True, text=True, timeout=600, env=env)
            except (OSError, subprocess.TimeoutExpired):
                continue
            last = time.time()
            match = re.search(r"^Total\s+(\d+)\s+(\d+)", result.stdout, re.M)
            if not match:
                continue
            live = int(match.group(2))
            label = f"after-stage-{now_seen}" if stage_ended else ""
            seen = now_seen
            state["samples"].append((round(at, 1), live, label))
            if stage_ended:
                (out / f"histo-{label}.txt").write_text(result.stdout)
            # Every sample is kept, so that the composition of any hump can be looked at afterwards.
            (out / "histos").mkdir(exist_ok=True)
            (out / "histos" / f"{int(at):05d}.txt").write_text("\n".join(result.stdout.splitlines()[:400]) + "\n" + match.group(0) + "\n")
            if live > state["live_peak"]:
                state["live_peak"] = live
                state["live_peak_at"] = at
                (out / "histo-peak.txt").write_text(result.stdout)

    threads = [threading.Thread(target=watch, daemon=True)]
    if sample > 0:
        threads.append(threading.Thread(target=sampler, daemon=True))
    for thread in threads:
        thread.start()
    code = process.wait()
    wall = time.time() - start
    done.set()
    for thread in threads:
        thread.join(timeout=5)
    log.close()

    text = (out / "build.log").read_text(errors="replace")
    stages = re.findall(r"^\[(\d)/8\] (.+?)\.\.\..*\((\d+\.\d+)s @ (\d+\.\d+)Gi?B\)", text, re.M)
    reported = re.search(r"Peak RSS: (\S+Gi?B)", text)
    gc_text = (out / "gc.log").read_text(errors="replace") if (out / "gc.log").exists() else ""
    full_after = [int(m) for m in re.findall(r"Pause Full \([^)]*\) \d+M->(\d+)M", gc_text)]
    result = {
        "name": name,
        "exit": code,
        "wall_s": round(wall, 1),
        "peak_rss_mb": round(state["hwm"] / 1024),
        "peak_swap_mb": round(state["swap"] / 1024),
        "peak_rss_plus_swap_mb": round(state["rss_swap"] / 1024),
        "live_peak_mb": round(state["live_peak"] / 2**20) if sample > 0 else None,
        "live_peak_at_s": round(state["live_peak_at"], 1) if sample > 0 else None,
        "max_after_full_gc_mb": max(full_after) if full_after else None,
        "full_gcs": len(full_after),
        "builder_reported_peak_rss": reported.group(1) if reported else None,
        "stages": [{"stage": s[1], "seconds": float(s[2]), "heap_gb": float(s[3])} for s in stages],
        "swap_on": bool(Path("/proc/swaps").read_text().strip().splitlines()[1:]),
        "sampled": sample > 0,
    }
    (out / "result.json").write_text(json.dumps(result, indent=1))
    if state["samples"]:
        (out / "samples.tsv").write_text("".join(f"{at}\t{live}\t{round(live / 2**20)}\t{label}\n" for at, live, label in state["samples"]))
    print(json.dumps({k: v for k, v in result.items() if k != "stages"}))
    for stage in result["stages"]:
        print(f"   {stage['stage']:<28} {stage['seconds']:7.1f}s @ {stage['heap_gb']}GB")
    sys.exit(code)


if __name__ == "__main__":
    main()
