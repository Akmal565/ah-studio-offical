#!/usr/bin/env python3
"""Drives the AH Studio app on a headless emulator until the segmentation probe reports.

Flow: launch app -> Home screen -> tap the "+ New Project" button (the
openEditorDirectlyOnNewProject setting defaults to true, so the editor opens with an
empty timeline and StudioViewModel warms SubjectMaskWorker.ensureProbed()) -> wait for
the probe's honest verdict in logcat ("Person segmentation verified|unavailable").

Every UI dump and the resulting full logcat are persisted so a navigation failure is
itself diagnosable from the artifacts.
"""

import argparse
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


def sh(*args, **kw):
    return subprocess.run(list(args), capture_output=True, text=True, **kw)


def dump_ui(adb):
    sh(adb, "shell", "uiautomator", "dump", "/sdcard/ah-diag-ui.xml")
    out = sh(adb, "shell", "cat", "/sdcard/ah-diag-ui.xml").stdout
    return out


def find_node_bounds(xml, needles):
    """Returns center (x, y) of the first clickable node whose text/content-desc
    contains any of the needles (case-insensitive)."""
    if not xml.strip():
        return None
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return None
    for node in root.iter("node"):
        haystack = " ".join(
            (node.get("text") or "") + " " + (node.get("content-desc") or "")
        ).lower()
        if any(n.lower() in haystack for n in needles):
            bounds = node.get("bounds")
            if not bounds:
                continue
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
            if not m:
                continue
            x1, y1, x2, y2 = map(int, m.groups())
            return ((x1 + x2) // 2, (y1 + y2) // 2)
    return None


def tap(adb, x, y):
    sh(adb, "shell", "input", "tap", str(x), str(y))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--package", default="com.aistudio.videostudio.hkmqzp")
    parser.add_argument("--activity", default="com.example.MainActivity")
    args = parser.parse_args()

    adb = args.adb
    log = open(args.out, "w", encoding="utf-8", errors="replace")

    def note(msg):
        print(f"[{args.label}] {msg}")
        log.write(f"\n===== {msg} =====\n")
        log.flush()

    sh(adb, "logcat", "-c")
    note("launching app")
    sh(adb, "shell", "am", "start", "-n", f"{args.package}/{args.activity}")
    time.sleep(12)

    # Home screen: tap the New Project entry.
    tapped = False
    for attempt in range(6):
        xml = dump_ui(adb)
        log.write(f"\n----- ui dump {attempt} -----\n{xml}\n")
        point = find_node_bounds(xml, ["new project"])
        if point:
            note(f"tapping New Project at {point}")
            tap(adb, *point)
            tapped = True
            break
        time.sleep(4)
    if not tapped:
        # Blind fallbacks: header FAB candidates (right side of the top bar / empty-state CTA).
        note("New Project node not found; trying blind taps")
        for point in [(990, 320), (540, 1150), (540, 1300)]:
            tap(adb, *point)
            time.sleep(6)
            xml = dump_ui(adb)
            if "TimelineCanvas" in xml or "EDITOR" in xml or "Add Media" in xml:
                break

    # Editor opens -> the ViewModel warms the segmentation probe. Wait for the verdict.
    note("waiting for segmentation probe verdict in logcat")
    deadline = time.time() + 150
    verdict = None
    markers = re.compile(
        r"Person segmentation (verified|unavailable)|SubjectMaskWorker", re.I
    )
    while time.time() < deadline:
        dump = sh(adb, "logcat", "-d")
        log.write(dump.stdout)
        log.flush()
        for line in dump.stdout.splitlines():
            if "Person segmentation" in line:
                verdict = line.strip()
                break
        if verdict:
            break
        time.sleep(8)

    full = sh(adb, "logcat", "-d")
    log.write(full.stdout)
    log.flush()
    note(f"verdict line: {verdict}")

    # Also persist the final UI state for navigation forensics.
    xml = dump_ui(adb)
    log.write(f"\n----- final ui dump -----\n{xml}\n")
    log.close()
    # Non-fatal: the diagnostics are the artifact, not the navigation.
    sys.exit(0)


if __name__ == "__main__":
    main()
