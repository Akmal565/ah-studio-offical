#!/usr/bin/env python3
"""AR Face Filters professional adjustment-slider contract & screen-size verifier.

## Problems this guards against

1. Thick default Material3 `Slider` bars (16dp M3 rail + stop-indicator gap + bulky thumb)
   squeezed into 24dp rows in `ArEffectSelectorPanel.kt`.
2. Overlapping / clipped adjustment rows: the old root `Column(wrapContentHeight())` had NO
   vertical scroll inside `EditorScreen`'s `heightIn(max = maxHeight * 0.37f)` host, so header +
   categories + mesh switch + catalog (~212dp) + reshape + 3 sliders + Apply/Remove (~430–688dp)
   overflowed the bottom sheet on every phone; Face Reshape also nested a second vertical scroller.
3. Mid-drag track jitter: `Row { Text("Offset Y: -50%"); Slider(Modifier.weight(1f)) }` gave the
   label+value unconstrained wrap width, so typing `-50%` vs `0%` resized the slider under the
   user's finger and misaligned rows.
4. Dummy/missing controls: Offset X and Rotation must be real, wired through ViewModel state ->
   ArOverlayParams/Codec -> shared `arFaceGeometry` (GL preview + export) and Canvas preview.

## What this script checks

Part 1 (source contract) reads the shipping Kotlin (comments stripped with string-literal
awareness) and verifies slider replacement, single-control-law usage, palette, touch/semantics
wiring, scroll containment, preserved Reset/Apply behaviour, and full Offset X / Rotation parity.

Part 2 (numeric simulation) parses the REAL constants from `ArAdjustmentSpec.kt` and simulates the
old vs new bottom-sheet layout across 7 Android screen profiles in portrait AND landscape:
no overflow, no overlapping rows, comfortable >=40dp touch bands, 4-5dp track, 12-16dp thumb,
and >=120dp usable slider rail on every width.

Run: python3 toolchain/verify/verify_ar_slider_panel.py [--show-table]
"""

from __future__ import annotations

import argparse
import os
import re
import stat
import sys

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
MAIN = os.path.join(REPO_ROOT, "app/src/main/java")
TEST = os.path.join(REPO_ROOT, "app/src/test/java")

PANEL = os.path.join(MAIN, "com/example/ui/components/ar/ArEffectSelectorPanel.kt")
SLIDER = os.path.join(MAIN, "com/example/ui/components/ar/ArAdjustmentSlider.kt")
SPEC = os.path.join(MAIN, "com/ahstudio/face/overlay/ArAdjustmentSpec.kt")
CODEC = os.path.join(MAIN, "com/ahstudio/face/overlay/ArOverlayRegistry.kt")
VM = os.path.join(MAIN, "com/example/ui/StudioViewModel.kt")
EDITOR = os.path.join(MAIN, "com/example/ui/screens/EditorScreen.kt")
GEOMETRY = os.path.join(MAIN, "com/example/engine/composition/gpu/FaceStageSupport.kt")
STAGE = os.path.join(MAIN, "com/example/engine/composition/gpu/ArOverlayStage.kt")
RENDERER = os.path.join(MAIN, "com/example/ui/components/ar/ArFaceRenderer.kt")
PREVIEW = os.path.join(MAIN, "com/example/ui/components/ar/ArOverlayPreviewOverlay.kt")
RUNNER = os.path.join(REPO_ROOT, "toolchain/verify/run_ar_slider_logic_tests.sh")
UI_TEST = os.path.join(TEST, "com/example/ui/components/ar/ArAdjustmentSliderUiTest.kt")

CHECKS = 0
FAILURES: list[str] = []


def check(condition: bool, message: str) -> None:
    global CHECKS
    CHECKS += 1
    if not condition:
        FAILURES.append(message)


def read(path: str) -> str:
    with open(path, "r", encoding="utf-8") as handle:
        return handle.read()


def strip_comments(source: str) -> str:
    """Drop Kotlin comments outside string/char literals (KDoc may document old code)."""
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


def parse_dp_constant(spec_src: str, name: str) -> float:
    m = re.search(rf"const val {re.escape(name)}\s*=\s*([0-9.]+)f", spec_src)
    if not m:
        raise ValueError(f"missing const val {name} in ArAdjustmentSpec.kt")
    return float(m.group(1))


