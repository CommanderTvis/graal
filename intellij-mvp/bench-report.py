#!/usr/bin/env python3
"""Draws an HTML report of start-up benchmarks written by bench-startup.py.

Each scenario is a lane that starts at the launch and is split at its milestones: the first window, then the
first typed character, each segment labelled with its duration (mean and standard deviation of the measured runs).

    bench-report.py --out report.html  'JetBrains Runtime, with Air=ft-jdk.json:jvm'  'Native image, with Air=ft-jdk.json:native'
"""

import argparse
import html
import json
import statistics
from pathlib import Path

TITLE = "IntelliJ IDEA start-up: JetBrains Runtime and GraalVM native image"
CORE_PLUGINS = (
    "Java, Java IDE Customization, Aether Dependency Resolver, Markdown, Web Browser (JCEF), JSON, Terminal, "
    "Agent Client Protocol, Structure View, Structural Search, TODO Comments, Test Runner, Library Modules: Misc, "
    "Performance Testing"
)
RUNTIMES = {
    "jvm": {
        "runtime": "JetBrains Runtime 25.0.4.1",
        "platform": "JIT-compiled",
        "plugins": "JIT-compiled",
        "compiler": "HotSpot (C1, C2)",
        "collector": "G1",
    },
    "native": {
        "runtime": "GraalVM native image",
        "platform": "AOT-compiled",
        "plugins": "AOT-compiled",
        "compiler": "Graal in Substrate VM (Ristretto)",
        "collector": "Parallel",
    },
}
# The log line that marks the first typed character: the command that firsttype.ijperf runs right after typing.
FIRST_TYPE = "CommandLogger - %saveDocumentsAndSettings"
COLORS = {"first window": "var(--window)", "first type": "var(--type)"}


def stat(values: list[float]) -> tuple[float, float, int] | None:
    values = [v for v in values if v is not None]
    if not values:
        return None
    return statistics.mean(values), statistics.stdev(values) if len(values) > 1 else 0.0, len(values)


def scenario(spec: str) -> dict:
    label, _, source = spec.partition("=")
    path, _, mode = source.partition(":")
    runs = [r for r in json.loads(Path(path).read_text()) if r.get("measured") and r.get("alive") and r.get("window_ms")]
    if mode:
        runs = [r for r in runs if r["mode"] == mode]
    milestones = [("first window", stat([r["window_ms"] for r in runs]))]
    typed = stat([(r.get("milestones_ms") or {}).get(FIRST_TYPE) for r in runs])
    if typed:
        milestones.append(("first type", typed))
    return {"label": label, "mode": mode, "source": f"{Path(path).name}{':' + mode if mode else ''}", "runs": len(runs),
            "milestones": [(name, s) for name, s in milestones if s],
            "footprint": stat([r["footprint_mb"] for r in runs]), "peak": stat([r["peak_mb"] for r in runs])}


def fmt(s: tuple[float, float, int] | None, unit: str, base: tuple[float, float, int] | None = None) -> str:
    """A mean with its standard deviation and, against a JetBrains Runtime baseline, the relative difference."""
    if not s:
        return "—"
    text = f"{s[0]:.0f} ± {s[1]:.0f} {unit}"
    if base and base is not s and base[0]:
        text += f" ({(s[0] - base[0]) / base[0] * 100:+.0f}%)".replace("-", "−")
    return text


