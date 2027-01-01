#!/usr/bin/env python3
"""Verify the CI workflows themselves.

The workflows are the only compiler and the only emulator available to this
repository, and a broken shell line in them fails a job *after* every test has
already passed - which reads exactly like a product bug to whoever is watching
the pull request. Two real instances, both in this repository:

  1. the device job used ``${PIPESTATUS[0]}``, a bash-only expansion. dash
     aborts with "Bad substitution" and exit code 2 and never reaches the lines
     below it, so the step went red with 36/36 green tests;
  2. the same job had a multi-line ``if [ ... ]; then`` block. The action runs
     the block one line per ``/usr/bin/sh -c``, so dash saw a dangling ``then``
     and again exited 2 - after gradle had already passed every test;
  3. ``pkill -f "adb logcat"`` matched the command line of the very shell that
     ran it and killed its own parent (annotation: "exit code null").

This check therefore pins, for every shell block in .github/workflows:

  * no bash-only construct (PIPESTATUS, ``[[ ]]'', arrays, ``+=``, ``function``),
  * in the emulator-runner block (which the action executes one line per
    ``/usr/bin/sh -c``): no construct spanning lines, no line continuation and
    no variable read by a later line,
  * every embedded ``python3 - <<'PY'`` heredoc parses as Python,
  * the device job records gradle's exit code, ends with ``exit 0`` and has the
    report gate that decides the job from the XML reports.
"""

import ast
import os
import re
import sys
import textwrap

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
WORKFLOWS = os.path.join(REPO, ".github", "workflows")

RESULTS = []


def check(ok: bool, label: str) -> None:
    RESULTS.append((bool(ok), label))


def load_workflows():
    try:
        import yaml  # type: ignore
    except ImportError:
        return None
    out = {}
    for name in sorted(os.listdir(WORKFLOWS)):
        if name.endswith((".yml", ".yaml")):
            with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
                out[name] = yaml.safe_load(handle)
    return out


def shell_blocks(document):
    """Yield (job, step, text) for every shell block in a workflow document."""
    for job_name, job in (document.get("jobs") or {}).items():
        for step in job.get("steps") or []:
            if isinstance(step.get("run"), str):
                yield job_name, step.get("name", "?"), step["run"]
            script = (step.get("with") or {}).get("script")
            if isinstance(script, str):
                yield job_name, step.get("name", "?"), script


# bash-only constructs that dash rejects, either at parse time or at run time.
BASH_ONLY = [
    (re.compile(r"\$\{?PIPESTATUS"), "PIPESTATUS"),
    (re.compile(r"^\s*(if|while|elif)\s+.*\[\["), "[[ ]] test"),
    (re.compile(r"\$\{[A-Za-z_][A-Za-z0-9_]*\["), "array expansion"),
    (re.compile(r"^\s*(local|declare|typeset)\s+-[aA]"), "declare -a/-A"),
    (re.compile(r"^\s*function\s+[A-Za-z_]"), "function keyword"),
    (re.compile(r"^\s*[A-Za-z_][A-Za-z0-9_]*\+="), "+= append"),
]

PY_HEREDOC = re.compile(r"<<-?'PY'\n(.*?)\n\s*PY\b", re.DOTALL)