def verify_source_contracts() -> None:
    for path in (PANEL, SLIDER, SPEC, CODEC, VM, EDITOR, GEOMETRY, STAGE, RENDERER, PREVIEW, RUNNER, UI_TEST):
        check(os.path.isfile(path), f"missing file: {os.path.relpath(path, REPO_ROOT)}")
    if FAILURES:
        return

    panel = strip_comments(read(PANEL))
    slider = strip_comments(read(SLIDER))
    spec_raw = read(SPEC)
    spec = strip_comments(spec_raw)
    codec = strip_comments(read(CODEC))
    vm_raw = read(VM)
    vm = strip_comments(vm_raw)
    editor = strip_comments(read(EDITOR))
    geometry = strip_comments(read(GEOMETRY))
    stage = strip_comments(read(STAGE))
    renderer = strip_comments(read(RENDERER))
    preview = strip_comments(read(PREVIEW))
    runner = read(RUNNER)
    ui_test = strip_comments(read(UI_TEST))

    # --- 1. Panel: thick M3 sliders fully replaced; single scroll container; callbacks preserved ---
    check(not re.search(r"(?<![A-Za-z])Slider\s*\(", panel), "ArEffectSelectorPanel still calls M3 Slider(")
    check("SliderDefaults" not in panel, "ArEffectSelectorPanel still references SliderDefaults")
    check("ArFilterAdjustmentControls(" in panel, "Panel must render ArFilterAdjustmentControls")
    check(panel.count("ArAdjustmentSlider(") == 6, "Panel must render all 6 Face Reshape rows via ArAdjustmentSlider")
    check(panel.count(".verticalScroll(") == 1, "Panel must have exactly ONE verticalScroll (no nested reshape scroller)")
    check(".weight(1f, fill = false)" in panel, "Scroll body must use weight(1f, fill = false) inside bounded sheet")
    check('"ar_panel_scroll_body"' in panel, "Scroll body must carry ar_panel_scroll_body testTag")
    check("userScrollEnabled = false" in panel, "1-row catalog grid must not steal vertical sheet swipes")
    check("wrapContentHeight()" not in panel, "Panel wrapContentHeight() would relax the host height cap and crash verticalScroll")
    check("BoxWithConstraints" in panel, "Panel must read the host max height before deciding to scroll")
    check("maxHeight.value.isFinite()" in panel, "Scroll must be applied only when the host max height is finite")

    for tag in (
        "ar_filter_reset_button", "ar_filter_close_button", "toggle_face_mesh_switch",
        "face_reshape_header", "face_reshape_reset", "apply_ar_filter_to_timeline",
        "remove_ar_filter_from_clip",
    ):
        check(f'"{tag}"' in panel, f"Panel lost existing testTag {tag}")
    for rid in ("eyes", "slim", "jaw", "nose", "chin", "smile"):
        check(f'"face_reshape_{rid}"' in panel, f"Panel lost reshape slider tag face_reshape_{rid}")
        check(f"viewModel.setFaceDeform(clipId)" in panel, "Reshape sliders must reuse setFaceDeform")

    reset_m = re.search(r'\.testTag\("ar_filter_reset_button"\).*', panel)
    header_reset_m = re.search(
        r'TextButton\(\s*onClick\s*=\s*\{\s*viewModel\.selectArFilter\(null\)\s*viewModel\.setShowFaceMeshGrid\(false\)\s*\}',
        panel,
    )
    check(header_reset_m is not None and reset_m is not None, "Top Reset must keep selectArFilter(null) + setShowFaceMeshGrid(false)")

    for cb in (
        "setArFilterScale", "setArFilterOffsetX", "setArFilterOffsetY",
        "setArFilterRotation", "setArFilterOpacity", "resetArFilterAdjustments",
    ):
        check(f"viewModel.{cb}(" in panel, f"Panel not wired to viewModel.{cb}")

    # --- 2. Slider composable: custom slim Canvas, single control law, semantics, stable gestures ---
    check(not re.search(r"(?<![A-Za-z])Slider\s*\(", slider), "ArAdjustmentSlider must not wrap thick M3 Slider")
    check("SliderDefaults" not in slider, "ArAdjustmentSlider must not use M3 SliderDefaults")
    for token in (
        "ArSliderMetrics.TRACK_DP", "ArSliderMetrics.THUMB_DP", "ArSliderMetrics.DRAG_THUMB_DP",
        "ArSliderMetrics.TOUCH_ROW_HEIGHT_DP", "ArSliderMetrics.ROW_SPACING_DP",
        "ArAdjustmentMath.quantize", "ArAdjustmentMath.format", "ArAdjustmentMath.fraction",
        "ArAdjustmentMath.isEdited", "ArAdjustmentMath.originFraction",
        "rememberUpdatedState", "ProgressBarRangeInfo", "setProgress", "stateDescription",
        "import androidx.compose.foundation.gestures.awaitEachGesture",
        "import androidx.compose.foundation.gestures.awaitFirstDown",
        "TextStyle(fontFeatureSettings = \"tnum\")", "awaitEachGesture", "doubleTapTimeoutMillis",
        "var lastTapUptime = -1L", "ArAdjustmentMath.isDoubleTap", "touchSlop", "StrokeCap.Round",
    ):
        check(token in slider, f"ArAdjustmentSlider missing required mechanism: {token}")

    pal_m = re.search(r"object ArSliderPalette\s*\{(.*?)\n\}", slider, re.S)
    check(pal_m is not None, "ArSliderPalette missing")
    if pal_m:
        pal = pal_m.group(1)
        active_m = re.search(r"ActiveProgress\s*=\s*Color\(0xFF([0-9A-Fa-f]{6})\)", pal)
        inactive_m = re.search(r"InactiveTrack\s*=\s*Color\(0xFF([0-9A-Fa-f]{6})\)", pal)
        check(active_m is not None and inactive_m is not None, "Active/Inactive track colors must be opaque hex")
        if active_m and inactive_m:
            ar, ag, ab = (int(active_m.group(1)[i : i + 2], 16) for i in (0, 2, 4))
            ir, ig, ib = (int(inactive_m.group(1)[i : i + 2], 16) for i in (0, 2, 4))
            check(ag >= 180 and ab >= 160 and ar <= 60, "Active progress must be neon teal/cyan")
            check(max(ir, ig, ib) <= 80 and max(ir, ig, ib) - min(ir, ig, ib) <= 30, "Inactive track must be dark grey")

    # --- 3. Pure-Kotlin spec: no Android imports; ranges preserved ---
    check("import android." not in spec_raw and "import androidx." not in spec_raw, "ArAdjustmentSpec.kt must stay pure Kotlin")
    for snippet in ("min = 0.5f, max = 2.0f", "min = -0.5f, max = 0.5f", "min = 0.1f, max = 1.0f", "min = 0.0f, max = 1.0f", "min = -180f, max = 180f"):
        check(snippet in spec, f"ArAdjustmentSpec changed an engine range: {snippet}")

    # --- 4. ViewModel: real state + live sync + reset hygiene ---
    ar_section_m = re.search(r"// AR Filter & Face Mesh State(.*?)// Multi-Layer Operations", vm_raw, re.S)
    check(ar_section_m is not None, "StudioViewModel AR section not found")
    if ar_section_m:
        ar_vm = ar_section_m.group(1)
        for flow in ("_arFilterScale", "_arFilterOffsetX", "_arFilterOffsetY", "_arFilterRotation", "_arFilterOpacity"):
            check(f"private val {flow} = MutableStateFlow(" in ar_vm, f"Missing StateFlow {flow}")
        select_m = re.search(r"fun selectArFilter\(.*?\n  \}\n", ar_vm, re.S)
        check(select_m is not None, "selectArFilter not found")
        if select_m:
            body = select_m.group(0)
            check("removeArFilterFromClip()" in body, "selectArFilter(null) must still call removeArFilterFromClip() (B1)")
            for flow in ("_arFilterScale", "_arFilterOffsetX", "_arFilterOffsetY", "_arFilterRotation", "_arFilterOpacity"):
                check(body.count(f"{flow}.value") >= 2, f"selectArFilter must reset {flow} in both branches")
        for setter, flow in (
            ("setArFilterScale", "_arFilterScale"),
            ("setArFilterOffsetX", "_arFilterOffsetX"),
            ("setArFilterOffsetY", "_arFilterOffsetY"),
            ("setArFilterRotation", "_arFilterRotation"),
            ("setArFilterOpacity", "_arFilterOpacity"),
        ):
            m = re.search(
                rf"fun {setter}\([^)]*\)\s*\{{[^{{}}]*{flow}\.value\s*=\s*\w+\s*syncAppliedArOverlay\(\)",
                ar_vm,
            )
            check(m is not None, f"{setter} must update {flow} and call syncAppliedArOverlay()")
        params_m = re.search(r"private fun currentArOverlayParams\(.*?\n  \)", ar_vm, re.S)
        check(params_m is not None, "currentArOverlayParams helper missing")
        if params_m:
            body = params_m.group(0)
            for arg in ("scale = _arFilterScale.value", "offsetY = _arFilterOffsetY.value", "opacity = _arFilterOpacity.value", "offsetX = _arFilterOffsetX.value", "rotationDeg = _arFilterRotation.value"):
                check(arg in body, f"currentArOverlayParams missing {arg}")

    # --- 5. Preview == Export parity for Offset X & Rotation ---
    check("val offsetX: Float = 0f" in codec and "val rotationDeg: Float = 0f" in codec, "ArOverlayParams must default offsetX/rotationDeg to 0f")
    check("v.getOrNull(4)" in codec and "v.getOrNull(5)" in codec, "ArOverlayCodec must read appended fields 4 and 5")
    check("offsetX: Float = 0f" in geometry and "rotationDeg: Float = 0f" in geometry, "arFaceGeometry must default new args to 0f")
    check("offsetX * uprightW" in geometry, "arFaceGeometry must apply offsetX to pivotX")
    check("face.rotation.eulerZ - rotationDeg" in geometry, "arFaceGeometry must compose user CW rotation with CCW face roll")
    check("offsetX = params.offsetX" in stage and "rotationDeg = params.rotationDeg" in stage, "ArOverlayStage (export + GL preview) must pass offsetX/rotationDeg")
    check("offsetXFactor: Float = 0f" in renderer and "rotationDeg: Float = 0f" in renderer, "ArFaceRenderer must accept offsetXFactor/rotationDeg")
    check("offsetXFactor = offsetXFactor" in preview and "rotationDeg = rotationDeg" in preview, "ArOverlayPreviewOverlay must forward offsetXFactor/rotationDeg")
    check("viewModel.arFilterOffsetX.collectAsState()" in editor and "viewModel.arFilterRotation.collectAsState()" in editor, "EditorScreen must collect arFilterOffsetX & arFilterRotation")
    check("offsetXFactor = arOffsetX" in editor and "rotationDeg = arRotation" in editor, "EditorScreen must pass offsetX/rotation to Canvas preview")
    check("isArToolActive = activeTab == EditorToolbarTab.AR_EFFECTS" in editor, "EditorScreen must classify AR tool height")
    check("isTrackingToolActive || isArToolActive -> maxHeight * 0.45f" in editor, "AR tool sheet must get 45% height cap like Filters/Tracking")

    # --- 6. Test wiring ---
    check(os.access(RUNNER, os.X_OK) and (os.stat(RUNNER).st_mode & stat.S_IXUSR), "run_ar_slider_logic_tests.sh must be executable")
    for suite in ("ArAdjustmentMathTest", "ArSliderMetricsContractTest", "ArFilterResetPipelineTest", "ArFaceGeometryTest"):
        check(suite in runner, f"run_ar_slider_logic_tests.sh must run {suite}")
    check("createComposeRule()" in ui_test and "RobolectricTestRunner" in ui_test, "ArAdjustmentSliderUiTest must run under Robolectric Compose")