def lanes_svg(rows: list[dict]) -> str:
    """One grid: a row per runtime and a column per profile, so that each column puts the two runtimes above each other.
    The left cell of a row says how that runtime runs the IDE; each other cell holds its timeline: consecutive coloured
    bars from the launch to the first window and on to the first typed character, each with a dimension line and its
    own duration below it. All cells share one time scale, labelled once at the bottom."""
    pad = 16
    metadata_headers = (("Runtime",), ("IDE",), ("Core", "Plugins"), ("Air",), ("JIT",), ("GC",))
    metadata_widths = (92, 34, 57, 32, 67, 54)
    order = ("jvm", "native")
    names = {mode: setup["runtime"] for mode, setup in RUNTIMES.items()}
    line_h = 15

    def wrap(text: str, limit: int) -> list[str]:
        lines, line = [], ""
        for word in text.split():
            if len(line) + len(word) + 1 > limit and line:
                lines.append(line)
                line = word
            else:
                line = f"{line} {word}".strip()
        return lines + [line]

    profiles: dict[str, dict] = {}
    for row in rows:
        profiles.setdefault(row["label"].partition(",")[2].strip() or row["label"], {})[row["mode"] or "native"] = row
    columns = sorted(profiles, key=lambda name: name.lower().startswith("with "))
    metadata_width = sum(metadata_widths)
    plot_width = 355
    end = max((s[0] for row in rows for _, s in row["milestones"]), default=1000)
    axis = max(1000, (end + 40) * 1.25)
    profile_widths = {}
    for name in columns:
        profile_rows = profiles[name].values()
        last = max((s[0] for row in profile_rows for _, s in row["milestones"]), default=0)
        footprint_width = max(
            (len(f"{row['footprint'][0]:.0f} MB") * 6.2 for row in profiles[name].values() if row["footprint"]),
            default=0,
        )
        profile_widths[name] = max(len(name) * 7 + 20, 12 + plot_width * last / axis + 4 + footprint_width + 8)
    width = 2 * pad + metadata_width + sum(profile_widths.values())
    metadata_lefts = [pad + sum(metadata_widths[:i]) for i in range(len(metadata_widths))]
    lefts = []
    current_left = pad + metadata_width
    for name in columns:
        lefts.append(current_left)
        current_left += profile_widths[name]

    def x(c: float, ms: float) -> float:
        return c + 12 + plot_width * ms / axis

    parts: list[str] = [
        f'<text class="title" x="{pad}" y="28">{html.escape(TITLE)}</text>',
        f'<rect x="{pad + 8}" y="40" width="10" height="10" rx="1" style="fill:{COLORS["first window"]}"/>',
        f'<text class="legend" x="{pad + 24}" y="49">launch → first window</text>',
        f'<rect x="{pad + 158}" y="40" width="10" height="10" rx="1" style="fill:{COLORS["first type"]}"/>',
        f'<text class="legend" x="{pad + 174}" y="49">first window → first type</text>',
    ]
    table_top = 70
    y = table_top
    for x0, name_lines in zip(metadata_lefts, metadata_headers):
        if len(name_lines) == 1:
            parts.append(f'<text class="th" x="{x0 + 4}" y="{y + 22}">{html.escape(name_lines[0])}</text>')
        else:
            for i, line in enumerate(name_lines):
                parts.append(f'<text class="th" x="{x0 + 4}" y="{y + 14 + i * 14}">{html.escape(line)}</text>')
    for c, name in zip(lefts, columns):
        parts.append(f'<text class="th" x="{c + 8}" y="{y + 22}">{html.escape(name[:1].upper() + name[1:])}</text>')
    y += 34
    for i, mode in enumerate(order):
        lane = 76
        parts.append(f'<line class="rule" x1="{pad}" x2="{width - pad}" y1="{y}" y2="{y}"/>')
        setup = RUNTIMES[mode]
        runtime_label = ("JetBrains", "Runtime", "25.0.4.1") if mode == "jvm" else ("GraalVM", "native image")
        metadata = (
            runtime_label,
            "JIT" if mode == "jvm" else "AOT",
            "JIT" if mode == "jvm" else "AOT",
            "JIT",
            "C1, C2" if mode == "jvm" else "Ristretto",
            "G1" if mode == "jvm" else "Parallel",
        )
        for j, (x0, value) in enumerate(zip(metadata_lefts, metadata)):
            style = "name" if j == 0 else "muted small"
            lines = value if j == 0 else (value,)
            font_size = 13 if j == 0 else 11
            text_height = font_size + (len(lines) - 1) * 14
            first_baseline = y + (lane - text_height) / 2 + font_size
            for k, line in enumerate(lines):
                parts.append(f'<text class="{style}" x="{x0 + 4}" y="{first_baseline + k * 14:.1f}">{html.escape(line)}</text>')
        for c, name in zip(lefts, columns):
            row = profiles[name].get(mode)
            if not row:
                continue
            at = 0.0
            for seg, (mean, sd, _) in sorted(row["milestones"], key=lambda m: m[1][0]):
                x0, x1 = x(c, at), x(c, mean)
                mid = (x0 + x1) / 2
                bar_y, bar_h = y + 25, 14
                dim_y = bar_y + bar_h + 10
                parts.append(f'<text class="label" x="{mid:.1f}" y="{y + 20}" text-anchor="middle">{html.escape(seg.replace("first ", ""))}</text>')
                parts.append(f'<rect x="{x0 + 0.5:.1f}" y="{bar_y}" width="{max(x1 - x0 - 1, 1):.1f}" height="{bar_h}" rx="2" style="fill:{COLORS[seg]}"/>')
                for edge in (x0, x1):
                    parts.append(f'<line class="extension" x1="{edge:.1f}" x2="{edge:.1f}" y1="{bar_y + bar_h + 2}" y2="{dim_y + 4}"/>')
                parts.append(f'<line class="arrow" x1="{x0 + 1:.1f}" x2="{x1 - 1:.1f}" y1="{dim_y}" y2="{dim_y}" '
                             f'marker-start="url(#head)" marker-end="url(#head)"/>')
                parts.append(f'<text class="value" x="{mid:.1f}" y="{dim_y + 16}" text-anchor="middle">{mean - at:.0f} ms</text>')
                at = mean
            if row["footprint"]:
                last = max((value[0] for _, value in row["milestones"]), default=0)
                parts.append(f'<text class="muted small" x="{x(c, last) + 4:.1f}" y="{y + 20}">{row["footprint"][0]:.0f} MB</text>')
        y += lane
    grid_bottom = y
    footer = wrap(f"Core plugins loaded in every profile: {CORE_PLUGINS}.", 150)
    footer.append("")
    footer += wrap("JetBrains Air is a separate, external plugin, installed only in the With Air profile.", 150)
    footer += wrap("In that profile, Air is JIT-loaded by both JetBrains Runtime and the native image.", 150)
    footer += wrap("Runs per runtime and profile: 10 measured + 1 warmup.", 150)
    for k, line in enumerate(footer):
        parts.append(f'<text class="small" x="{pad}" y="{grid_bottom + 44 + k * line_h}">{html.escape(line)}</text>')
    height = grid_bottom + 44 + line_h * len(footer) + 10
    head = [f'<svg xmlns="http://www.w3.org/2000/svg" class="bench" viewBox="0 0 {width} {height}" width="100%" role="img" aria-label="Start-up timelines">',
            '<defs><marker id="head" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">'
            '<path d="M0,0 L10,5 L0,10 z" class="arrowhead"/></marker></defs>',
            f'<rect class="bg" width="{width}" height="{height}"/>']
    head += [f'<rect class="frame" x="{pad}" y="{table_top}" width="{width - 2 * pad}" '
             f'height="{grid_bottom - table_top}"/>']
    boundaries = [pad + sum(metadata_widths[:i]) for i in range(1, len(metadata_widths))]
    boundaries += lefts
    head += [f'<line class="rule" x1="{c}" x2="{c}" y1="{table_top}" y2="{grid_bottom}"/>'
             for c in boundaries]
    return "".join(head + parts) + "</svg>"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("scenario", nargs="+", help="label=results.json[:mode], where mode is jvm or native")
    parser.add_argument("--title", default="IntelliJ IDEA start-up")
    parser.add_argument("--out", type=Path, default=Path("bench-report.html"))
    parser.add_argument("--svg", type=Path, help="also write the picture alone, with its own styles, for example for README.md")
    options = parser.parse_args()
    rows = [scenario(spec) for spec in options.scenario]
    # A native image row is compared with the JetBrains Runtime row of the same profile: the part of the label after
    # the first comma, such as "with Air", names the profile.
    profile = lambda r: r["label"].partition(",")[2].strip()  # noqa: E731
    bases = {profile(r): r for r in rows if r["mode"] == "jvm"}

    def cell(r: dict, value: tuple | None, pick, unit: str) -> str:
        base = bases.get(profile(r))
        return f"<td>{fmt(value, unit, pick(base) if base and r is not base else None)}</td>"

    table_rows = []
    for r in rows:
        setup = RUNTIMES[r["mode"]]
        air = "Installed separately; JIT-loaded" if profile(r).lower() == "with air" else "Not installed"
        table_rows.append(
            f"<tr><td>{html.escape(profile(r).title())}</td><td>{html.escape(setup['runtime'])}</td>"
            f"<td>{html.escape(setup['platform'])}</td><td>{html.escape(setup['plugins'])}</td>"
            f"<td>{html.escape(air)}</td><td>{html.escape(setup['compiler'])}</td>"
            f"<td>{html.escape(setup['collector'])}</td>"
            + "".join(cell(r, dict(r['milestones']).get(name), lambda b, n=name: dict(b['milestones']).get(n), 'ms') for name in COLORS)
            + cell(r, r['footprint'], lambda b: b['footprint'], 'MB')
            + cell(r, r['peak'], lambda b: b['peak'], 'MB')
            + f"<td>{r['runs']}</td><td><code>{html.escape(r['source'])}</code></td></tr>"
        )
    table = "".join(table_rows)
    note = "Percentages compare the native image with JetBrains Runtime in the same profile." if bases else ""
    style = """<style>
:root{color-scheme:light dark;--bg:#fff;--fg:#1c1c1e;--muted:#6b6b70;--line:#d9d9de;--window:#f59e42;--type:#4f7cff}
@media(prefers-color-scheme:dark){:root{--bg:#161618;--fg:#ececee;--muted:#9a9aa1;--line:#333338;--window:#d98428;--type:#5f8cff}}
body{background:var(--bg);color:var(--fg);font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Helvetica,Arial,sans-serif;margin:32px;max-width:1150px}
.bench .bg{fill:var(--bg)}.bench text{fill:var(--fg);font-size:12px}.bench .muted{fill:var(--muted)}.bench .small{font-size:11px}
.bench .name{font-size:13px;font-weight:600}.bench .grid{stroke:var(--line);stroke-dasharray:3 3}
.bench .label{font-size:12px;fill:var(--muted)}.bench .value{font-size:13px;font-weight:600}.bench .extension{stroke:var(--fg);stroke-width:1}
.bench .arrow{stroke:var(--fg);stroke-width:1}.bench .arrowhead{fill:var(--fg)}
.bench .title{font-size:20px;font-weight:600}.bench .th{font-size:12px;font-weight:600;fill:var(--muted)}.bench .legend{font-size:10px;fill:var(--muted)}.bench .cell{font-weight:500}
.bench .card{fill:none;stroke:var(--line)}.bench .frame,.bench .rule{fill:none;stroke:var(--line);stroke-width:1}.bench .tiny{font-size:9px}.bench .arrowhead{fill:var(--fg)}
.table-wrap{max-width:100%;overflow-x:auto}
table{border-collapse:collapse;margin-top:24px;white-space:nowrap}td,th{border:1px solid var(--line);padding:6px 12px;text-align:left}th{color:var(--muted);font-weight:500}
</style>"""
    options.out.write_text(f"""<!doctype html><html><head><meta charset="utf-8"><title>Startup benchmark report</title>{style}</head><body>
{lanes_svg(rows)}
<div class="table-wrap"><table><thead><tr><th>Profile</th><th>Runtime</th><th>IDE platform</th><th>Core-plugin compilation</th>
<th>JetBrains Air (external plugin)</th><th>JIT compiler</th><th>Garbage collector</th><th>First window</th><th>First type</th>
<th>Footprint</th><th>Peak footprint</th><th>Runs</th><th>Source</th></tr></thead><tbody>{table}</tbody></table></div>
<p>{note}</p>
<p>First type: from the launch until the first character typed into <code>src/Main.java</code> is in the editor
(<code>firsttype.ijperf</code>, which opens the file without waiting for code analysis).</p>
</body></html>
""")
    if options.svg:
        # Inside an SVG shown as an image, the variables have to live on the svg element, not on :root.
        css = style.replace("<style>", "").replace("</style>", "").replace(":root{", ".bench{")
        picture = lanes_svg(rows)
        picture = picture.replace('<defs>', f'<style>{css}</style><defs>', 1)
        options.svg.write_text(picture + "\n")
        print(options.svg)
    print(options.out)


if __name__ == "__main__":
    main()