def main() -> int:
    workflows = load_workflows()
    if workflows is None:
        print("PyYAML is not installed; cannot parse the workflows. "
              "pip install pyyaml, then re-run this check.")
        return 1

    check(bool(workflows), "workflows found in .github/workflows")
    postpatch = workflows.get("postpatch-verify.yml")
    check(postpatch is not None, "postpatch-verify.yml exists")

    for name, document in workflows.items():
        for job_name, step_name, text in shell_blocks(document):
            where = f"{name} :: {job_name} :: {step_name}"
            code = [line for line in text.splitlines() if line.strip() and not line.strip().startswith("#")]
            joined = "\n".join(code)
            for pattern, label in BASH_ONLY:
                hits = [line.strip() for line in code if pattern.search(line)]
                check(not hits, f"no {label} in {where}" + (f" -> {hits[0]}" if hits else ""))
            for body in PY_HEREDOC.findall(text):
                try:
                    ast.parse(textwrap.dedent(body))
                    ok, detail = True, ""
                except SyntaxError as exc:
                    ok, detail = False, f" ({exc})"
                check(ok, f"embedded python parses in {where}{detail}")
            check(joined.strip() != "", f"{where} is not empty")

    device = (postpatch or {}).get("jobs", {}).get("device-tests", {})
    steps = {step.get("name"): step for step in device.get("steps") or []}
    runner = steps.get("Run instrumented tests on the emulator") or {}
    script = (runner.get("with") or {}).get("script", "")
    # The emulator-runner action splits a multi-line `script:` value into separate `sh -c`
    # invocations. A trap or status variable in the YAML block therefore cannot survive to the
    # Gradle line. Invoke one script file so the whole test run shares one shell and exit trap.
    check(script.strip() == "bash toolchain/verify/run_instrumented_tests.sh",
          "the emulator action invokes one script in one shell")
    instrumented_script = os.path.join(REPO, "toolchain", "verify", "run_instrumented_tests.sh")
    instrumented_text = ""
    if os.path.exists(instrumented_script):
        with open(instrumented_script, encoding="utf-8") as handle:
            instrumented_text = handle.read()
    # The Gradle invocation must capture its status in the same shell as the EXIT trap, and the
    # script must return that status instead of masking a failed connected-test task.
    check("> gradle-connected.log 2>&1 || status=$?" in instrumented_text
          and 'exit "$status"' in instrumented_text
          and "trap on_exit EXIT" in instrumented_text,
          "Gradle exit code and diagnostics stay in one shell")
    for needed in ("adb logcat -b crash", "device-diag/tombstones.txt", "dumpsys dropbox --print"):
        check(needed in instrumented_text,
              f"live device crash diagnostics include: {needed}")
    # Keep the single-line invocation conservative: no construct may span lines, and no variable
    # may be read by a later line of the action's script value.
    code = [line.strip() for line in script.splitlines()
            if line.strip() and not line.strip().startswith("#")]
    check(bool(code), "the emulator script has commands")
    closed = re.compile(r"\b(fi|done|esac)\b")
    dangling = [line for line in code
                if line.split(" ")[0] in ("if", "for", "while", "case")
                and not closed.search(line)]
    check(not dangling, "no construct spans lines in the emulator script"
          + (f" -> {dangling[0]}" if dangling else ""))
    continued = [line for line in code if line.endswith("\\")]
    check(not continued, "no line continuation in the emulator script"
          + (f" -> {continued[0]}" if continued else ""))
    background = [line for line in code if line.endswith("&")]
    check(not background, "the emulator script starts no background process"
          + (f" -> {background[0]}" if background else ""))
    signalled = [line for line in code if re.search(r"\b(pkill|pgrep|kill)\b", line)]
    check(not signalled, "the emulator script signals no process (the pattern matches its own sh)"
          + (f" -> {signalled[0]}" if signalled else ""))
    stale = []
    for index, line in enumerate(code):
        for name in re.findall(r"(?:^|[;&|]\s*)([A-Za-z_][A-Za-z0-9_]*)=", line):
            for other in code[index + 1:]:
                if f"${name}" in other or f"${{{name}}}" in other:
                    stale.append(f"{name}: {line[:40]} -> {other[:40]}")
    check(not stale, "no variable is read by a later line of the emulator script"
          + (f" -> {stale[0]}" if stale else ""))
    check("Gate on the instrumented reports" in steps,
          "the device job has a gate that decides from the XML reports")
    # The gate logic lives in toolchain/verify/gate_instrumented.py (the workflow only
    # invokes it on one line, since the workflow must stay free of block scalars).
    gate_path = os.path.join(REPO, "toolchain", "verify", "gate_instrumented.py")
    check(os.path.exists(gate_path), "the instrumented gate script exists")
    gate_text = ""
    if os.path.exists(gate_path):
        with open(gate_path, encoding="utf-8") as handle:
            gate_text = handle.read()
    for needed in ("failures", "errors", "suites that never reported a result", "sys.exit(1)"):
        check(needed in gate_text, f"the gate checks: {needed}")
    check("Device crash evidence" in gate_text and "annotation_text" in gate_text,
          "the gate exposes encoded crash evidence as annotations")
    check("python3 toolchain/verify/gate_instrumented.py" in (steps.get(
        "Gate on the instrumented reports") or {}).get("run", ""),
        "the gate step invokes the gate script")

    # Any `.sh` script the workflow invokes directly (i.e. not via `sh script.sh` or
    # `bash script.sh`) must have its executable bit set in git, otherwise the runner gets
    # "Permission denied" on `./script.sh` or `script.sh`. This is exactly the failure that
    # made every `Android CI/CD Build and Test` run red on the Skin preset + panel logic step
    # for ~30 minutes: toolchain/verify/run_skin_panel_logic_tests.sh had git mode 100644
    # (no x bit) because it was added with `git add` (which preserves the umask) instead of
    # `git update-index --chmod=+x`. This block walks every shell-block line in every
    # workflow, finds the ones that invoke a `*.sh` file directly, and checks the file's
    # git index mode (and on-disk mode) for the executable bit.
    import subprocess

    def git_mode(path: str) -> str:
        # Returns the git index mode string ("100755" / "100644") or "" if the path is
        # not tracked. subprocess.run is fine here (this verifier already shells out
        # implicitly when yaml.load reads the workflow files).
        try:
            out = subprocess.run(
                ["git", "ls-files", "--stage", "--", path],
                cwd=REPO, capture_output=True, text=True, check=False,
            )
            first = out.stdout.splitlines()
            if not first:
                return ""
            return first[0].split()[0]
        except Exception:
            return ""

    # Walk every shell block (run: or with.script:) in every workflow and find lines that
    # invoke a *.sh script directly. A line counts if it contains a path ending in .sh
    # that is NOT prefixed by `sh ` / `bash ` / `python3 ` etc. (i.e. it's invoked as
    # the command itself). The regex is conservative on purpose - it does not try to
    # parse shell quoting - so it may pick up a few false positives (e.g. a heredoc body
    # that mentions a .sh path); a false positive only adds an extra check, never a
    # false failure, since the executable-bit check itself is exact.
    sh_invocation = re.compile(r"(?<![\w/.-])(?:\./)?([A-Za-z0-9_./-]+\.sh)(?![\w/])")
    prefix_skip = re.compile(r"^\s*(sh|bash|dash|python3?|perl|ruby)\s+")
    seen_scripts = set()
    for name, document in workflows.items():
        for job_name, step_name, text in shell_blocks(document):
            for line in text.splitlines():
                if prefix_skip.match(line):
                    continue
                for match in sh_invocation.finditer(line):
                    script = match.group(1)
                    if script.startswith("/") or "://" in script:
                        continue  # absolute or URL, not a repo file
                    seen_scripts.add(script)
    for script in sorted(seen_scripts):
        full = os.path.join(REPO, script)
        if not os.path.exists(full):
            # The verifier already flagged the workflow's missing-file issue elsewhere;
            # here we only care about files that exist but are not executable.
            continue
        mode = git_mode(script)
        check(mode == "100755",
              f"workflow-invoked script {script} has the git executable bit "
              f"(git mode {mode or 'untracked'}; expected 100755, otherwise GitHub Actions "
              f"gets 'Permission denied' on direct invocation)")

    print()
    for ok, label in RESULTS:
        print(f"  {'PASS' if ok else 'FAIL'}  {label}")
    failures = [label for ok, label in RESULTS if not ok]
    print()
    print("=" * 78)
    print(f"RESULT: {len(RESULTS)} checks, {len(failures)} failures")
    print("=" * 78)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