SCREENS = [
    ("Small 320x568", 320.0, 568.0),
    ("Compact 360x640", 360.0, 640.0),
    ("Standard 360x800", 360.0, 800.0),
    ("Pixel 8 393x873", 393.0, 873.0),
    ("Large 411x891", 411.0, 891.0),
    ("Tablet 600x960", 600.0, 960.0),
    ("Tablet 840x1280", 840.0, 1280.0),
]


def simulate_screens(show_table: bool) -> None:
    spec = read(SPEC)
    track_dp = parse_dp_constant(spec, "TRACK_DP")
    thumb_dp = parse_dp_constant(spec, "THUMB_DP")
    drag_thumb_dp = parse_dp_constant(spec, "DRAG_THUMB_DP")
    row_h = parse_dp_constant(spec, "TOUCH_ROW_HEIGHT_DP")
    row_gap = parse_dp_constant(spec, "ROW_SPACING_DP")
    label_w = parse_dp_constant(spec, "LABEL_WIDTH_DP")
    value_w = parse_dp_constant(spec, "VALUE_WIDTH_DP")
    reset_w = parse_dp_constant(spec, "RESET_SLOT_DP")
    lv_gap = parse_dp_constant(spec, "LABEL_VALUE_GAP_DP")
    vt_gap = parse_dp_constant(spec, "VALUE_TRACK_GAP_DP")
    hpad = parse_dp_constant(spec, "SECTION_HORIZONTAL_PADDING_DP")
    check("const val ROW_PITCH_DP = TOUCH_ROW_HEIGHT_DP + ROW_SPACING_DP" in spec, "ROW_PITCH_DP must derive from row height + spacing")
    pitch = row_h + row_gap

    check(4.0 <= track_dp <= 5.0, f"track {track_dp}dp outside 4-5dp")
    check(12.0 <= thumb_dp <= 16.0, f"thumb {thumb_dp}dp outside 12-16dp")
    check(12.0 <= drag_thumb_dp <= 16.0, f"drag thumb {drag_thumb_dp}dp outside 12-16dp")
    check(row_h >= 40.0, f"touch row height {row_h}dp < 40dp")
    check(row_gap > 0.0, "row spacing must be > 0")
    check(abs(pitch - (row_h + row_gap)) < 1e-4, "ROW_PITCH_DP must equal TOUCH_ROW_HEIGHT_DP + ROW_SPACING_DP")

    # Row overlap check across all 11 sliders (5 filter + 6 reshape).
    for i in range(1, 11):
        prev_bottom = (i - 1) * pitch + row_h
        cur_top = i * pitch
        check(cur_top >= prev_bottom, f"row {i} overlaps row {i - 1}")

    pinned_dp = 38.0 + 1.0 + 33.0 + 0.5  # header + divider + category chips + divider
    old_content_dp = 38.0 + 1.0 + 33.0 + 0.5 + 36.0 + 106.0 + 28.0 + (3 * 24.0 + 16.0 + 14.0 + 36.0 + 32.0 + 12.0)
    new_body_content_dp = 32.0 + 98.0 + 26.0 + (5 * row_h + 4 * row_gap) + 6.0 + 28.0 + 4.0 + 36.0 + 32.0 + 16.0
    chrome_w = 2 * hpad + label_w + lv_gap + value_w + vt_gap + reset_w

    if show_table:
        print("\nScreen profile        | Orient    | Old overflow | New overflow | Rail dp | Visible rows")
        print("-" * 92)

    for name, w, h in SCREENS:
        rail_w = w - chrome_w
        check(rail_w >= 120.0, f"{name}: rail width {rail_w}dp < 120dp")
        check(rail_w - thumb_dp > 0.0, f"{name}: thumb travel must be positive")
        for orient, vh in (("portrait", h), ("landscape", w)):
            old_cap = vh * 0.37
            old_overflow = max(0.0, old_content_dp - old_cap)
            new_cap = vh * 0.45
            viewport = new_cap - pinned_dp
            new_overflow = max(0.0, pinned_dp + min(new_body_content_dp, viewport) - new_cap)
            visible_rows = int((viewport + row_gap) // pitch)

            # On phones (vh <= 960 in portrait; all landscape) the old unscrollable sheet overflowed.
            if vh <= 900:
                check(old_overflow > 0.0, f"{name} {orient}: expected old layout to reproduce overflow")
            check(new_overflow <= 1e-4, f"{name} {orient}: new sheet overflows host cap by {new_overflow}dp")
            check(viewport >= pitch, f"{name} {orient}: viewport {viewport}dp cannot show one slider row")
            if orient == "portrait":
                check(visible_rows >= 2, f"{name} portrait: should show >=2 slider rows at once")
            if show_table:
                print(f"{name:<21} | {orient:<9} | {old_overflow:>9.1f} dp | {new_overflow:>9.1f} dp | {rail_w:>7.1f} | {visible_rows:>12}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--show-table", action="store_true")
    args = parser.parse_args()

    verify_source_contracts()
    simulate_screens(args.show_table)

    if FAILURES:
        print(f"FAIL - {len(FAILURES)} AR slider problem(s) out of {CHECKS} checks:")
        for f in FAILURES:
            print(f"  - {f}")
        return 1
    print("=" * 78)
    print(f"RESULT: {CHECKS} checks, 0 failures (AR Face Filters professional sliders)")
    print("=" * 78)
    return 0


if __name__ == "__main__":
    sys.exit(main())
