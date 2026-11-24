#!/usr/bin/env python3
"""Preview-canvas sizing drift guard ("the first clip looks zoomed out / smaller than normal").

## The bug this pins down

`EditorScreen.VideoPreviewSurface` sized the preview canvas with

    Modifier.fillMaxHeight(0.98f).aspectRatio(aspectRatio.ratio, matchHeightConstraintsFirst = true)

`Modifier.aspectRatio()` resolves its size by matching ONE incoming constraint and deriving the
other axis from the ratio (`AspectRatioNode.findSize`: `matchHeightConstraintsFirst` tries
`maxHeight` before `maxWidth`). Height first means "width = height x ratio", and the height was
already forced by `fillMaxHeight(0.98f)`. For a 16:9 project inside a portrait phone that asks for
a canvas ~2.1x wider than the preview area. The width-bound attempts can never win (they would
violate the forced height), so the modifier falls through to its `enforceConstraints = false`
branch, measures at the oversized size and only coerces the *reported* size in `layout()`. The
content stays oversized and is clipped: the user sees a narrow centre slice of the frame - the
"16:9 video appears zoomed out / smaller than normal, but the export is correct" report. 21:9 was
worse (2.8x), 1:1 overflowed by 72 dp, portrait ratios were merely narrower than necessary.

The correct rule is the largest box of the project aspect ratio that fits the area: `min(areaW,
areaH * ratio)` wide, and that / ratio tall. Both production call sites now use
`Modifier.previewCanvasSize(ratio)` -> `PreviewFit.containSize`, and the player layer's matrix uses
`PreviewFit.fitAxes` instead of inlining the same arithmetic a second time.

## What this script checks

  Part 1 (source contract) - reads the checked-in Kotlin and asserts:
    * the preview canvas does NOT use `aspectRatio(..., matchHeightConstraintsFirst = true)`,
    * the canvas, the cutout brush overlay and the motion-tracking overlay all size themselves with
      the one shared `previewCanvasSize(ratio)` modifier (they must share one rect, or the brush
      paints off the pixels it edits),
    * `previewCanvasSize` delegates to `PreviewFit.containSize` (one rule, not a third copy),
    * `applyTextureViewAspectFit` delegates to `PreviewFit.fitAxes`,
    * `PreviewFit` uses no Android / Compose types so the JVM harness can run it, and
    * the geometry unit test is wired into `toolchain/verify/run_logic_tests.sh` (SOURCES + runner).

  Part 2 (numeric simulation) - re-implements `findSize()` (transcribed from upstream Compose) and
  reproduces the OLD layout for a portrait phone, a tablet and a landscape phone; it proves the old
  chain produces a canvas wider than the preview area for every wide aspect ratio and that the new
  contain rule never does, while still touching the area edge (so it can never shrink again).

Run: python3 toolchain/verify/verify_preview_canvas.py
     python3 toolchain/verify/verify_preview_canvas.py --show-bug   # print the old layout table
"""

from __future__ import annotations

import argparse
import os
import re
import sys

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
EDITOR = os.path.join(REPO_ROOT, "app/src/main/java/com/example/ui/screens/EditorScreen.kt")
PREVIEW_FIT = os.path.join(REPO_ROOT, "app/src/main/java/com/example/domain/model/PreviewFit.kt")
PREVIEW_FIT_TEST = os.path.join(
    REPO_ROOT, "app/src/test/java/com/example/domain/model/PreviewFitTest.kt"
)
RUN_LOGIC_TESTS = os.path.join(REPO_ROOT, "toolchain/verify/run_logic_tests.sh")

FAILURES: list[str] = []


def fail(message: str) -> None:
    FAILURES.append(message)


def read(path: str) -> str:
    with open(path, "r", encoding="utf-8") as handle:
        return handle.read()


