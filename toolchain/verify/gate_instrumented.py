#!/usr/bin/env python3
"""Gate for the instrumented (connected) test job.

Decides the device-tests job from the XML reports Gradle left behind:
  * counts testcase <failure> and <error> results across every connected suite XML,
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
failure_details = []
# Use the same recursive report tree as the device-report summarizer. AGP may put the
# variant directory below connected/ (or use another connected task directory).
for path in glob.glob("app/build/outputs/androidTest-results/**/*.xml", recursive=True):
    suites += 1
    try:
        root = ET.parse(path).getroot()
    except Exception as exc:
        message = f"unparseable report {path}: {exc}"
        print(message)
        print(f"::error::{message}")
        failures += 1
        continue

    # AGP writes either one <testsuite> per class or one aggregate <testsuites> per device.
    # The aggregate root is not a reliable failure counter: AGP can count assumption-skipped
    # tests as failures there even when every child <testsuite> is clean. Read the child suites
    # and the testcase result nodes instead of the aggregate root attributes.
    if root.tag == "testsuites":
        suite_nodes = list(root.iter("testsuite"))
    elif root.tag == "testsuite":
        suite_nodes = [root]
    else:
        suite_nodes = list(root.iter("testsuite"))
    if not suite_nodes:
        suite_nodes = [root]

    # AGP writes ONE aggregate XML per device (TEST-<device> - <instrumentation>.xml) holding
    # every testcase, not one XML per class - matching suites by FILE name made every real
    # suite look "never reported" even on a fully green run. Collect the reported suites from
    # the XML content (testcase classnames), and keep the per-class filename convention as a
    # secondary source for gradle layouts that do write one file per class.
    base = os.path.splitext(os.path.basename(path))[0]
    if base.startswith("TEST-"):
        base = base[len("TEST-"):]
    reported.add(base.rsplit(".", 1)[-1])

    # Count each testcase once, even when an aggregate report also contains child suites.
    # Testcase-level results are authoritative: an aggregate counter can incorrectly turn
    # assumption-skipped cases into failures.
    cases = list(root.iter("testcase"))
    failures += sum(len(case.findall("failure")) for case in cases)
    errors += sum(len(case.findall("error")) for case in cases)
    for case in cases:
        classname = case.get("classname") or ""
        if classname:
            reported.add(classname.rsplit(".", 1)[-1])
        total += 1
        for kind in ("failure", "error"):
            node = case.find(kind)
            if node is not None:
                message = (node.get("message") or "").strip().replace("\n", " ").replace("\r", " ")
                trace = " ".join((node.text or "").split())
                if trace:
                    message = (message + " | " if message else "") + trace[:1200]
                failure_details.append(
                    f"{classname}.{case.get('name', '?')}: {message or kind}"
                )

    for suite in suite_nodes:
        suite_name = suite.get("name") or ""
        if suite_name:
            reported.add(suite_name.rsplit(".", 1)[-1])
        if not list(suite.iter("testcase")):
            # Some runners report a suite-level initialization error without a testcase.
            failures += int(suite.get("failures", "0") or 0)
            errors += int(suite.get("errors", "0") or 0)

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

def annotation_text(value: str) -> str:
    """Encode a value for a GitHub workflow-command annotation."""
    return value.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


def crash_excerpts():
    """Return bounded, useful crash evidence without dumping the whole logcat."""
    markers = (
        "FATAL EXCEPTION", "AndroidRuntime", "Fatal signal", "SIGSEGV", "SIGABRT",
        "SIGILL", "SIGBUS", "DEBUG   :", "tombstone", "OutOfMemoryError",
        "UnsatisfiedLinkError", "NoClassDefFoundError", "Process com.aistudio",
        "am_crash", "am_anr", "ANR in",
    )
    paths = [
        "device-diag/crash-buffer.txt",
        "device-diag/tombstones.txt",
        "device-diag/dropbox-crash.txt",
        "logcat.txt",
    ]
    paths.extend(
        path for path in glob.glob("app/build/outputs/androidTest-results/**/*.txt", recursive=True)
        if not os.path.basename(path).startswith("logcat-")
    )
    excerpts = []
    seen = set()
    for path in paths:
        try:
            lines = open(path, errors="replace").read().splitlines()
        except Exception:
            continue
        for index, line in enumerate(lines):
            if not any(marker in line for marker in markers):
                continue
            excerpt = "\n".join(lines[max(0, index - 2):min(len(lines), index + 12)])
            excerpt = f"{path}:\n{excerpt}"[:2400]
            if excerpt not in seen:
                seen.add(excerpt)
                excerpts.append(excerpt)
            if len(excerpts) >= 8:
                return excerpts
    return excerpts


print(f"instrumented gate: {suites} XML suites, {total} cases, failures={failures}, errors={errors}; gradle exit code: {gradle_exit}")
for detail in failure_details[:20]:
    print(f"::error::{annotation_text(detail)}")
if len(failure_details) > 20:
    print(f"... {len(failure_details) - 20} additional failing cases omitted")
if failures or errors or never or gradle_exit not in (None, 0):
    for detail in crash_excerpts():
        print(f"::error title=Device crash evidence::{annotation_text(detail)}")
if never:
    print("suites that never reported a result:")
    for name in never:
        print(f"  - {name}")
        print(f"::error::Instrumented suite did not report a result: {name}")

if failures or errors or never:
    sys.exit(1)
if total < 30:
    message = f"only {total} instrumented cases ran, expected at least 30"
    print(message)
    print(f"::error::{message}")
    sys.exit(1)
print("instrumented gate: PASS")
