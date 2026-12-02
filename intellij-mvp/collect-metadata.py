#!/usr/bin/env python3
"""Adds the registrations that runs of the native image report as missing to the metadata of the harness."""

import argparse
import json
import re
from pathlib import Path

METADATA = Path(__file__).resolve().parent / "metadata" / "reachability-metadata.json"
# The block of JSON that follows the sentence which names the section it belongs to.
REPORT = re.compile(r"add the following to the '([\w-]+)' section of 'reachability-metadata\.json' and rebuild the native "
                    r"image:\n\n((?:    .*\n)+)")
# A class that is not registered at all is not reported. The IDE logs that it cannot find it.
UNKNOWN = re.compile(r"java\.lang\.ClassNotFoundException: ((?:com\.intellij|org\.jetbrains)\.[\w$.]+)")
# Classes of the image builder show up when the IDE looks up the classes of stack frames.
IGNORED_PREFIXES = ("com.oracle.svm.",)


def merge(entries: list, entry: dict) -> None:
    """Adds an entry, combining the lists of members of two entries that describe the same element."""
    members = ("methods", "fields")
    identity = {key: value for key, value in entry.items() if key not in members}
    for existing in entries:
        if {key: value for key, value in existing.items() if key not in members} == identity:
            for member in members:
                for item in entry.get(member, []):
                    if item not in existing.setdefault(member, []):
                        existing[member].append(item)
            return
    entries.append(entry)


def lists(metadata: dict) -> list:
    """The lists of entries of all sections."""
    return [entries for section in metadata.values() for entries in (section.values() if isinstance(section, dict) else [section])]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("outputs", nargs="+", type=Path, help="standard output of runs of the native image")
    parser.add_argument("--metadata", type=Path, default=METADATA, help="metadata file to add to")
    options = parser.parse_args()
    metadata = json.loads(options.metadata.read_text()) if options.metadata.exists() else {}
    before = json.dumps(metadata, sort_keys=True)
    found = 0
    for output in options.outputs:
        text = output.read_text(errors="replace")
        for section, block in REPORT.findall(text):
            # The foreign section holds lists by kind, and its reports name the list.
            if block.lstrip().startswith('"'):
                for kind, entries in json.loads("{" + block + "}").items():
                    found += 1
                    for entry in entries:
                        merge(metadata.setdefault(section, {}).setdefault(kind, []), entry)
                continue
            entry = json.loads(block)
            if str(entry.get("type", "")).startswith(IGNORED_PREFIXES):
                continue
            found += 1
            merge(metadata.setdefault(section, []), entry)
        for name in sorted(set(UNKNOWN.findall(text))):
            found += 1
            merge(metadata.setdefault("reflection", []), {"type": name, "allDeclaredConstructors": True})
    for section in lists(metadata):
        section.sort(key=lambda item: json.dumps(item, sort_keys=True))
    options.metadata.parent.mkdir(parents=True, exist_ok=True)
    options.metadata.write_text(json.dumps(metadata, indent=2) + "\n")
    changed = before != json.dumps(metadata, sort_keys=True)
    counts = ", ".join(f"{len(entries)} {section}" for section, entries in sorted(metadata.items()) if isinstance(entries, list))
    print(f"{found} reports read, the metadata {'changed' if changed else 'is unchanged'}: {counts}")


if __name__ == "__main__":
    main()