def strip_comments(source: str) -> str:
    """Drop Kotlin comments in ONE pass: the guard is about CALLS, not documentation.

    The fix's own KDoc explains the old `matchHeightConstraintsFirst = true` chain at length; a
    guard that matched comments would forbid documenting the bug it pins. A plain regex is not
    enough here: `EditorScreen.kt` contains MIME-type strings such as `"image/*"`, and a naive
    `/* ... */` strip would eat 70 kB of real code between two of them. So this walks the source
    with string/char-literal awareness and drops comments outside literals only; string contents
    (e.g. the `testTag` names the checks look for) are preserved.
    """
    out: list[str] = []
    i = 0
    n = len(source)
    while i < n:
        two = source[i : i + 2]
        ch = source[i]
        if two == "//":
            newline = source.find("\n", i)
            i = n if newline < 0 else newline
        elif two == "/*":
            end = source.find("*/", i + 2)
            i = n if end < 0 else end + 2
        elif ch in ('"', "'"):
            quote = ch
            start = i
            i += 1
            while i < n:
                if source[i] == "\\":
                    i += 2
                    continue
                if source[i] == quote:
                    i += 1
                    break
                i += 1
            out.append(source[start:i])
        else:
            out.append(ch)
            i += 1
    return "".join(out)


# --------------------------------------------------------------------------------------- part 1


def check_source_contract() -> None:
    editor = strip_comments(read(EDITOR))
    fit = strip_comments(read(PREVIEW_FIT))
    test = read(PREVIEW_FIT_TEST)
    runner = strip_comments(read(RUN_LOGIC_TESTS))

    # 1. The size-guessing form must be gone from the preview surface entirely: it is the overflow.
    if re.search(r"aspectRatio\([^)]*matchHeightConstraintsFirst\s*=\s*true", editor):
        fail(
            "EditorScreen.kt still calls aspectRatio(..., matchHeightConstraintsFirst = true). "
            "On the preview canvas (and its full-height siblings) that derives the width from a "
            "forced height and overflows the editor width -> the frame is centre-cropped and reads "
            "as zoomed out. Use Modifier.previewCanvasSize(ratio)."
        )

    # 2. The canvas, the cutout brush overlay and the tracking overlay must share one rect rule.
    #    `previewCanvasSize(` also matches its own declaration, so require the call plus 3 uses.
    call_sites = len(re.findall(r"\.previewCanvasSize\s*\(", editor))
    if call_sites < 3:
        fail(
            "the preview canvas and BOTH frame overlays (cutout brush, motion tracking) must be "
            f"sized with .previewCanvasSize(ratio); found {call_sites} call site(s)"
        )
    for overlay_tag in ('"cutout_brush_overlay"', '"motion_tracking_preview_overlay"'):
        tag_at = editor.find(overlay_tag)
        if tag_at < 0:
            fail(f"overlay {overlay_tag} is missing from EditorScreen.kt")
            continue
        # The modifier chain immediately above the tag must be the shared one.
        window = editor[max(0, tag_at - 400):tag_at]
        if ".previewCanvasSize(" not in window:
            fail(f"overlay {overlay_tag} must be sized with .previewCanvasSize(ratio)")

    # 3. The modifier must delegate to the single shared rule, not re-implement the maths.
    modifier_body = re.search(
        r"private fun Modifier\.previewCanvasSize\(.*?\n\}\n", editor, re.DOTALL
    )
    if not modifier_body:
        fail("Modifier.previewCanvasSize(ratio) is missing from EditorScreen.kt")
    else:
        body = modifier_body.group(0)
        if "PreviewFit.containSize" not in body:
            fail("Modifier.previewCanvasSize must delegate to PreviewFit.containSize (one rule)")
        if "Constraints.fixed" not in body:
            fail("Modifier.previewCanvasSize must measure its content at the contain size")

    # 4. The player-layer matrix must use the shared helper too (no second copy of the FIT maths).
    fit_body = re.search(
        r"private fun applyTextureViewAspectFit\(.*?\n\}\n", editor, re.DOTALL
    )
    if not fit_body:
        fail("applyTextureViewAspectFit is missing from EditorScreen.kt")
    elif "PreviewFit.fitAxes" not in fit_body.group(0):
        fail(
            "applyTextureViewAspectFit must use PreviewFit.fitAxes so the player layer, the "
            "compositor and the tests cannot drift apart"
        )

    # 5. PreviewFit must stay pure Kotlin so run_logic_tests.sh can execute it on a plain JVM.
    for banned in ("import android.", "import androidx.", "import com.example.domain.model.VideoClip"):
        if banned in fit:
            fail(f"PreviewFit.kt must stay pure geometry but imports {banned.strip()}")
    for required in ("fun containSize(", "fun fitAxes(", "fun fitScale(", "fun containsProjectCanvas("):
        if required not in fit:
            fail(f"PreviewFit.kt is missing {required}")

    # 6. The geometry must actually be executed by the harness, next to its sources.
    if "com/example/domain/model/PreviewFit.kt" not in runner:
        fail("run_logic_tests.sh SOURCES must include the production PreviewFit.kt")
    if "com/example/domain/model/PreviewFitTest.kt" not in runner:
        fail("run_logic_tests.sh SOURCES must include PreviewFitTest.kt")
    if "com.example.domain.model.PreviewFitTest" not in runner:
        fail("run_logic_tests.sh must name com.example.domain.model.PreviewFitTest in its runner list")
    if "class PreviewFitTest" not in test:
        fail("PreviewFitTest.kt is missing its PreviewFitTest class")


