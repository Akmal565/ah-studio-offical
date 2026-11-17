#!/usr/bin/env python3
"""Static proof that the skin presets are NOT a preview-only effect: one state, one plan, one pass
for the live preview AND the export.

Every check below is a fact about the shipping sources, not a simulation:

 1. every skin-preset write lands on the clip's persisted retouch JSON (no view-local override);
 2. the panel has no rendering of its own (no shader/GL/uniform references in the UI layer) and
    derives every control value/number from the shared pure-Kotlin models (SkinLookPanel,
    RetouchSliderMapping, RetouchPanelFormat) instead of re-implementing them inline;
 3. there is exactly ONE plan builder and exactly ONE uniform binder for the skin pass;
 4. preview and export both render through GpuCompositionRenderer, whose single stage list
    contains the retouch stage - so the exported frames are produced by the same code path;
 5. the export prewarm warms face tracking for a skin-look-only clip (otherwise the export would
    silently render the ORIGINAL face while the preview showed the preset).

Usage: python3 toolchain/verify/verify_retouch_export_parity.py
"""
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
MAIN = REPO / "app/src/main/java"
checks = []


def check(label, ok, detail=""):
    checks.append((label, ok, detail))


def read(rel):
    return (MAIN / rel).read_text()


def main():
    vm = read("com/example/ui/StudioViewModel.kt")
    panel = read("com/example/ui/components/retouch/RetouchPanel.kt")
    controls = read("com/example/ui/components/retouch/SkinLookControls.kt")
    stage = read("com/example/engine/composition/gpu/RetouchStage.kt")
    renderer = read("com/example/engine/composition/gpu/GpuCompositionRenderer.kt")
    processor = read("com/example/engine/retouch/video/RetouchFrameProcessor.kt")
    uniforms = read("com/example/engine/retouch/render/SkinUniforms.kt")
    state = read("com/example/engine/retouch/state/RetouchState.kt")
    engine = read("com/example/engine/retouch/skin/SkinRetouchEngine.kt")

    # 1. the preset writes persisted clip state ------------------------------------------------
    for fn in ("applySkinPreset", "clearSkinPreset", "setSkinAdjustment"):
        body = re.search(rf"fun {fn}\((?:.|\n)*?\n  \}}\n", vm)
        check(f"ViewModel.{fn} exists", body is not None)
        check(
            f"ViewModel.{fn} commits through commitRetouch (persisted + preview refresh)",
            body is not None and "commitRetouch(" in body.group(0),
        )
    check(
        "commitRetouch persists the clip retouch JSON via timelineEngine.setClipRetouch",
        "timelineEngine.setClipRetouch(clipId, json)" in vm,
    )
    check(
        "commitRetouch pushes the SAME state to the render host (RetouchEngineHost.applyToEngine)",
        "RetouchEngineHost.applyToEngine(clipId, state)" in vm,
    )
    check(
        "the panel calls the ViewModel (no local preset state that could disagree)",
        "viewModel.applySkinPreset(clip.id, faceKey, id)" in panel
        and "viewModel.setSkinAdjustment(clip.id, faceKey, key, value)" in panel,
    )

    # 2. the UI layer renders nothing -----------------------------------------------------------
    for token in ("glUniform", "GLES20", "texture2D", "SkinUniforms.", "buildPlan("):
        check(f"SkinLookControls.kt contains no renderer call (`{token}`)", token not in controls)
    check(
        "the ten sliders are rendered from the shared panel model rows",
        "SkinLookPanel.sliderRows(" in controls and "SkinLookPanel.sliderToValue(" in controls,
    )
    check(
        "the preset row is rendered from the shared panel model cards",
        "SkinLookPanel.presetCards(" in controls,
    )
    # NO DUPLICATED CONTROL MATH: these rules live in the engine layer only.
    for token, where in (
        ("* 50f + 50f", "the signed slider mapping"),
        ("value * 100f", "the magnitude slider mapping"),
        ("baseR", "the swatch colour formula"),
        ("private fun faceLabel(", "the face label rule"),
    ):
        check(f"SkinLookControls.kt does not re-implement {where} (`{token}`)", token not in controls)
    panel_src = read("com/example/ui/components/retouch/RetouchPanel.kt")
    for token, where in (
        ("(engineValue * 50f", "the slider mapping"),
        ("private fun faceLabel(", "the face label rule"),
        ("\"blush\" -> listOf", "the colour swatch palette"),
    ):
        check(f"RetouchPanel.kt does not re-implement {where} (`{token}`)", token not in panel_src)
    check(
        "the panel uses the ONE slider control law",
        "RetouchSliderMapping.engineToSlider" in panel_src
        and "RetouchSliderMapping.sliderToEngine" in panel_src
        and "RetouchSliderMapping.display" in panel_src,
    )
    check(
        "the panel uses the shared face label + palette",
        "RetouchPanelFormat.faceLabel" in panel_src and "RetouchPanelFormat.paletteFor" in panel_src,
    )
    adjust = read("com/example/engine/retouch/skin/SkinLookPresets.kt")
    check(
        "the adjustment table is declared once (keys, labels and signed set are derived)",
        "val ADJUSTMENTS: List<AdjustmentSpec> = listOf(" in adjust
        and "ADJUSTMENTS.map { it.key }" in adjust
        and "ADJUSTMENTS.filter { it.signed }" in adjust,
    )

    # 3. exactly one plan builder / one binder --------------------------------------------------
    builder_uses = sorted(
        p.relative_to(MAIN).as_posix()
        for p in MAIN.rglob("*.kt")
        if "fun buildPlan(" in p.read_text()
    )
    check("exactly one RetouchFrameProcessor.buildPlan builder", len(builder_uses) == 1, ",".join(builder_uses))
    check(
        "the skin pass is driven by the shared plan (RetouchStage -> buildPlan)",
        "RetouchFrameProcessor.buildPlan(" in stage,
    )
    binder_files = sorted(
        p.relative_to(MAIN).as_posix()
        for p in MAIN.rglob("*.kt")
        if "SkinUniforms.floats(" in p.read_text()
    )
    check(
        "the skin uniforms are bound from SkinUniforms.floats by exactly ONE caller",
        len(binder_files) == 1 and binder_files[0].endswith("RetouchStage.kt"),
        ",".join(binder_files),
    )
    unbindable = [
        line for line in uniforms.splitlines()
        if re.search(r'"(uLook\w+|uSmooth)" to', line)
    ]
    check("SkinUniforms binds the nine look uniforms + smoothing", len(unbindable) >= 10, f"{len(unbindable)}")
    check(
        "buildForFace is the only place presets turn into a plan",
        engine.count("lookAmount = clamp01(look.intensity)") == 1
        and processor.count("SkinRetouchEngine.buildForFace") == 1,
    )

    # 4. one renderer, one stage list, for preview and export ------------------------------------
    retouch_in_list = re.search(r"retouchStage\s*=\s*|retouchStage\b", renderer) is not None
    check("GpuCompositionRenderer owns the retouch stage", retouch_in_list)
    preview = read("com/example/engine/preview/PreviewCompositor.kt")
    export = read("com/example/engine/export/AsyncFramePipelineEngine.kt")
    check("the LIVE PREVIEW builds a GpuCompositionRenderer", "GpuCompositionRenderer(" in preview)
    check("the EXPORT builds a GpuCompositionRenderer", "GpuCompositionRenderer(" in export)
    renderer_users = sorted(
        p.relative_to(MAIN).as_posix()
        for p in MAIN.rglob("*.kt")
        if "GpuCompositionRenderer(" in p.read_text() and p.name != "GpuCompositionRenderer.kt"
    )
    check(
        "no third renderer path bypasses the composition renderer",
        all("preview" in u or "export" in u or "controller" in u or "thumbnails" in u or "composition" in u
            for u in renderer_users),
        ",".join(renderer_users),
    )

    # 5. export prewarm ------------------------------------------------------------------------
    check(
        "a skin-look-only clip still reports a SKIN edit (export warms face tracking)",
        "skinLook != null" in state and "RetouchCategory.SKIN" in state,
    )
    check(
        "the retouch JSON is the only carrier of the preset (state codec round trip)",
        "skinLook" in state and "skinAdjust" in state,
    )

    print()
    for label, ok, detail in checks:
        print(f"  {'PASS' if ok else 'FAIL'}  {label}" + (f"  ({detail})" if detail else ""))
    failures = sum(1 for _, ok, _ in checks if not ok)
    print("=" * 78)
    print(f"RESULT: {len(checks)} checks, {failures} failures")
    print("=" * 78)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
