#!/usr/bin/env python3
"""Gate for the instrumented (connected) test job.

Decides the device-tests job from the XML reports Gradle left behind:
  * counts <failures> and <errors> across every connected suite XML,
  * flags suites that never reported a result (a *Test.kt with no XML),
  * requires at least 30 instrumented cases to have run (a silent skip would
    otherwise let a broken run pass on the strength of the older suites),
  * prints gradle's exit code from gradle-exit.txt as a diagnostic note,
  * exits non-zero via sys.exit(1) when anything failed, never reported, or
    the run was too small.
"""

import glob
import os
import sys
import xml.etree.ElementTree as ET

failures = 0
errors = 0
suites = 0
total = 0
reported = set()
for path in glob.glob("app/build/outputs/androidTest-results/connected/**/*.xml",
                      recursive=True):
    suites += 1
    try:
        root = ET.parse(path).getroot()
    except Exception as exc:
        print(f"unparseable report {path}: {exc}")
        failures += 1
        continue
    # AGP writes ONE aggregate XML per device (TEST-<device> - <instrumentation>.xml) holding
    # every testcase, not one XML per class - matching suites by FILE name made every real
    # suite look "never reported" even on a fully green run. Collect the reported suites from
    # the XML content (testcase classnames), and keep the per-class filename convention as a
    # secondary source for gradle layouts that do write one file per class.
    base = os.path.splitext(os.path.basename(path))[0]
    if base.startswith("TEST-"):
        base = base[len("TEST-"):]
    reported.add(base.rsplit(".", 1)[-1])
    for case in root.iter("testcase"):
        classname = case.get("classname") or ""
        if classname:
            reported.add(classname.rsplit(".", 1)[-1])
        total += 1
    failures += int(root.get("failures", "0") or 0)
    errors += int(root.get("errors", "0") or 0)

expected = {
    os.path.splitext(os.path.basename(p))[0]
    for p in glob.glob("app/src/androidTest/**/*.kt", recursive=True)
    if os.path.basename(p).endswith("Test.kt")
}
never = sorted(expected - reported)

# Optional: read gradle's exit code from the file the emulator script writes, for the note.
# The emulator script uses `|| status=$?` + an EXIT trap that writes gradle-exit.txt and
# propagates status; the gate reads the file for a diagnostic line (the hard pass/fail is
# the XML reports above, not this number).
gradle_exit = None
if os.path.exists("gradle-exit.txt"):
    try:
        gradle_exit = int(open("gradle-exit.txt").read().strip())
    except ValueError:
        gradle_exit = None

print(f"instrumented gate: {suites} XML suites, {total} cases, failures={failures}, errors={errors}; gradle exit code: {gradle_exit}")
if never:
    print("suites that never reported a result:")
    for name in never:
        print(f"  - {name}")

if failures or errors or never:
    sys.exit(1)
if total < 30:
    print(f"only {total} instrumented cases ran, expected at least 30")
    sys.exit(1)
print("instrumented gate: PASS")