# --------------------------------------------------------------------------------------- part 2

INF = 10**9


def find_size(
    ratio: float,
    match_height_first: bool,
    min_w: int,
    max_w: int,
    min_h: int,
    max_h: int,
):
    """Transcribed from androidx.compose.foundation.layout.AspectRatioNode.findSize()."""

    def satisfied(w: int, h: int) -> bool:
        return min_w <= w <= max_w and min_h <= h <= max_h

    def try_max_w(enforce: bool):
        if max_w != INF:
            h = round(max_w / ratio)
            if h > 0 and (not enforce or satisfied(max_w, h)):
                return max_w, h
        return 0, 0

    def try_max_h(enforce: bool):
        if max_h != INF:
            w = round(max_h * ratio)
            if w > 0 and (not enforce or satisfied(w, max_h)):
                return w, max_h
        return 0, 0

    def try_min_w(enforce: bool):
        w = min_w
        h = round(w / ratio)
        if h > 0 and (not enforce or satisfied(w, h)):
            return w, h
        return 0, 0

    def try_min_h(enforce: bool):
        h = min_h
        w = round(h * ratio)
        if w > 0 and (not enforce or satisfied(w, h)):
            return w, h
        return 0, 0

    order = (
        (try_max_h, try_max_w, try_min_h, try_min_w)
        if match_height_first
        else (try_max_w, try_max_h, try_min_w, try_min_h)
    )
    for enforce in (True, False):
        for attempt in order:
            size = attempt(enforce)
            if size != (0, 0):
                return size, ("constrained" if enforce else "UNENFORCED (overflows)")
    return (0, 0), "unsatisfiable"


def old_preview_canvas(box_w: int, box_h: int, ratio: float):
    """`fillMaxHeight(0.98f).aspectRatio(ratio, matchHeightConstraintsFirst = true)` in a Column."""
    forced_h = round(box_h * 0.98)
    # In a Column child the width constraint is MAX (INF); the height is forced by fillMaxHeight,
    # and since the parent height is fixed, the child may not exceed it.
    return find_size(ratio, True, 0, INF, forced_h, forced_h)


def contain_size(area_w: float, area_h: float, ratio: float):
    """The rule that replaces it: largest box of `ratio` that fits the area."""
    if area_w <= 0 or area_h <= 0:
        return 0.0, 0.0
    if area_w / ratio <= area_h:
        return area_w, area_w / ratio
    return area_h * ratio, area_h


AREAS = {
    "portrait phone (393x465 dp of preview space)": (393, 465),
    "tablet portrait (800x900 dp)": (800, 900),
    "landscape phone (851x600 dp)": (851, 600),
}

RATIOS = {
    "9:16": 9 / 16,
    "16:9": 16 / 9,
    "1:1": 1.0,
    "4:5": 4 / 5,
    "4:3": 4 / 3,
    "21:9": 21 / 9,
}


def simulate(show_bug: bool) -> None:
    rows = []
    for area_name, (box_w, box_h) in AREAS.items():
        for ratio_name, ratio in RATIOS.items():
            (old_w, old_h), how = old_preview_canvas(box_w, box_h, ratio)
            new_w, new_h = contain_size(box_w, box_h, ratio)

            # The old chain is proven broken whenever its canvas is wider than the preview area: the
            # overflowing sides are clipped, so the frame is centre-cropped. Every aspect wider than
            # the AREA's own aspect overflows this way (not just ratio > 1: a 4:3 canvas overflows a
            # landscape phone's column too, and 1:1 overflows a portrait phone's).
            old_overflows = old_w > box_w + 1
            area_aspect = box_w / box_h
            if ratio > area_aspect and not old_overflows:
                fail(
                    f"{ratio_name} in {area_name} should have overflowed the old chain but did not "
                    f"({old_w}x{old_h} in {box_w}x{box_h}) - the simulation drifted from Compose"
                )
            if ratio < area_aspect and old_overflows:
                fail(f"{ratio_name} in {area_name} overflowed unexpectedly ({old_w} > {box_w})")

            # The new rule must fit and must use the space it has.
            if new_w > box_w + 1.5 or new_h > box_h + 1.5:
                fail(
                    f"contain rule overflows: {ratio_name} in {area_name} -> "
                    f"{new_w:.0f}x{new_h:.0f}"
                )
            touches_x = abs(new_w - box_w) <= 1.5
            touches_y = abs(new_h - box_h) <= 1.5
            if not (touches_x or touches_y):
                fail(
                    f"contain rule leaves unused space on both axes: {ratio_name} in {area_name} "
                    f"-> {new_w:.0f}x{new_h:.0f} inside {box_w}x{box_h}"
                )
            aspect_ok = abs((new_w / new_h) - ratio) <= 0.01 * ratio
            if not aspect_ok:
                fail(f"contain rule broke the aspect: {ratio_name} -> {new_w:.2f}x{new_h:.2f}")

            rows.append((area_name, ratio_name, old_w, old_h, how, new_w, new_h))

    if show_bug:
        print("area / ratio | old canvas (fillMaxHeight + matchHeightConstraintsFirst) | new canvas")
        for area_name, ratio_name, old_w, old_h, how, new_w, new_h in rows:
            print(
                f"  {area_name:44} {ratio_name:>5} | {old_w:>5}x{old_h:<4} {how:<26} "
                f"| {new_w:>6.0f}x{new_h:<6.0f}"
            )
        print()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--show-bug",
        action="store_true",
        help="print the old (buggy) canvas layout next to the fixed one",
    )
    args = parser.parse_args()

    for path in (EDITOR, PREVIEW_FIT, PREVIEW_FIT_TEST, RUN_LOGIC_TESTS):
        if not os.path.isfile(path):
            print(f"missing file: {path}", file=sys.stderr)
            return 2

    check_source_contract()
    simulate(args.show_bug)

    if FAILURES:
        print("PREVIEW CANVAS GUARD: FAIL")
        for failure in FAILURES:
            print(f"  - {failure}")
        return 1

    print("PREVIEW CANVAS GUARD: PASS")
    print("  source: previewCanvasSize(ratio) on the canvas + both overlays; PreviewFit.containSize")
    print("  source: applyTextureViewAspectFit -> PreviewFit.fitAxes; no matchHeightConstraintsFirst")
    print(f"  numeric: {len(AREAS) * len(RATIOS)} layouts contain in the area and touch an edge")
    return 0


if __name__ == "__main__":
    sys.exit(main())
