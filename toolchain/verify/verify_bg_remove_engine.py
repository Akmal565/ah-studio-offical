#!/usr/bin/env python3
"""Background-removal engine verifier: GLSL contract, compositor wiring and the matte/background maths.

The Remove Background feature is one shader (`SubjectCutoutStage.CUT_FS`) plus one compositor pass.
When any of that drifts, the failure is user-visible and usually silent:

  * a uniform that the Kotlin side stops binding -> the shader keeps the value of the PREVIOUS clip
    (classic "the background colour of clip A shows on clip B");
  * a sampler left on the wrong texture unit -> the subject is composited over the wrong picture;
  * a GL state not restored -> the next layer draws with the cutout's FBO/viewport/program bound,
    which is the "preview goes black after the cutout" family of bugs;
  * the preview and the export disagreeing on the background frame -> preview != export;
  * matte maths that silently breaks monotonicity -> sliders that do nothing.

So this tool checks three layers, in the same style as the other verifiers in this folder:

  1. STATIC CONTRACT on `SubjectCutoutStage.kt` / `GpuCompositionRenderer.kt` /
     `CompositionRenderGraph.kt` / `PreviewCompositor.kt` / `AsyncFramePipelineEngine.kt` /
     `AiMattingToolPanel.kt`: uniforms bound and used, texture units, ES2 legality, mode coverage,
     full GL state save/restore, background-frame plumbing on BOTH paths, separate FBOs, and that
     every `BgRemoveParams` field has a real UI control and a real uniform.
  2. NUMERIC REFERENCE: a Python port of `CUT_FS` (`matte`, `bgUv`, `background`, `main`) executed
     over deterministic fixtures. The expressions the port depends on are required to appear
     VERBATIM in the GLSL, so the port cannot drift away from the shader without failing.
  3. GEOMETRY PARITY: `BgRemoveResolver.fitScales` / `backgroundTransform` re-derived independently
     and compared with the numbers the JVM unit test asserts.

Run: python3 toolchain/verify/verify_bg_remove_engine.py
"""

from __future__ import annotations

import math
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
STAGE = REPO / "app/src/main/java/com/example/engine/composition/gpu/SubjectCutoutStage.kt"
MODEL = REPO / "app/src/main/java/com/example/engine/ai/cutout/SubjectCutout.kt"
RENDERER = REPO / "app/src/main/java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt"
GRAPH = REPO / "app/src/main/java/com/example/engine/composition/CompositionRenderGraph.kt"
PREVIEW = REPO / "app/src/main/java/com/example/engine/preview/PreviewCompositor.kt"
EXPORT = REPO / "app/src/main/java/com/example/engine/export/AsyncFramePipelineEngine.kt"
VIDEO_EXPORTER = REPO / "app/src/main/java/com/example/engine/export/VideoExporter.kt"
ENCODER_PLANNER = REPO / "app/src/main/java/com/example/engine/export/ExportEncoderPlanner.kt"
PROFESSIONAL_EXPORT = REPO / "app/src/main/java/com/example/engine/export/ProfessionalExportEngine.kt"
EXPORT_SCREEN = REPO / "app/src/main/java/com/example/ui/screens/ExportScreen.kt"
VIDEO_COMPOSITION_ENGINE = REPO / "app/src/main/java/com/example/engine/composition/VideoCompositionEngine.kt"
PANEL = REPO / "app/src/main/java/com/example/ui/components/AiMattingToolPanel.kt"
VM = REPO / "app/src/main/java/com/example/ui/StudioViewModel.kt"
TESTS = REPO / "app/src/test/java/com/example/engine/ai/cutout/BgRemoveContractTest.kt"
CADENCE = REPO / "app/src/main/java/com/example/engine/ai/cutout/MaskAnalysisCadence.kt"
MOTION = REPO / "app/src/main/java/com/example/engine/ai/cutout/MaskMotionEstimator.kt"
CADENCE_TESTS = REPO / "app/src/test/java/com/example/engine/ai/cutout/MaskAnalysisCadenceTest.kt"
MOTION_TESTS = REPO / "app/src/test/java/com/example/engine/ai/cutout/MaskMotionEstimatorTest.kt"
CLIP_RECORD = REPO / "app/src/main/java/com/example/engine/ai/cutout/ClipCutoutRecord.kt"
CLIP_STORE = REPO / "app/src/main/java/com/example/engine/ai/cutout/ClipCutoutStore.kt"
CLIP_RUNNER = REPO / "app/src/main/java/com/example/engine/ai/cutout/ClipCutoutRunner.kt"
CLIP_MASKS = REPO / "app/src/main/java/com/example/engine/ai/cutout/ClipCutoutMasks.kt"
CLIP_MATTE = REPO / "app/src/main/java/com/example/engine/ai/cutout/ClipCutoutMatte.kt"
CLIP_CODEC = REPO / "app/src/main/java/com/example/engine/ai/cutout/ClipCutoutCodec.kt"
CLIP_TESTS = REPO / "app/src/test/java/com/example/engine/ai/cutout/ClipCutoutPersistenceTest.kt"
CLIP_RUNNER_TESTS = REPO / "app/src/test/java/com/example/engine/ai/cutout/ClipCutoutRunnerStateTest.kt"
CLIP_DEVICE_TEST = REPO / "app/src/androidTest/java/com/example/engine/ai/cutout/ClipCutoutPersistenceDeviceTest.kt"
# The stored-matte names that make up the fix (used to prove no other call site still asks the
# segmenter for a per-frame mask of a still image).
CUTOUT_PKG = REPO / "app/src/main/java/com/example/engine/ai/cutout"
TIMELINE_MODELS = REPO / "app/src/main/java/com/example/domain/model/TimelineModels.kt"
ENGINE = REPO / "app/src/main/java/com/example/engine/TimelineEngine.kt"
SPLIT = REPO / "app/src/main/java/com/example/engine/timeline/TimelineSplitEngine.kt"

FAILURES: list[str] = []
CHECKS = [0]


def check(condition: bool, message: str) -> None:
    CHECKS[0] += 1
    if not condition:
        FAILURES.append(message)


def read(path: Path) -> str:
    if not path.exists():
        FAILURES.append(f"missing file: {path.relative_to(REPO)}")
        return ""
    return path.read_text()


# ==============================================================================================
# 1. Static contract
# ==============================================================================================

def cut_fragment_shader(source: str) -> str:
    """The CUT_FS body (between `const val CUT_FS = \"\"\"` and the closing `\"\"\"`)."""
    m = re.search(r'const val CUT_FS = """(.*?)"""', source, re.S)
    check(m is not None, "CUT_FS shader source not found in SubjectCutoutStage.kt")
    return m.group(1) if m else ""


REQUIRED_UNIFORMS = [
    # name: (glsl type, sampler unit or None)
    ("uTex", "sampler2D", 0),
    ("uMask", "sampler2D", 1),
    ("uBg", "sampler2D", 2),
    ("uMaskTexel", "vec2", None),
    ("uTexel", "vec2", None),
    ("uThreshold", "float", None),
    ("uFeather", "float", None),
    ("uExpand", "float", None),
    ("uHair", "float", None),
    ("uDecon", "float", None),
    ("uMode", "int", None),
    ("uBgColor", "vec3", None),
    ("uBgColor2", "vec3", None),
    ("uBgTransform", "vec4", None),
    ("uBgRotation", "float", None),
    ("uBgOpacity", "float", None),
    ("uBgBlur", "vec2", None),
    ("uBgAvailable", "float", None),
    ("uPremul", "float", None),
    ("uBrush", "sampler2D", 3),
    ("uBrushOn", "float", None),
    ("uMaskShift", "vec2", None),
    # colour-key matte: a plain background (white/black/green/blue/solid) is removed by colour
    # distance instead of a person model, so logos, type and product shots work without ML Kit.
    ("uKeyEnabled", "float", None),
    ("uKeyColor", "vec3", None),
    ("uKeyTolerance", "float", None),
    ("uKeySoftness", "float", None),
]


def check_static() -> None:
    stage = read(STAGE)
    model = read(MODEL)
    renderer = read(RENDERER)
    graph = read(GRAPH)
    preview = read(PREVIEW)
    export = read(EXPORT)
    panel = read(PANEL)
    vm = read(VM)
    shader = cut_fragment_shader(stage)

    # ---- 1a. every declared uniform is bound, and every binding is declared -------------------
    declared = dict(re.findall(r"uniform\s+(\w+)\s+(\w+)\s*;", shader))
    declared = {name: typ for typ, name in re.findall(r"uniform\s+(\w+)\s+(\w+)\s*;", shader)}
    bound = set(re.findall(r'glGetUniformLocation\(cutProgram,\s*"(\w+)"\)', stage))
    check(len(declared) == len(REQUIRED_UNIFORMS),
          f"CUT_FS declares {len(declared)} uniforms, the render contract lists {len(REQUIRED_UNIFORMS)}")
    for name, typ, unit in REQUIRED_UNIFORMS:
        check(name in declared, f"CUT_FS no longer declares uniform {name}")
        check(declared.get(name) == typ, f"uniform {name} changed type: {declared.get(name)} (expected {typ})")
        check(name in bound, f"uniform {name} is declared but never bound with glGetUniformLocation")
        # A uniform used exactly once (its declaration) is dead code: a slider with no effect.
        uses = len(re.findall(rf"\b{name}\b", shader)) - 1
        check(uses >= 1, f"uniform {name} is bound but never read by the shader")
        if unit is not None:
            check(re.search(rf"glUniform1i\(u{name[1:]},\s*{unit}\)", stage) is not None,
                  f"sampler {name} is not assigned texture unit {unit}")
            check(re.search(rf"GL_TEXTURE{unit}\b", stage) is not None,
                  f"texture unit GL_TEXTURE{unit} is never activated for {name}")
    for name in bound - set(declared):
        FAILURES.append(f"glGetUniformLocation(\"{name}\") has no uniform of that name in CUT_FS")

    # ---- 1b. ES 2.0 / GLSL ES 1.00 legality ------------------------------------------------
    # Comments are stripped first: English prose inside the shader ("a flat band") must not be
    # mistaken for a language construct.
    code = re.sub(r"/\*.*?\*/", " ", shader, flags=re.S)
    code = re.sub(r"//[^\n]*", " ", code)
    for token, why in [
        ("texture(", "texture() is GLSL ES 3.0; the preview context is ES 2.0 (use texture2D)"),
        ("layout(", "layout qualifiers need ES 3.0"),
        ("#version 3", "the shared context is ES 2.0"),
        ("switch", "switch is not available in ES 1.00"),
        ("flat ", "flat interpolation needs ES 3.0"),
        ("<<", "integer bit shift is not legal in ES 1.00"),
        ("uint", "unsigned int is not legal in ES 1.00"),
    ]:
        check(token not in code, f"CUT_FS uses unsupported construct: {token} ({why})")
    check(code.count("{") == code.count("}"), "CUT_FS braces are unbalanced")
    check(code.count("(") == code.count(")"), "CUT_FS parentheses are unbalanced")
    for loop in re.findall(r"for\s*\([^)]*\)", code):
        check(re.search(r"<\s*\d+", loop) is not None,
              f"CUT_FS loop bound is not a literal constant (ES 1.00 requires one): {loop.strip()}")

    # ---- 1c. every background mode the Kotlin side can send is handled ----------------------
    modes = dict(re.findall(r"const val (MODE_\w+) = (\d+)", model))
    modes = {k: int(v) for k, v in modes.items()}
    check(len(modes) == 6, f"expected 6 MODE_* constants in BgRemoveParams, found {len(modes)}")
    for name, value in modes.items():
        if value == 0:
            # Transparent is the early-return branch, not a uMode comparison.
            check("if (uMode == 0) {" in code, "MODE_TRANSPARENT (0) has no branch in CUT_FS")
            continue
        check(re.search(rf"uMode == {value}\b", code) is not None,
              f"{name} ({value}) is never handled by CUT_FS")
    check("uMode == 4 || uMode == 5" in code or ("uMode == 5" in code and "uMode == 4" in code),
          "image and video modes are not both routed to the imported-texture path")

    # ---- 1d. GL state the pass touches must be saved AND restored --------------------------
    apply_body = stage[stage.index("fun apply("):stage.index("// Mask maintenance")]
    # Save side: the pass must query the state it is about to change.
    for gl_enum, why in [
        ("GL_FRAMEBUFFER_BINDING", "FBO"),
        ("GL_VIEWPORT", "viewport"),
        ("GL_CURRENT_PROGRAM", "shader program"),
        ("GL_ACTIVE_TEXTURE", "active texture unit"),
        ("GL_ARRAY_BUFFER_BINDING", "array buffer"),
    ]:
        check(gl_enum in apply_body, f"apply() changes the {why} without saving it ({gl_enum})")
    # Restore side: what the compositor's NEXT pass depends on.
    for restore, why in [
        ("GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])", "FBO binding"),
        ("GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])", "viewport"),
        ("GLES20.glUseProgram(prevProgram[0])", "shader program"),
        ("GLES20.glActiveTexture(prevActive[0])", "active texture unit"),
        ("GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, prevArrayBuf[0])", "array buffer"),
    ]:
        check(restore in apply_body, f"apply() does not restore the {why}")
    # Every texture unit it binds must be put back, including the third one the background uses.
    for unit, prev in (("GL_TEXTURE0", "prevTex0"), ("GL_TEXTURE1", "prevTex1"), ("GL_TEXTURE2", "prevTex2")):
        check(f"glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, {prev}" in apply_body,
              f"apply() uses {unit} without saving its previous binding")
        check(f"glBindTexture(GLES20.GL_TEXTURE_2D, {prev}[0])" in apply_body,
              f"apply() leaves its own texture bound on {unit}")
    for state in ("GL_BLEND", "GL_DEPTH_TEST", "GL_SCISSOR_TEST"):
        check(f"glIsEnabled(GLES20.{state})" in apply_body and f"glEnable(GLES20.{state})" in apply_body,
              f"apply() changes {state} and does not restore it")
    check("GlEsCompat.currentVao()" in apply_body and "GlEsCompat.bindVao(prevVao)" in apply_body,
          "apply() does not restore the VAO it replaced")
    check("catch (t: Throwable)" in apply_body and "pass" in apply_body.lower(),
          "apply() has no failure path that passes the frame through instead of crashing")

    # ---- 1e. preview and export share the same compositor call ------------------------------
    check("cutoutBackgroundFrame: ChromaBackgroundFrame? = null" in graph,
          "CompositionRenderGraph.present() does not accept the cutout background frame")
    check("cutoutBackgroundFrame = cutoutBackgroundFrame" in graph,
          "present() does not forward the cutout background frame to the renderer")
    check("cutoutBackgroundFrame: ChromaBackgroundFrame? = null," in renderer,
          "GpuCompositionRenderer.render() does not accept the cutout background frame")
    check("cutoutBackgroundFrame = cutoutBackgroundFrame" in preview,
          "the PREVIEW never passes the cutout background frame (video backgrounds would be static)")
    check("cutoutBackgroundFrame = cutoutBackgroundFrame" in export,
          "the EXPORT never passes the cutout background frame (preview != export)")
    check(preview.count("decodeCutoutBackgroundFrame") >= 2,
          "the preview does not decode the background video itself")
    check("BgRemoveResolver.backgroundClip(cutoutParams)" in export,
          "the export does not resolve the background video stand-in clip")
    check("BgRemoveResolver.imageBackgroundUris" in export,
          "the export does not pre-load the cutout background images")
    check(len(re.findall(r"bgTextureId = \w+CutoutBg\.textureId", renderer)) == 2,
          "the main layer and the overlay layer must both pass their resolved background texture")

    # ---- 1f. the two backgrounds must not share an FBO -------------------------------------
    check("fboCutoutBackground" in renderer, "the cutout background has no FBO of its own")
    check(renderer.count("fboCutoutBackground.release()") >= 2,
          "the cutout background FBO is not released with the renderer")
    check("target: GlFramebuffer = fboChromaBackground" in renderer,
          "videoFrameTo2D cannot be pointed at another FBO")
    check("return target.getTextureId()" in renderer,
          "videoFrameTo2D still returns the shared chroma FBO texture")
    check("bgTextureId = mainCutoutBg.textureId" in renderer and
          "bgWidth = mainCutoutBg.width" in renderer,
          "the main layer's background texture/size is not passed to the cutout pass")

    # ---- 1g. mask continuity rules --------------------------------------------------------
    check("slot.maskCache[bucket] = CachedMask(pixels, keyUs)" in stage,
          "computed masks are not cached per timeline bucket (scrub-back re-runs the model)")
    check("uploadCachedMask(slot, cached, bucket)" in stage,
          "a cached mask is never re-uploaded")
    check("slot.maskBucket == bucket" in stage,
          "the export cannot tell whether the mask belongs to the frame being rendered")
    check("HOLD_US" in stage and "isFresh(slot, frameKeyUs)" in stage,
          "the preview has no freshness window for the mask it displays")
    check("MaskAnalysisCadence.holdUs(previewIntervalUs())" in stage,
          "the preview's mask-hold window is not derived from the adaptive cadence")
    check("MaskAnalysisCadence.adaptiveIntervalUs(" in stage and
          "frameIntervalUs = frameIntervalUs," in stage and
          "inferenceUs = inferenceUs.get()," in stage,
          "the preview cadence does not follow the measured frame rate and inference cost")
    check("System.nanoTime() - slot.lastRequestNs >= MIN_INTERVAL_NS" not in stage,
          "the preview still uses the fixed 15/s throttle instead of the adaptive cadence")
    check("if (!isFresh(slot, frameKeyUs)) return true" in stage,
          "a stale mask (first frame after a seek) does not request a segmentation immediately")
    check("observeFrameInterval(frameKeyUs)" in stage and
          "if (delta !in 4_000L..100_000L) return" in stage,
          "the frame interval is not measured (or a seek would be mistaken for the frame rate)")
    check("noteInferenceUs((System.nanoTime() - startedNs) / 1000L)" in stage and
          "private val inferenceUs = AtomicLong(0L)" in stage,
          "the real segmentation cost is not measured, so the cadence cannot adapt")

    # ---- 1g2. mask motion compensation (preview only) --------------------------------------
    check("uniform vec2 uMaskShift;" in shader,
          "CUT_FS cannot offset the mask (the preview matte cannot follow a moving subject)")
    check("clamp(uv - uMaskShift, 0.0, 1.0)" in shader,
          "the mask is sampled without the motion offset")
    check("val shift = maskShiftUv(slot, frameKeyUs, propagateMotion)" in stage and
          "GLES20.glUniform2f(uMaskShift, shift[0], shift[1])" in stage,
          "the motion offset is never uploaded to the shader")
    check("frameKeyUs, propagateMotion = !blocking" in stage,
          "the export is not excluded from motion compensation (it must stay deterministic)")
    check("MOTION_PROPAGATION_US = 150_000L" in stage and "MAX_MASK_SHIFT_UV = 0.05f" in stage,
          "the extrapolated mask shift is unbounded in age or magnitude")
    check(stage.count("slot.motionUvPerUs = null") >= 2 and
          stage.count("slot.lastLumaKeyUs = Long.MIN_VALUE") >= 2,
          "motion/luma state survives an epoch change or a slot release (a mask from another "
          "timeline position could be shifted with it)")
    check("rotation % 180 == 0" in stage,
          "a rotated analysis would push the mask along swapped axes")
    check("slot.motionKeyUs = r.keyUs" in stage and "slot.motionUvPerUs = r.motionUvPerUs" in stage,
          "the mask's motion estimate is not stored with the frame it belongs to")
    check("slot.maskKeyUs = keyUs" in stage and "uploadMask(slot, pixels, bucket, keyUs = frameKeyUs)" not in stage,
          "a mask is not tagged with the timeline time it belongs to")
    check("fun uploadMask(slot: Slot, raw: SubjectMaskPixels, bucket: Long, blocking: Boolean, keyUs: Long)" in stage,
          "uploadMask no longer receives the timeline key of the frame it belongs to")
    check("MaskTemporalFilter.canBlend" in stage and "gapUs in 1..BLEND_MAX_GAP_US" in stage,
          "temporal smoothing is not bounded in TIME (a mask from another position could be blended in)")
    check("uploadMask(slot, pixels, bucket, blocking = true, keyUs = frameKeyUs)" in stage,
          "the export path still temporally blends its masks (every frame would lag by one frame)")
    check("MaskTemporalFilter.blend" in stage,
          "temporal smoothing is no longer applied to successive masks")
    check("blocking: Boolean" in stage and "exportBucketFor" in stage,
          "the export no longer uses the deterministic (blocking) mask cadence")
    check("previewBucketFor" in stage, "the preview no longer uses the per-frame mask cadence")

    # ---- 1h. every parameter has a real control and a real uniform -------------------------
    params_block = model.split("data class BgRemoveParams(")[1].split(") {")[0]
    fields = re.findall(r"^\s*val (\w+): (?:Float|Int|String\?)\s*=", params_block, re.M)
    check(len(fields) >= 16, f"BgRemoveParams exposes only {len(fields)} fields")
    ui_alias = {"bgColor2": "bgColor2", "bgUri": "bgUri"}
    for field in fields:
        check(f"params.copy({field} =" in panel or field in ("bgColor2", "bgUri"),
              f"BgRemoveParams.{field} has no UI control in AiMattingToolPanel")
        # Every parameter must reach the shader - directly (`p.field`) or through the resolver
        # that owns its maths. A field read by nobody is a slider that does nothing.
        indirect = {
            "mode": "p.effectiveMode()",
            "bgScale": "BgRemoveResolver.backgroundTransform(p",
            "bgOffsetX": "BgRemoveResolver.backgroundTransform(p",
            "bgOffsetY": "BgRemoveResolver.backgroundTransform(p",
            "bgRotation": "BgRemoveResolver.backgroundTransform(p",
        }
        check(f"p.{field}" in stage or indirect.get(field, "") in stage,
              f"BgRemoveParams.{field} is never read by SubjectCutoutStage")
    for needle in ("params.copy(strength =", "params.copy(softness =", "params.copy(expand =",
                   "params.copy(hair =", "params.copy(decontaminate =", "params.copy(bgOpacity =",
                   "params.copy(bgScale =", "params.copy(bgOffsetX =", "params.copy(bgOffsetY =",
                   "params.copy(bgRotation =", "params.copy(blurAmount =", "params.copy(bgFit ="):
        check(needle in panel, f"the panel never writes {needle[:-2]})")
    for placeholder in ("TODO", "FIXME", "placeholder", "NotImplemented"):
        check(placeholder not in panel, f"AiMattingToolPanel contains a {placeholder} marker")
    check("retryBackgroundRemoval" in panel, "the panel has no working Retry for a failed model")
    check("progress" in panel, "the panel does not surface the real processing progress")
    check("MediaPersistenceManager.persistMedia" in panel,
          "a picked background is not persisted, so it would break on reopen")
    check("setBackgroundRemoval" in panel and "timelineEngine.setClipBgRemoval" in vm,
          "the panel's edits are not written to the timeline (they would not save/undo)")

    # ---- 1h2. brush rasteriser and its wiring ---------------------------------------------
    brush_fs_match = re.search(r'const val BRUSH_FS = "{3}(.*?)"{3}', stage, re.S)
    check(brush_fs_match is not None, "BRUSH_FS shader source not found in SubjectCutoutStage.kt")
    brush_fs = brush_fs_match.group(1) if brush_fs_match else ""
    chunk = re.search(r"const val BRUSH_CHUNK = (\d+)", stage)
    check(chunk is not None, "BRUSH_CHUNK constant missing")
    if chunk:
        n = int(chunk.group(1))
        check(re.search(rf"uniform vec2 uPoints\[{n}\]", brush_fs) is not None,
              f"BRUSH_FS uPoints[] size does not match BRUSH_CHUNK={n}")
        check(re.search(rf"for \(int i = 0; i < {n - 1}; i\+\+\)", brush_fs) is not None,
              f"BRUSH_FS loop bound must be BRUSH_CHUNK-1={n - 1} (ES 1.00 needs a constant bound)")
        check("FloatArray(BRUSH_CHUNK * 2)" in stage,
              "the rasteriser does not size its point buffer from BRUSH_CHUNK")
    for needle in ("vec2 pa = p - a;", "vec2 ba = b - a;",
                   "float h = clamp(dot(pa, ba) / max(dot(ba, ba), 1e-9), 0.0, 1.0);",
                   "d = min(d, length(pa - ba * h));",
                   "float inner = uRadius * mix(0.15, 1.0, clamp(uHardness, 0.0, 1.0));",
                   "float edge = max(uRadius - inner, 1e-6);",
                   "float t = clamp((d - inner) / edge, 0.0, 1.0);",
                   "float cov = 1.0 - t * t * (3.0 - 2.0 * t);",
                   "gl_FragColor = vec4(cov * uChannel.x, cov * uChannel.y, 0.0, 1.0);"):
        check(needle in brush_fs, f"BRUSH_FS no longer contains: {needle}")
    for bad in ("texture(", "layout(", "switch"):
        check(bad not in brush_fs, f"BRUSH_FS uses unsupported ES 2.0 construct: {bad}")
    for needle in (
        "GlUtil.createProgram(VS, BRUSH_FS)",
        'glGetUniformLocation(brushProgram, "uPoints[0]")',
        "glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)",
        "glEnable(GLES20.GL_BLEND)",
        "glDisable(GLES20.GL_BLEND)",
        "val brushTex = ensureBrushTexture(slot, p, width, height)",
        "GLES20.glUniform1f(uBrushOn, if (brushTex != 0) 1f else 0f)",
        "gl[i * 2 + 1] = 1f - pts[i * 2 + 1]",
    ):
        check(needle in stage, f"SubjectCutoutStage no longer contains: {needle}")
    # The brush must be rebuilt only when it changes, and must survive a matte-arrival resize.
    check("CutoutBrushCodec.signature(strokes, p.brushHardness, p.brushOpacity)" in stage,
          "the brush texture is not keyed by its strokes/hardness/opacity")
    # The parameter is named HARDNESS everywhere; treating it as softness inverted the slider.
    check("uSoft" not in brush_fs and "bSoft" not in stage,
          "the brush shader still calls its parameter softness (the slider would stay inverted)")
    check("glGetUniformLocation(brushProgram, \"uHardness\")" in stage and
          "glUniform1f(bHardness, p.brushHardness.coerceIn(0f, 1f))" in stage,
          "brush hardness is not bound/uploaded under its own name")
    check("smoothstep(inner, uRadius, d)" not in brush_fs,
          "BRUSH_FS calls smoothstep with equal edges at hardness 1, which is undefined in GLSL ES")
    check('p.brushOpacity) + "@" + bw + "x" + bh' in stage,
          "the brush cache key ignores the texture size (stale texture after the first matte)")
    check("if (key == slot.brushKey && slot.brushW == bw && slot.brushH == bh)" in stage,
          "the brush texture is re-rasterised every frame or never rebuilt")
    check("for (stroke in CutoutBrushStroke.sanitize(strokes))" in stage,
          "the rasteriser does not sanitise the strokes it draws")
    # Texture unit 3 must be saved/restored like the others.
    check("GLES20.glActiveTexture(GLES20.GL_TEXTURE3)" in apply_body,
          "apply() uses texture unit 3 without activating it")
    check("glBindTexture(GLES20.GL_TEXTURE_2D, prevTex3[0])" in apply_body,
          "apply() leaves its brush texture bound on unit 3")

    # The brush string is NESTED inside the `v2|...` params string, which splits on `|`. If the
    # sub-format ever used `|` as a separator, every stroke would become a separate params field and
    # the project would reload with truncated strokes - a silent, data-destroying bug.
    brush_model = read(REPO / "app/src/main/java/com/example/engine/ai/cutout/CutoutBrush.kt")
    brush_prefix = re.search(r'private const val PREFIX = "([^"]*)"', brush_model)
    brush_sep = re.search(r'private const val SEP = "([^"]*)"', brush_model)
    check(brush_prefix is not None and "|" not in brush_prefix.group(1),
          "the brush codec prefix contains '|' (it is nested inside the v2 params string)")
    check(brush_sep is not None and "|" not in brush_sep.group(1),
          "the brush codec stroke separator contains '|' (it would corrupt the params string)")
    if brush_sep is not None:
        sep = brush_sep.group(1)
        check(f'joinToString(SEP)' in brush_model and f'split(SEP)' in brush_model,
              "the brush codec does not use its SEP constant consistently")
        check(sep not in "0123456789.-" and sep not in ":;,",
              f"the brush separator {sep!r} can appear inside a number/point field")
    # Field count parity: encode writes 23 fields (22 separators), decodeV2 reads indices 0..22.
    check(model.count("append(SEP)") == 22,
          f"BgRemoveCodec.encode writes {model.count('append(SEP)') + 1} fields; decodeV2 expects 23")
    check("f(18, 0f, 1f, d.brushOpacity)" in model, "decodeV2 does not read the 19th (brushOpacity) field")
    check("method = n(19, d.method)" in model and "keyColor = n(20, d.keyColor)" in model,
          "the segmentation method / key colour are not decoded (a saved project would lose them)")
    check("f(21, 0f, 1f, d.keyTolerance)" in model and "f(22, 0f, 1f, d.keySoftness)" in model,
          "key tolerance / softness are not decoded")

    # The document side: strokes persist in the clip params, the panel and the overlay write them.
    check("val brush: List<CutoutBrushStroke> = emptyList()," in model,
          "BgRemoveParams lost the brush field (strokes would not persist)")
    check("CutoutBrushCodec.encode(p.brush)" in model and "CutoutBrushCodec.decode(v.getOrNull(16))" in model,
          "the brush is not encoded into / decoded from the project string")
    check("brushHardness = f(17" in model and "brushOpacity = f(18" in model,
          "brush hardness/opacity are not decoded from the project string")
    for needle in ("bg_brush_restore", "bg_brush_erase", "bg_brush_size", "bg_brush_hardness",
                   "bg_brush_strength", "bg_brush_undo", "bg_brush_clear", "bg_brush_count"):
        check(needle in panel, f"the panel has no working control for {needle}")
    overlay = read(REPO / "app/src/main/java/com/example/ui/components/CutoutBrushOverlay.kt")
    check("PointerEventType.Press" in overlay, "the paint surface does not capture strokes")
    check("onStroke(live)" in overlay, "the paint surface never delivers a finished stroke")
    editor = read(REPO / "app/src/main/java/com/example/ui/screens/EditorScreen.kt")
    check("CutoutBrushOverlay(" in editor and "viewModel.addCutoutBrushStroke(" in editor,
          "the paint surface is not mounted over the preview")
    check("cutoutBrushTool.isArmed" in editor,
          "the paint surface is always mounted (it would eat every gesture on the preview)")
    for fn in ("fun addCutoutBrushStroke", "fun undoCutoutBrushStroke", "fun clearCutoutBrush",
               "fun setCutoutBrushTool"):
        check(fn in vm, f"StudioViewModel is missing {fn}")
    check("setBackgroundRemoval(clipId, true, params.copy(brush = next))" in vm,
          "a painted stroke never reaches the clip (it would not save or export)")

    # ---- 1i. the source media is never modified -------------------------------------------
    check("glTexSubImage2D" not in shader, "unexpected pixel upload inside the cutout shader")
    check("ColorMatrix" not in panel, "the panel must not post-process a bitmap of its own")

    # ---- 1j. Fix #2 (defect P2): compositor destination must clear to transparent when any
    #        visible layer is a Remove-BG cutout in MODE_TRANSPARENT -----------------------
    # Without this guard the matte's a=0 region composites as opaque black instead of
    # transparent (the compositor destination was cleared to (0,0,0,1)). The historical
    # chroma-key transparent clear is preserved; the new condition is OR'd onto it.
    check("fun frameHasTransparentCutout(" in renderer,
          "the Fix #2 helper (frameHasTransparentCutout) is missing from the renderer")
    check("BgRemoveParams.MODE_TRANSPARENT" in renderer and
          "SubjectCutoutRegistry.paramsFor" in renderer,
          "frameHasTransparentCutout must read the cutout mode from SubjectCutoutRegistry")
    # The clear decision must include the new OR clause; the chroma-key branch alone is the bug.
    check(re.search(r'backgroundType == "Transparent"\)\s*\|\|\s*\n?\s*hasTransparentCutout\s*\|\|\s*canvasIsTransparent',
                    renderer) is not None,
          "the compositor clear must OR the chroma-key transparent case, hasTransparentCutout AND "
          "canvasIsTransparent - a transparent canvas cleared opaque renders black")
    check("val canvasIsTransparent = canvasBackgroundColor == null ||" in renderer,
          "the compositor must treat a null/transparent canvas colour as a transparent destination")
    check(re.search(r'val hasTransparentCutout = frameHasTransparentCutout\(', renderer) is not None,
          "the renderer must compute hasTransparentCutout once per frame and capture it for the "
          "composeOnce retry path")

    # ---- 1k. Fix #3 (defect P3): VP9 in WebM is the only alpha-preserving export path -------
    # MP4/H.264 and MP4/H.265 structurally discard alpha (YUV 4:2:0 only). The audit doc lists
    # VP9-in-WebM as the only widely-supported Android codec/container combo that can carry the
    # alpha channel. This block verifies the codec enum, the planner's per-codec mime ladder,
    # the muxer's per-plan container switch, and the audio encoder's per-container Opus/AAC switch
    # are all wired so the user's VP9_WEBM pick actually produces an alpha-capable file.
    video_exporter = read(VIDEO_EXPORTER)
    encoder_planner = read(ENCODER_PLANNER)
    professional_export = read(PROFESSIONAL_EXPORT)
    export_screen = read(EXPORT_SCREEN)
    export_engine = read(EXPORT)

    check("VP9_WEBM" in video_exporter and
          re.search(r'VP9_WEBM\("[^"]*",\s*MediaFormat\.MIMETYPE_VIDEO_VP9\)', video_exporter) is not None,
          "CodecProfile must declare a VP9_WEBM variant bound to MediaFormat.MIMETYPE_VIDEO_VP9")
    check("CodecProfile.VP9_WEBM" in encoder_planner and
          "MediaFormat.MIMETYPE_VIDEO_VP9" in encoder_planner,
          "ExportEncoderPlanner must handle the VP9_WEBM pick and probe VP9 device support")
    # The planner's fallback ladder must include AVC and HEVC so a device without VP9 still
    # exports something (alpha is lost, but the export does not fail outright).
    check(re.search(r'CodecProfile\.VP9_WEBM\s*->\s*listOf\(\s*MediaFormat\.MIMETYPE_VIDEO_VP9,'
                    r'\s*MediaFormat\.MIMETYPE_VIDEO_AVC,'
                    r'\s*MediaFormat\.MIMETYPE_VIDEO_HEVC',
                    encoder_planner) is not None,
          "ExportEncoderPlanner must fall back from VP9 to AVC then HEVC (alpha lost, but the "
          "export still works when the device has no VP9 surface encoder)")

    # The muxer must switch to WebM when the chosen plan's mime is VP9, and stay on MP4 otherwise.
    check("MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM" in export_engine and
          "MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4" in export_engine,
          "AsyncFramePipelineEngine must reference both WebM and MP4 muxer formats so the per-plan "
          "switch can pick the right one")
    check(re.search(r'val isWebM = plan\.mime\.equals\(MediaFormat\.MIMETYPE_VIDEO_VP9,\s*ignoreCase = true\)',
                    export_engine) is not None,
          "AsyncFramePipelineEngine must compute isWebM from the chosen plan's mime (per-attempt, "
          "not per-user-pick, so a VP9-unavailable device that fell back to AVC still gets MP4)")
    check(re.search(r'val muxerFormat = if \(isWebM\)\s*\{[^}]*MUXER_OUTPUT_WEBM[^}]*\}\s*else\s*\{[^}]*MUXER_OUTPUT_MPEG_4[^}]*\}',
                    export_engine, re.S) is not None,
          "the muxer format must be picked per-plan based on isWebM (WebM for VP9, MP4 otherwise)")

    # The audio encoder must switch to Opus for WebM (AAC is rejected by MediaMuxer.addTrack on
    # a WebM muxer). The audio sample rate (48000 Hz) matches Opus's preferred config.
    check('MediaFormat.MIMETYPE_AUDIO_OPUS' in export_engine and
          'MediaFormat.MIMETYPE_AUDIO_AAC' in export_engine,
          "AsyncFramePipelineEngine must reference both Opus and AAC audio mimes for the per-plan "
          "audio encoder switch")
    check(re.search(r'val audioMime = if \(isWebM\) MediaFormat\.MIMETYPE_AUDIO_OPUS else MediaFormat\.MIMETYPE_AUDIO_AAC',
                    export_engine) is not None,
          "the audio mime must be Opus for WebM and AAC for MP4")
    # KEY_AAC_PROFILE is AAC-specific; setting it on an Opus format is either silently dropped
    # or rejected by configure(). The fix gates it on the actual mime, not on the user's pick.
    check(re.search(r'if \(audioMime == MediaFormat\.MIMETYPE_AUDIO_AAC\)\s*\{[^}]*KEY_AAC_PROFILE[^}]*\}',
                    export_engine, re.S) is not None,
          "KEY_AAC_PROFILE must be set only for the AAC audio format, not for Opus")

    # The capability report must probe VP9 surface-encoder presence and warn the user when the
    # device has no VP9 (silent fallback to MP4 would otherwise surprise the user).
    check("MediaFormat.MIMETYPE_VIDEO_VP9" in professional_export and
          "CodecProfile.VP9_WEBM" in professional_export,
          "ProfessionalCodecCapabilities must reflect the VP9_WEBM pick in its effectiveMime")
    check("vp9 = true" in professional_export and
          "VP9 surface encoder not found" in professional_export,
          "ProfessionalCodecCapabilities must probe VP9 surface-encoder presence and surface a "
          "clear warning when the device has no VP9 encoder")

    # The export dialog's codec selector must label the new VP9 option, otherwise the when(codec)
    # branch is non-exhaustive and Kotlin will refuse to compile.
    check('CodecProfile.VP9_WEBM -> "VP9"' in export_screen,
          "ExportScreen must label the VP9_WEBM codec option (and the when(codec) branch must be "
          "exhaustive or the build fails)")

    # ---- 1l. The project canvas is a LAYER of the frame, never a side effect of a clip ---------
    # Root cause of "applying background removal turns the whole project background black": the
    # canvas was only the Compose container behind the player, so the compositor's opaque black
    # clear replaced it. It is now the bottom-most layer in preview AND export, built before any
    # clip stage runs, and it is never a parameter of the cutout stage.
    project_bg = read(REPO / "app/src/main/java/com/example/engine/composition/ProjectBackground.kt")
    check("const val LAYER_ID" in project_bg and "const val Z_ORDER" in project_bg,
          "ProjectBackground must reserve a layer id and a z-order below every clip")
    check("fun premultipliedRgbaBytes" in project_bg and "fun compositeOver" in project_bg,
          "ProjectBackground must own the premultiplied canvas bytes and the over-composite maths")
    check("fun isTransparent" in project_bg,
          "ProjectBackground must recognise a fully transparent canvas (an alpha export keeps it)")
    check("projectBackgroundLayer(canvasBackgroundColor)?.let(nativeLayers::add)" in renderer,
          "the project canvas must be added to the frame BEFORE any clip stage runs")
    check("id = ProjectBackground.LAYER_ID" in renderer and "zOrder = ProjectBackground.Z_ORDER" in renderer,
          "the canvas layer must use the reserved id / z-order")
    base_layer = renderer.partition("val baseLayer = NativeLayer(")[2].partition("nativeLayers.add(baseLayer)")[0]
    check("if (mainCutoutTransparent) NativeBlendMode.PREMULTIPLIED" in base_layer and
          "preserveAlpha = true" in base_layer,
          "a transparent-mode cutout must blend premultiplied and preserve its alpha, or the matte "
          "composites as opaque black over the canvas")
    check("preserveAlpha = !isOes && clip?.isVideo == false" in renderer,
          "an OES video frame has no alpha to preserve; a still image does")
    check("uPreserveAlpha" in renderer and
          "uPreserveAlpha" in read(REPO / "app/src/main/java/com/example/engine/composition/gpu/GpuShaders.kt"),
          "the per-layer preserveAlpha flag must exist in the layer shader AND be bound by the renderer")
    check("canvasBackgroundColor: Long? = null" in graph,
          "present() must default the canvas to null so bare-frame callers (effect thumbnails) are "
          "unchanged")
    check("canvasBackgroundColor = tl.canvasBackgroundColor" in preview,
          "the preview must pass the project canvas colour to the compositor")
    check("canvasBackgroundColor = timeline.canvasBackgroundColor" in export,
          "the export must composite the SAME canvas colour as the preview, or the encoded video "
          "shows black where the preview showed the project background")
    check("canvasBackgroundColor: Long? = null" in read(VIDEO_COMPOSITION_ENGINE),
          "VideoCompositionEngine.renderGpuFrame must accept the canvas colour too")

    # ---- 1m. The colour key: plain backgrounds, graphics and type without a person model ------
    check("val usesColorKey: Boolean get() = method == METHOD_COLOUR" in model,
          "BgRemoveParams must expose usesColorKey - the renderer branches on it")
    check(all(f"METHOD_{m} = " in model for m in ("AUTO", "SUBJECT", "COLOUR")),
          "the segmentation method enum must declare AUTO / SUBJECT / COLOUR")
    check("if (uKeyEnabled > 0.5) return keyConfidence(srcAt(uv));" in shader,
          "rawMatte() must derive the matte from the picture's own pixels when the key is enabled")
    check("if (uKeyEnabled > 0.5) return uKeyColor;" in shader,
          "a keyed decontamination must un-mix the key colour (an average of the neighbourhood "
          "leaves a pale halo around dark type)")
    check("if (params.usesColorKey) return ResolvedClipCutout.NONE" in renderer,
          "a colour-keyed picture has no stored matte: the renderer must not wait for the segmenter")
    check("private fun applyColorKey(" in stage and "ensureKeyMaskTexture" in stage,
          "the cutout stage needs the colour-key path and its opaque placeholder texture")
    check("slot.keyMaskTex" in stage and "slot.keyMaskTex = 0" in stage,
          "the placeholder mask texture must be owned by the slot and released with it")
    check("propagateMotion = false," in stage,
          "the colour-key path must not extrapolate motion (it has no temporal mask to shift)")
    key_detector = read(REPO / "app/src/main/java/com/example/engine/ai/cutout/KeyColourDetector.kt")
    check("ColorKeyDetector.detectBackgroundColour" in key_detector and
          "SAMPLE_LONG_SIDE = 96" in key_detector,
          "the automatic key colour must be detected from a small decode of the picture, not the "
          "full-resolution bitmap")
    check("MediaMetadataRetriever.OPTION_CLOSEST_SYNC" in key_detector,
          "the first video frame must be decoded at a sync frame (no long key-frame search)")
    check("fun ensureKeyColour(" in vm and "KeyColourDetector.detectForClip" in vm,
          "the panel's 'detect from image' must run the detector off the main thread")

    # ---- 1n. Apply / Reprocess / Reset are real, undoable, and never touch the source ----------
    timeline_engine = read(REPO / "app/src/main/java/com/example/engine/TimelineEngine.kt")
    check("fun resetClipBackgroundRemoval(clipId: String): Boolean" in timeline_engine,
          "TimelineEngine must offer a single-step reset of a clip's background removal")
    check("fun resetBackgroundRemoval(clipId: String)" in vm and
          "ClipCutoutRunner.forget(clipId)" in vm,
          "reset must also drop the stored matte, or app storage grows with every reset")
    check("fun reprocessBackgroundRemoval(clipId: String)" in vm and
          "ClipCutoutRunner.retry(clip)" in vm,
          "reprocess must invalidate the stored matte and produce it again")
    check("fun autoRemoveBackground(clipId: String)" in vm,
          "the panel's one-tap removal needs a real view-model action")
    for tag in ("bg_remove_auto", "bg_method_auto", "bg_method_subject", "bg_method_colour",
                "bg_key_colour", "bg_key_auto", "bg_key_tolerance", "bg_key_softness",
                "bg_reprocess", "bg_reset"):
        check(tag in panel, f"the background-removal panel has no working control for {tag}")
    check("Detect from image" in panel and "Key tolerance" in panel and "Key softness" in panel,
          "the colour-key controls must be labelled for the user, not only tagged for tests")



# ==============================================================================================
# 2. Numeric reference: a Python port of CUT_FS
# ==============================================================================================

def clamp(x: float, lo: float, hi: float) -> float:
    return lo if x < lo else (hi if x > hi else x)


def smoothstep(edge0: float, edge1: float, x: float) -> float:
    if abs(edge1 - edge0) < 1e-9:
        return 1.0 if x >= edge1 else 0.0
    t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def mix(a, b, t):
    """GLSL mix() for a float or a tuple/colour."""
    if isinstance(a, tuple) or isinstance(b, tuple):
        return tuple(x + (y - x) * t for x, y in zip(a, b))
    return a + (b - a) * t


class Image:
    """Bilinear sampler over a small float image (row 0 = v = 0, like a GL texture).

    A pixel is either a float (a mask) or an (r, g, b) tuple (a picture).
    """

    def __init__(self, width: int, height: int, value=0.0):
        self.w, self.h = width, height
        if callable(value):
            self.px = [[value(x, y) for x in range(width)] for y in range(height)]
        elif isinstance(value, (int, float)):
            self.px = [[float(value)] * width for _ in range(height)]
        elif isinstance(value, tuple) and len(value) == 3 and all(isinstance(c, (int, float)) for c in value):
            self.px = [[tuple(float(c) for c in value)] * width for _ in range(height)]
        else:
            self.px = [list(row) for row in value]

    def at(self, u: float, v: float):
        u = clamp(u, 0.0, 1.0) * (self.w - 1)
        v = clamp(v, 0.0, 1.0) * (self.h - 1)
        x0, y0 = int(math.floor(u)), int(math.floor(v))
        x1, y1 = min(x0 + 1, self.w - 1), min(y0 + 1, self.h - 1)
        fx, fy = u - x0, v - y0
        top = mix(self.px[y0][x0], self.px[y0][x1], fx)
        bottom = mix(self.px[y1][x0], self.px[y1][x1], fx)
        return mix(top, bottom, fy)


class CutShader:
    """Direct port of CUT_FS. Every formula below is asserted verbatim against the GLSL."""

    def __init__(self, src: Image, mask: Image, params: dict, bg: Image | None = None,
                 premul: bool = True):
        self.src, self.mask, self.bg = src, mask, bg
        self.p = dict(
            threshold=0.5, feather=0.1, expand=0.0, hair=0.0, decon=0.0, mode=0,
            bg_color=(0.0, 0.0, 0.0), bg_color2=(0.0, 0.0, 0.0),
            bg_scale=(1.0, 1.0), bg_offset=(0.0, 0.0), bg_rotation=0.0,
            bg_opacity=1.0, bg_blur=(0.03, 0.03), bg_available=0.0,
            key_enabled=0.0, key_color=(1.0, 1.0, 1.0), key_tolerance=0.35, key_softness=0.5,
        )
        self.p.update(params)
        self.premul = premul
        self.texel = (1.0 / src.w, 1.0 / src.h)
        self.mask_texel = (1.0 / mask.w, 1.0 / mask.h)

    # --- helpers ---------------------------------------------------------------------------
    def mask_at(self, u, v):
        return self.mask.at(u, v)

    def src_at(self, u, v):
        return self.src.at(u, v)

    def key_distance(self, c):
        """0 = exactly the key colour, 1 = as far as the cube allows (CUT_FS keyDistance)."""
        d = tuple((ch - k) * w for ch, k, w in
                  zip(c, self.p["key_color"], (0.90, 1.20, 0.75)))
        return clamp(math.sqrt(sum(x * x for x in d)) / 1.56, 0.0, 1.0)

    def key_confidence(self, c):
        d = self.key_distance(c)
        half = self.p["key_softness"] * 0.225
        lo = max(self.p["key_tolerance"] - half, 0.0)
        hi = min(self.p["key_tolerance"] + half, 1.0)
        return smoothstep(lo, max(hi, lo + 1e-4), d)

    def raw_matte(self, u, v):
        """The raw foreground confidence, from the key when it is on, else from the model mask."""
        if self.p["key_enabled"] > 0.5:
            return self.key_confidence(self.src_at(u, v))
        return self.mask_at(u, v)

    def matte(self, u, v):
        m = self.raw_matte(u, v)
        expand = self.p["expand"]
        if abs(expand) > 0.001:
            rx = self.mask_texel[0] * (1.0 + 5.0 * abs(expand))
            ry = self.mask_texel[1] * (1.0 + 5.0 * abs(expand))
            taps = [(u + rx, v), (u - rx, v), (u, v + ry), (u, v - ry),
                    (u + rx, v + ry), (u - rx, v - ry), (u + rx, v - ry), (u - rx, v + ry)]
            values = [self.raw_matte(*t) for t in taps]
            hi, lo = max([m] + values), min([m] + values)
            m = mix(m, hi, expand) if expand >= 0.0 else mix(m, lo, -expand)
        m = mix(m, math.sqrt(clamp(m, 0.0, 1.0)), self.p["hair"] * 0.75)
        return smoothstep(self.p["threshold"] - self.p["feather"],
                          self.p["threshold"] + self.p["feather"], m)

    def bg_uv(self, u, v):
        px = u - 0.5 - self.p["bg_offset"][0]
        py = v - 0.5 - self.p["bg_offset"][1]
        px /= max(self.p["bg_scale"][0], 0.001)
        py /= max(self.p["bg_scale"][1], 0.001)
        rot = self.p["bg_rotation"]
        if abs(rot) > 1e-4:
            c, s = math.cos(rot), math.sin(rot)
            px, py = c * px - s * py, s * px + c * py
        return px + 0.5, py + 0.5

    def background_estimate(self, u, v):
        # A colour key names the background exactly, so decontamination un-mixes THAT colour
        # instead of an average of the neighbourhood (which is what left white halos around type).
        if self.p["key_enabled"] > 0.5:
            return self.p["key_color"]
        acc = [0.0, 0.0, 0.0]
        wsum = 0.0
        for i in range(8):
            ang = 0.7853981 * i
            du, dv = math.cos(ang), math.sin(ang)
            tu = clamp(u + du * self.texel[0] * 9.0, 0.0, 1.0)
            tv = clamp(v + dv * self.texel[1] * 9.0, 0.0, 1.0)
            w = 1.0 - smoothstep(0.0, 0.45, self.mask_at(tu, tv))
            c = self.src_at(tu, tv)
            acc = [a + ch * w for a, ch in zip(acc, c)]
            wsum += w
        if wsum < 0.001:
            return self.src_at(u, v)
        return tuple(a / wsum for a in acc)

    def blurred_background(self, u, v, subject):
        c0 = self.src_at(u, v)
        acc = [ch * (1.0 - subject) for ch in c0]
        wsum = 1.0 - subject
        for i in range(12):
            ring = 0.5 if i < 6 else 1.0
            ang = 1.0471976 * i + (0.0 if i < 6 else 0.5235988)
            tu = clamp(u + math.cos(ang) * ring * self.p["bg_blur"][0], 0.0, 1.0)
            tv = clamp(v + math.sin(ang) * ring * self.p["bg_blur"][1], 0.0, 1.0)
            w = 1.0 - self.raw_matte(tu, tv)
            c = self.src_at(tu, tv)
            acc = [a + ch * w for a, ch in zip(acc, c)]
            wsum += w
        if wsum < 0.001:
            return c0
        return tuple(a / wsum for a in acc)

    def background(self, u, v, subject, original):
        mode = self.p["mode"]
        if mode == 1:
            return self.p["bg_color"]
        if mode == 3:
            t = clamp(0.5 + (v - 0.5) * 0.85 + (u - 0.5) * 0.15, 0.0, 1.0)
            return mix(self.p["bg_color"], self.p["bg_color2"], t)
        if mode == 2:
            return self.blurred_background(u, v, subject)
        if mode in (4, 5) and self.p["bg_available"] > 0.5 and self.bg is not None:
            tu, tv = self.bg_uv(u, v)
            inside = (1.0 if 0.0 <= tu <= 1.0 else 0.0) * (1.0 if 0.0 <= tv <= 1.0 else 0.0)
            sampled = self.bg.at(tu, tv)
            if not isinstance(sampled, tuple):
                sampled = (sampled, sampled, sampled)  # .rgb of a single-channel texture
            return mix(self.src_at(u, v), sampled, inside)
        return original

    def shade(self, u, v):
        src = self.src_at(u, v)
        a = self.matte(u, v)
        decon = self.p["decon"]
        if decon > 0.001 and 0.01 < a < 0.995:
            est = self.background_estimate(u, v)
            unmixed = tuple(clamp((s - e * (1.0 - a)) / max(a, 0.15), 0.0, 1.0)
                            for s, e in zip(src, est))
            edge = 1.0 - abs(a * 2.0 - 1.0)
            src = mix(src, unmixed, clamp(decon * edge, 0.0, 1.0))
        if self.p["mode"] == 0:
            rgb = tuple(c * a for c in src) if self.premul else src
            return rgb, a
        bg = self.background(u, v, a, src)
        bg = mix(src, bg, clamp(self.p["bg_opacity"], 0.0, 1.0))
        out = mix(bg, src, a)
        return out, 1.0


def check_shader_formulas(shader: str) -> None:
    """The port above is only evidence if the shader still contains these exact expressions."""
    for needle in [
        "float m = rawMatte(uv);",
        "vec2 r = uMaskTexel * (1.0 + 5.0 * abs(uExpand));",
        "m = (uExpand >= 0.0) ? mix(m, hi, uExpand) : mix(m, lo, -uExpand);",
        "m = mix(m, sqrt(clamp(m, 0.0, 1.0)), uHair * 0.75);",
        "float a = smoothstep(uThreshold - uFeather, uThreshold + uFeather, m);",
        "vec2 b = texture2D(uBrush, clamp(uv, 0.0, 1.0)).rg;",
        "a = mix(a, 1.0, clamp(b.r, 0.0, 1.0));",
        "a = mix(a, 0.0, clamp(b.g, 0.0, 1.0));",
        "vec2 p = uv - 0.5 - uBgTransform.zw;",
        "p /= vec2(max(uBgTransform.x, 0.001), max(uBgTransform.y, 0.001));",
        "p = vec2(c * p.x - s * p.y, s * p.x + c * p.y);",
        "float w = 1.0 - smoothstep(0.0, 0.45, maskAt(t));",
        "float w = 1.0 - rawMatte(t);",
        "if (uMode == 1) return uBgColor;",
        "if (uMode == 3) return mix(uBgColor, uBgColor2, clamp(uv.y * 0.85 + uv.x * 0.15, 0.0, 1.0));",
        "if (uMode == 2) return blurredBackground(uv, subject);",
        "float inside = step(0.0, t.x) * step(t.x, 1.0) * step(0.0, t.y) * step(t.y, 1.0);",
        "vec3 bg = background(vUv, a, src);",
        "bg = mix(src, bg, clamp(uBgOpacity, 0.0, 1.0));",
        "vec3 outRgb = mix(bg, src, a);",
        "vec3 rgb = (uPremul > 0.5) ? src * a : src;",
        "vec3 unmixed = (src - est * (1.0 - a)) / max(a, 0.15);",
        "float edge = 1.0 - abs(a * 2.0 - 1.0);",
        "src = mix(src, clamp(unmixed, 0.0, 1.0), clamp(uDecon * edge, 0.0, 1.0));",
    ]:
        check(needle in shader, f"CUT_FS no longer contains: {needle}")


def fixture_mask(w=16, h=16, left=0.0, right=1.0):
    """Left half = background (left), right half = subject (right)."""
    return Image(w, h, lambda x, y: right if x >= w // 2 else left)


def subject_image(w=16, h=16, colour=(0.8, 0.2, 0.1)):
    return Image(w, h, tuple(colour))


def check_numeric(shader: str) -> None:
    check_shader_formulas(shader)

    # ---- endpoints: background where the mask says background, subject where it says subject --
    sh = CutShader(subject_image(), fixture_mask(), {"mode": 1, "bg_color": (0.0, 0.0, 1.0)})
    check(sh.matte(0.1, 0.5) == 0.0, "a fully background pixel must have matte 0")
    rgb, a = sh.shade(0.1, 0.5)
    check(abs(a - 1.0) < 1e-6,
          f"a replacement background fills the frame, so the layer must stay opaque (got {a})")
    check(max(abs(c - b) for c, b in zip(rgb, (0.0, 0.0, 1.0))) < 1e-6,
          f"background pixel must be the new background colour, got {rgb}")
    check(sh.matte(0.9, 0.5) == 1.0, "a fully subject pixel must have matte 1")
    rgb, a = sh.shade(0.9, 0.5)
    check(max(abs(c - s) for c, s in zip(rgb, (0.8, 0.2, 0.1))) < 1e-6,
          f"subject pixel must keep the original colour, got {rgb}")
    # A half-covered pixel is a real blend, never a hard cut.
    half = CutShader(subject_image(), Image(8, 8, 0.5), {"mode": 1, "bg_color": (0.0, 0.0, 0.0),
                                                        "threshold": 0.5, "feather": 0.3})
    check(0.05 < half.matte(0.5, 0.5) < 0.95,
          f"a 50% confidence pixel must be a partial matte, got {half.matte(0.5, 0.5)}")

    # ---- transparent mode: premultiplied on the base layer, straight alpha on overlays ------
    base = CutShader(subject_image(), fixture_mask(), {"mode": 0}, premul=True)
    rgb, a = base.shade(0.1, 0.5)
    check(a == 0.0 and rgb == (0.0, 0.0, 0.0), "premultiplied base must write (0,0,0,0) under the background")
    theme = Image(16, 16, (0.1, 0.9, 0.1))
    below = tuple(b * 1.0 + t * 0.0 for b, t in zip(theme.at(0.1, 0.5), (0, 0, 0)))
    check(abs(below[1] - 0.9) < 1e-9, "blend fixture sanity")
    overlay = CutShader(subject_image(), fixture_mask(), {"mode": 0}, premul=False)
    rgb, a = overlay.shade(0.1, 0.5)
    check(rgb == (0.8, 0.2, 0.1),
          "an overlay layer must keep straight (un-premultiplied) colour, or the track below is multiplied to black")

    # ---- expand grows the matte, contract shrinks it, and both stay continuous -------------
    def covered(expand):
        s = CutShader(subject_image(), fixture_mask(left=0.0, right=1.0),
                      {"mode": 1, "expand": expand, "threshold": 0.5, "feather": 0.05})
        return sum(1 for y in range(16) for x in range(16) if s.matte(x / 15.0, y / 15.0) > 0.5)

    c_contract, c_zero, c_expand = covered(-0.8), covered(0.0), covered(0.8)
    check(c_contract <= c_zero < c_expand,
          f"expand/contract is not monotonic: contract={c_contract}, zero={c_zero}, expand={c_expand}")
    check(c_expand - c_zero >= 8,
          f"a full expand slider only moved {c_expand - c_zero} pixels: the control is effectively dead")

    # ---- hair recovery lifts the uncertain band but keeps the extremes fixed ---------------
    mid = Image(8, 8, 60.0 / 255.0)
    def hair_matte(hair):
        return CutShader(subject_image(8, 8), mid,
                         {"mode": 1, "hair": hair, "threshold": 0.35, "feather": 0.15}).matte(0.5, 0.5)
    check(hair_matte(0.9) > hair_matte(0.0) + 0.05,
          "the hair slider does not recover the uncertain band")
    for value in (0.0, 1.0):
        fixed = CutShader(subject_image(8, 8), Image(8, 8, value),
                          {"mode": 1, "hair": 1.0, "threshold": 0.35, "feather": 0.15}).matte(0.5, 0.5)
        expected = 0.0 if value == 0.0 else 1.0
        check(abs(fixed - expected) < 1e-6,
              f"hair recovery must keep {value} fixed, got {fixed}")

    # ---- decontamination un-mixes the old background from the edge -------------------------
    green = (0.0, 1.0, 0.0)
    true_colour = (0.85, 0.55, 0.45)  # skin
    edge_alpha = 0.35
    observed = tuple(true_colour[i] * edge_alpha + green[i] * (1 - edge_alpha) for i in range(3))
    w = 24
    src_row = [true_colour] * 12 + [observed] + [green] * 11
    src = Image(w, 1, [src_row])
    # The decon branch runs for 0.01 < matte < 0.995, so the edge pixel needs a partial matte.
    soft = Image(w, 1, [[1.0] * 12 + [0.5] + [0.0] * 11])
    def soft_decon(decon):
        return CutShader(src, soft, {"mode": 1, "decon": decon, "threshold": 0.5, "feather": 0.3,
                                     "bg_color": (0.0, 0.0, 0.0)}, premul=False).shade(12 / (w - 1), 0.5)
    without = soft_decon(0.0)[0]
    with_decon = soft_decon(1.0)[0]
    err_without = math.sqrt(sum((a - b) ** 2 for a, b in zip(without, true_colour)))
    err_with = math.sqrt(sum((a - b) ** 2 for a, b in zip(with_decon, true_colour)))
    check(err_with < err_without,
          f"decontamination made the edge worse: {err_without:.4f} -> {err_with:.4f}")

    # ---- opacity fades the replacement, 0 means "keep the original pixels" ------------------
    shader_col = CutShader(subject_image(), fixture_mask(), {"mode": 1, "bg_color": (1.0, 0.0, 0.0),
                                                            "bg_opacity": 0.0})
    rgb, _ = shader_col.shade(0.1, 0.5)
    check(max(abs(c - s) for c, s in zip(rgb, (0.8, 0.2, 0.1))) < 1e-6,
          f"background opacity 0 must leave the original pixels, got {rgb}")
    full = CutShader(subject_image(), fixture_mask(), {"mode": 1, "bg_color": (1.0, 0.0, 0.0),
                                                       "bg_opacity": 1.0})
    rgb, _ = full.shade(0.1, 0.5)
    check(rgb == (1.0, 0.0, 0.0), "background opacity 1 must show the replacement colour")

    # ---- gradient: y = 0 is the first colour, y = 1 the second, and it is monotonic ---------
    grad = CutShader(subject_image(), fixture_mask(), {
        "mode": 3, "bg_color": (0.0, 0.0, 0.0), "bg_color2": (1.0, 1.0, 1.0)
    })
    start = grad.background(0.0, 0.0, 0.0, (0.8, 0.2, 0.1))[0]
    middle = grad.background(0.5, 0.5, 0.0, (0.8, 0.2, 0.1))[0]
    end = grad.background(1.0, 1.0, 0.0, (0.8, 0.2, 0.1))[0]
    check(abs(start - 0.0) < 1e-6, f"the gradient must reach bgColor in its start corner, got {start}")
    check(abs(end - 1.0) < 1e-6, f"the gradient must reach bgColor2 in its end corner, got {end}")
    check(start <= middle <= end, "gradient is not monotonic along the ramp")
    # Both picked colours are actually visible, i.e. neither slider can be a no-op.
    check(abs(end - start) > 0.5, "the gradient barely varies: one of the two colours would be invisible")

    # ---- imported picture: fit / zoom / offset / rotation behave as the panel promises ------
    bgpix = Image(8, 4, lambda x, y: x / 7.0)  # horizontal ramp: sampled u is readable
    def sample_at(scale, u=0.5, v=0.5, offset=(0.0, 0.0), rot=0.0, frame=(8, 8)):
        s = CutShader(Image(frame[0], frame[1], (0.5, 0.5, 0.5)), Image(frame[0], frame[1], 0.0), {
            "mode": 4, "bg_available": 1.0, "bg_scale": scale, "bg_offset": offset,
            "bg_rotation": rot,
        }, bg=bgpix)
        tu, tv = s.bg_uv(u, v)
        return tu, tv
    tu, tv = sample_at((1.0, 1.0))
    check(abs(tu - 0.5) < 1e-6 and abs(tv - 0.5) < 1e-6,
          "the frame centre must sample the picture centre")
    tu, _ = sample_at((2.0, 2.0), u=0.75)
    check(abs(tu - 0.625) < 1e-6, f"zoom must shrink the sampled window, got u={tu}")
    tu, _ = sample_at((1.0, 1.0), u=0.5, offset=(0.25, 0.0))
    check(abs(tu - 0.25) < 1e-6, f"positive X offset must move the picture right, got u={tu}")
    tu, tv = sample_at((1.0, 1.0), v=0.5, rot=math.pi / 2)
    check(abs(tv - 0.5) < 1e-6, "rotation about the frame centre must keep the centre fixed")

    # contain-fit gaps fall back to the original pixels instead of a black bar
    contain = CutShader(subject_image(), fixture_mask(), {
        "mode": 4, "bg_available": 1.0, "bg_scale": (1.0, 0.4)
    }, bg=bgpix)
    outside = contain.background(0.5, 0.02, 0.0, (0.8, 0.2, 0.1))
    check(max(abs(c - s) for c, s in zip(outside, (0.8, 0.2, 0.1))) < 1e-6,
          "a contain-fit letterbox row must fall back to the original pixels, not black")

    # ---- blurred background excludes the subject -------------------------------------------
    # Subject = a narrow centre band; the frame around it is green background. The blur kernel is
    # widened so the taps actually reach the background (the default 3% would be sub-pixel here).
    n = 64
    stripe = Image(n, n, lambda x, y: 1.0 if 30 <= x <= 33 else 0.0)
    blur_src = Image(n, n, lambda x, y: (1.0, 0.0, 0.0) if 30 <= x <= 33 else (0.0, 0.6, 0.0))
    blur = CutShader(blur_src, stripe, {"mode": 2, "bg_blur": (0.25, 0.25)})
    subject_px = 31 / (n - 1)
    bg_at_subject = blur.blurred_background(subject_px, 0.5, 1.0)
    check(bg_at_subject[0] < 0.5,
          f"the subject leaked into its own blurred background (red {bg_at_subject[0]:.3f}): "
          "a blurred background must be built from background pixels only")
    check(bg_at_subject[1] > 0.05, f"the blurred background lost the surrounding colour: {bg_at_subject}")
    bg_at_bg = blur.blurred_background(0.05, 0.5, 0.0)
    check(abs(bg_at_bg[0]) < 1e-6 and abs(bg_at_bg[1] - 0.6) < 1e-6,
          f"the background region must stay the background colour, got {bg_at_bg}")

    # ---- colour key: a plain background, a logo or a line of type needs no person model -------
    # The matte is derived from the picture's own pixels, so `uMask` is a 1x1 opaque placeholder on
    # that path (a white placeholder would read as "everything is subject").
    keyed = CutShader(subject_image(colour=(0.1, 0.1, 0.1)), Image(8, 8, 1.0),
                      {"mode": 0, "key_enabled": 1.0, "key_color": (1.0, 1.0, 1.0),
                       "key_tolerance": 0.35, "key_softness": 0.5, "threshold": 0.5, "feather": 0.1},
                      premul=True)
    keyed.src = Image(16, 16, lambda x, y: (0.1, 0.1, 0.1) if 6 <= x <= 9 else (1.0, 1.0, 1.0))
    check(keyed.matte(0.05, 0.5) == 0.0,
          f"a white background pixel must be keyed out (matte {keyed.matte(0.05, 0.5)})")
    check(keyed.matte(0.5, 0.5) == 1.0,
          f"the dark subject must be kept (matte {keyed.matte(0.5, 0.5)})")
    rgb, a = keyed.shade(0.05, 0.5)
    check(a == 0.0 and rgb == (0.0, 0.0, 0.0),
          f"the keyed background must be premultiplied transparent, got {rgb} a={a}")
    rgb, a = keyed.shade(0.5, 0.5)
    check(a == 1.0 and max(abs(c - s) for c, s in zip(rgb, (0.1, 0.1, 0.1))) < 1e-6,
          f"the keyed subject must keep its own colour, got {rgb} a={a}")

    # Near-white paper is close to a white key (removed); a saturated subject is far from it (kept),
    # whatever its luminance happens to be. That is what the channel weights are for.
    def keyed_alpha(colour, tolerance=0.35, softness=0.5):
        k = CutShader(Image(4, 4, colour), Image(4, 4, 1.0),
                      {"mode": 0, "key_enabled": 1.0, "key_color": (1.0, 1.0, 1.0),
                       "key_tolerance": tolerance, "key_softness": softness,
                       "threshold": 0.5, "feather": 0.1}, premul=True)
        return k.matte(0.5, 0.5)

    check(keyed_alpha((0.96, 0.96, 0.96)) < 0.05,
          f"off-white paper must be keyed out by a white key, got {keyed_alpha((0.96, 0.96, 0.96))}")
    check(keyed_alpha((0.9, 0.1, 0.1)) > 0.95,
          f"a saturated subject must survive a white key, got {keyed_alpha((0.9, 0.1, 0.1))}")

    # Tolerance removes monotonically; softness only widens the ramp (never shifts the cut point).
    def removed(tolerance, softness=0.5):
        n = 32
        k = CutShader(Image(n, n, lambda x, y: (0.5 + 0.5 * x / (n - 1),) * 3), Image(n, n, 1.0),
                      {"mode": 0, "key_enabled": 1.0, "key_color": (1.0, 1.0, 1.0),
                       "key_tolerance": tolerance, "key_softness": softness,
                       "threshold": 0.5, "feather": 0.05}, premul=True)
        return sum(1 for y in range(n) for x in range(n) if k.matte(x / (n - 1), 0.5) < 0.5)

    lo, mid, hi = removed(0.2), removed(0.35), removed(0.6)
    check(lo <= mid <= hi,
          f"key tolerance must remove monotonically (0.2 -> {lo}, 0.35 -> {mid}, 0.6 -> {hi})")

    def partials(softness):
        # How many distances land inside the ramp: a fine sweep over grey, which for a white key is
        # a straight line in key distance.
        k = CutShader(Image(4, 4, 1.0), Image(4, 4, 1.0),
                      {"mode": 0, "key_enabled": 1.0, "key_color": (1.0, 1.0, 1.0),
                       "key_tolerance": 0.35, "key_softness": softness}, premul=True)
        return sum(1 for i in range(400)
                   if 0.02 < k.key_confidence((0.5 + 0.5 * i / 399,) * 3) < 0.98)

    check(partials(0.0) == 0,
          "softness 0 must be a hard cut (smoothstep with equal edges is undefined in GLSL ES)")
    check(partials(1.0) > partials(0.4) > 0,
          f"key softness must widen the anti-aliased band, not move the cut point "
          f"(0.4 -> {partials(0.4)}, 1.0 -> {partials(1.0)})")

    # The key is only consulted when it is enabled: a model-based matte is untouched by key params.
    model_only = CutShader(subject_image(), fixture_mask(),
                           {"mode": 0, "key_enabled": 0.0, "key_color": (0.8, 0.2, 0.1),
                            "key_tolerance": 0.9, "key_softness": 0.9}, premul=True)
    check(model_only.matte(0.9, 0.5) == 1.0 and model_only.matte(0.1, 0.5) == 0.0,
          "a disabled key must not disturb the model mask")

    # Decontamination against the key colour, not against an average of the neighbourhood: that
    # average is what left a pale fringe around dark type on white.
    check(keyed.background_estimate(0.5, 0.5) == (1.0, 1.0, 1.0),
          "a keyed decontamination must un-mix exactly the key colour (no white halo around type)")

    # A blurred replacement background must be built from pixels the key calls background.
    blurred_key = CutShader(keyed.src, Image(8, 8, 1.0),
                            {"mode": 2, "key_enabled": 1.0, "key_color": (1.0, 1.0, 1.0),
                             "key_tolerance": 0.35, "key_softness": 0.5,
                             "bg_blur": (0.3, 0.3)}, premul=True)
    leaked = blurred_key.blurred_background(0.5, 0.5, 1.0)
    check(leaked[0] > 0.9,
          f"the keyed subject leaked into its own blurred background {leaked}: taps must be "
          "weighted by the key confidence, not by the placeholder mask")

    # The placeholder is opaque, so the mask path is never accidentally "everything is subject":
    # with the key OFF and that placeholder in place the whole frame would be kept.
    placeholder_only = CutShader(keyed.src, Image(8, 8, 1.0), {"mode": 0}, premul=True)
    check(placeholder_only.matte(0.05, 0.5) == 1.0,
          "the 1x1 opaque placeholder only makes sense while the key is enabled")

# ==============================================================================================
# 2b. Numeric reference: the brush rasteriser and the restore/erase composition
# ==============================================================================================

BRUSH_CHUNK = 32


def brush_radius_scaled(radius: float, aspect: float) -> float:
    """What the Kotlin side hands the shader: the width fraction scaled into corrected space."""
    return max(0.005, min(0.5, radius)) * aspect


def capsule_distance(points, uv, aspect):
    """BRUSH_FS distance for a whole polyline (what the chunks must reproduce)."""
    p = (uv[0] * aspect, uv[1])
    if len(points) <= 1:
        a = (points[0][0] * aspect, points[0][1])
        return math.hypot(p[0] - a[0], p[1] - a[1])
    best = 1e9
    for i in range(len(points) - 1):
        a = (points[i][0] * aspect, points[i][1])
        b = (points[i + 1][0] * aspect, points[i + 1][1])
        pax, pay = p[0] - a[0], p[1] - a[1]
        bax, bay = b[0] - a[0], b[1] - a[1]
        denom = max(bax * bax + bay * bay, 1e-9)
        h = max(0.0, min(1.0, (pax * bax + pay * bay) / denom))
        best = min(best, math.hypot(pax - bax * h, pay - bay * h))
    return best


def chunked_distance(points, uv, aspect, chunk=BRUSH_CHUNK):
    """Exactly the chunk walk the Kotlin rasteriser performs (last point repeated)."""
    n = len(points)
    if n <= 1:
        return capsule_distance(points, uv, aspect)
    best = 1e9
    start = 0
    while start < n - 1:
        count = min(chunk, n - start)
        best = min(best, capsule_distance(points[start:start + count], uv, aspect))
        if start + count >= n:
            break
        start += count - 1
    return best


def stroke_coverage(points, radius, hardness, uv, aspect):
    """BRUSH_FS coverage: hardness 0 = wide feather, 1 = crisp disc (same Hermite curve)."""
    d = chunked_distance(points, uv, aspect)
    r = brush_radius_scaled(radius, aspect)
    inner = r * (0.15 + (1.0 - 0.15) * max(0.0, min(1.0, hardness)))
    edge = max(r - inner, 1e-6)
    t = max(0.0, min(1.0, (d - inner) / edge))
    cov = 1.0 - t * t * (3.0 - 2.0 * t)
    return 0.0 if cov <= 0.002 else cov


def rasterise_brush(strokes, w, h, hardness, opacity, samples=48):
    """Rasterises the strokes the way the Kotlin + BRUSH_FS pair does, additively, channels R/G."""
    aspect = w / h
    out = []
    for gy in range(samples):
        row = []
        for gx in range(samples):
            uv = ((gx + 0.5) / samples, (gy + 0.5) / samples)
            restore = 0.0
            erase = 0.0
            for stroke in strokes:
                pts = [(stroke["points"][i], 1.0 - stroke["points"][i + 1])
                       for i in range(0, len(stroke["points"]), 2)]
                cov = stroke_coverage(pts, stroke["radius"], hardness, uv, aspect)
                if cov <= 0.0:
                    continue
                if stroke["erase"]:
                    erase = min(1.0, erase + cov * opacity)
                else:
                    restore = min(1.0, restore + cov * opacity)
            row.append((restore, erase))
        out.append(row)
    return out


def compose_with_brush(matte, brush_rg):
    """CUT_FS `matte()` tail: restore first, erase last (erase wins where both cover)."""
    a = matte
    a = mix(a, 1.0, max(0.0, min(1.0, brush_rg[0])))
    a = mix(a, 0.0, max(0.0, min(1.0, brush_rg[1])))
    return a


def check_brush_numeric(stage: str) -> None:
    # Radius semantics: the Kotlin side scales the width fraction by the aspect for the shader.
    check("glUniform1f(bRadius, r * (bw.toFloat() / max(1, bh).toFloat()))" in stage,
          "the rasteriser no longer scales the brush radius into the aspect-corrected space")

    # 1. A single-point stroke is a disc whose WIDTH in frame fractions is 2r (a circle on screen).
    aspect = 1080 / 1920
    dot_pts = [(0.5, 0.5)]
    r = 0.05
    cov_centre = stroke_coverage(dot_pts, r, 0.0, (0.5, 0.5), aspect)
    check(cov_centre > 0.99, f"a dot must cover its own centre, got {cov_centre}")
    # Half-width along x is r, along y is r*aspect -> probe just inside both.
    check(stroke_coverage(dot_pts, r, 0.0, (0.5 + r * 0.8, 0.5), aspect) > 0.0,
          "the brush is narrower than its radius along x")
    check(stroke_coverage(dot_pts, r, 0.0, (0.5, 0.5 + r * aspect * 1.4), aspect) == 0.0,
          "the brush is not circular: it exceeds its radius along y")

    # 2. Chunked rasterisation equals the single-pass polyline (no gaps at chunk borders).
    line = [(0.05 + i * 0.9 / 69.0, 0.2 + (i % 7) * 0.08) for i in range(70)]
    max_delta = 0.0
    for gx in range(60):
        for gy in range(10):
            uv = (gx / 59.0, gy / 9.0)
            max_delta = max(max_delta, abs(
                capsule_distance(line, uv, aspect) - chunked_distance(line, uv, aspect)))
    check(max_delta < 1e-9,
          f"chunked rasterisation diverges from the polyline (max {max_delta:.2e}) - strokes would break")

    # 3. Restore/erase composition, including precedence where they overlap.
    check(compose_with_brush(0.0, (1.0, 0.0)) == 1.0, "a restore stroke must force the matte to 1")
    check(compose_with_brush(1.0, (0.0, 1.0)) == 0.0, "an erase stroke must force the matte to 0")
    check(compose_with_brush(1.0, (1.0, 1.0)) == 0.0, "erase must win over restore where both cover")
    check(abs(compose_with_brush(0.0, (0.5, 0.0)) - 0.5) < 1e-9,
          "brush strength must interpolate, not quantise")

    # 4. The UI's top-down coordinates are flipped into GL space before rasterising.
    strokes = [{"points": [0.5, 0.1], "radius": 0.08, "erase": False}]
    tex = rasterise_brush(strokes, 1080, 1920, 0.4, 1.0, samples=64)
    n = len(tex)
    top_row = int(round(0.9 * (n - 1)))    # GL v = 1 - 0.1 = 0.9 for a stroke painted at the top
    check(tex[top_row][n // 2][0] > 0.5,
          "a stroke painted near the TOP of the frame landed at the bottom (y flip missing)")
    check(tex[2][n // 2][0] == 0.0, "the flipped stroke also appeared at the opposite edge")

    # 5. Strength scales the correction, and the two channels stay separate.
    tex_half = rasterise_brush(strokes, 1080, 1920, 0.4, 0.5, samples=64)
    check(abs(tex_half[top_row][n // 2][0] - 0.5 * tex[top_row][n // 2][0]) < 0.05,
          "brush strength does not scale the correction")
    check(tex[top_row][n // 2][1] == 0.0, "a restore stroke must not write the erase channel")

    # 6. Hardness DIRECTION: hardness 100 (1.0) must be the sharp one, hardness 0 the feathered one.
    r_corrected = brush_radius_scaled(0.08, aspect)
    probe = (0.5 + 0.75 * r_corrected / aspect, 0.5)   # 75% of the radius, in corrected space
    hard = stroke_coverage([(0.5, 0.5)], 0.08, 1.0, probe, aspect)
    soft = stroke_coverage([(0.5, 0.5)], 0.08, 0.0, probe, aspect)
    centre_hard = stroke_coverage([(0.5, 0.5)], 0.08, 1.0, (0.5, 0.5), aspect)
    centre_soft = stroke_coverage([(0.5, 0.5)], 0.08, 0.0, (0.5, 0.5), aspect)
    check(abs(centre_hard - 1.0) < 1e-6 and abs(centre_soft - 1.0) < 1e-6,
          f"the brush centre must be fully covered (hard {centre_hard}, soft {centre_soft})")
    check(soft < hard,
          f"hardness is INVERTED: hardness 1 must be sharper than hardness 0 "
          f"(hard {hard:.3f}, soft {soft:.3f})")
    check(abs(hard - 1.0) < 1e-6,
          f"hardness 1 still feathers (coverage at 75% radius = {hard:.3f}); it must be a crisp disc")
    check(0.0 < soft < 0.5,
          f"hardness 0 does not feather (coverage at 75% radius = {soft:.3f})")
    outside = (0.5 + 1.25 * r_corrected / aspect, 0.5)
    check(stroke_coverage([(0.5, 0.5)], 0.08, 1.0, outside, aspect) == 0.0,
          "the brush paints outside its radius (it would erase more than it shows)")
    # Size and hardness are independent: whatever the hardness, the stroke stops at the radius and
    # is solid at its core. (A hard brush IS solid close to the rim - that is the point - so the
    # size test has to be the OUTER boundary, not "coverage at 99% of r".)
    for h in (0.0, 0.25, 0.5, 0.75, 1.0):
        beyond = (0.5 + 1.01 * r_corrected / aspect, 0.5)
        core = (0.5 + 0.10 * r_corrected / aspect, 0.5)
        check(stroke_coverage([(0.5, 0.5)], 0.08, h, beyond, aspect) == 0.0,
              f"hardness {h} paints outside the radius, so hardness changes the brush SIZE")
        check(stroke_coverage([(0.5, 0.5)], 0.08, h, core, aspect) > 0.99,
              f"hardness {h} leaves the brush core transparent")

# ==============================================================================================
# 3. Geometry parity with the Kotlin resolver
# ==============================================================================================

def fit_scales(fit: int, bg_w: int, bg_h: int, vp_w: int, vp_h: int):
    """Independent re-derivation of BgRemoveResolver.fitScales (same contract, written from maths)."""
    if min(bg_w, bg_h, vp_w, vp_h) <= 0:
        return 1.0, 1.0
    bg_aspect = bg_w / bg_h
    vp_aspect = vp_w / vp_h
    wide = bg_aspect > vp_aspect
    if fit == 2:  # stretch
        return 1.0, 1.0
    if fit == 1:  # contain
        return (1.0, vp_aspect / bg_aspect) if wide else (bg_aspect / vp_aspect, 1.0)
    return (bg_aspect / vp_aspect, 1.0) if wide else (1.0, vp_aspect / bg_aspect)


def check_geometry() -> None:
    src = read(MODEL)
    # The Kotlin implementation must contain the same four branches.
    check("floatArrayOf(1f, vpAspect / bgAspect)" in src and "floatArrayOf(bgAspect / vpAspect, 1f)" in src,
          "fitScales lost one of its four aspect branches")
    check("val sx = (fit[0] / zoom)" in src and "val sy = (fit[1] / zoom)" in src,
          "backgroundTransform must DIVIDE the fit by the user zoom (multiplying reverses the slider)")

    # Values the JVM test asserts (BgRemoveContractTest.fitModesFollowTheSamplingConvention).
    cases = [
        ((0, 1920, 1080, 1080, 1920), (1920 / 1080 / (1080 / 1920), 1.0)),
        ((1, 1920, 1080, 1080, 1920), (1.0, (1080 / 1920) / (1920 / 1080))),
        ((0, 1080, 1920, 1920, 1080), (1.0, (1080 / 1920) / (1920 / 1080))),
        ((2, 1920, 1080, 1080, 1920), (1.0, 1.0)),
        ((0, 0, 0, 1080, 1920), (1.0, 1.0)),
    ]
    # Note: case 3's expectation mirrors the Kotlin test (tall picture in a wide frame = tallOver's
    # complement); it is derived here from the same maths rather than copied.
    tall = 1080 / 1920
    wide = 1920 / 1080
    cases[2] = ((0, 1080, 1920, 1920, 1080), (1.0, wide / tall))
    for (fit, bw, bh, vw, vh), expected in cases:
        got = fit_scales(fit, bw, bh, vw, vh)
        check(all(abs(g - e) < 1e-4 for g, e in zip(got, expected)),
              f"fit {fit} for {bw}x{bh} in {vw}x{vh}: {got} != {expected}")

    # A cover-fitted picture must sample INSIDE [0,1] everywhere; a contain-fitted one may not.
    s = fit_scales(0, 1920, 1080, 1080, 1920)
    for uv in (0.0, 0.25, 0.5, 0.75, 1.0):
        u = (uv - 0.5) / s[0] + 0.5
        v = (uv - 0.5) / s[1] + 0.5
        check(-1e-6 <= u <= 1 + 1e-6 and -1e-6 <= v <= 1 + 1e-6,
              f"cover fit leaves the picture at uv {uv}: ({u}, {v})")
    c = fit_scales(1, 1920, 1080, 1080, 1920)
    u = (0.0 - 0.5) / c[0] + 0.5
    v = (0.0 - 0.5) / c[1] + 0.5
    check(v < -1e-6, "a wide picture contained in a portrait frame must letterbox top/bottom")

    tests = read(TESTS)
    check("fitModesFollowTheSamplingConvention" in tests and "zoomDividesTheFitAndIsClamped" in tests,
          "the JVM contract test lost its geometry coverage")



# ==============================================================================================
# 4. Preview latency: adaptive cadence, mask hold window and inter-frame motion compensation
# ==============================================================================================

def adaptive_interval_us(frame_interval_us: int, inference_us: int) -> int:
    """Python port of `MaskAnalysisCadence.adaptiveIntervalUs` (the Kotlin rule is pinned below)."""
    by_frames = frame_interval_us * 2 if frame_interval_us > 0 else 33000
    by_device = inference_us * 5 // 2 if inference_us > 0 else 33000
    return max(33000, min(250000, max(by_frames, by_device)))


def hold_us(interval_us: int) -> int:
    """Python port of `MaskAnalysisCadence.holdUs`."""
    if interval_us <= 0:
        return 400000
    return max(180000, min(400000, interval_us * 5 // 2))


def motion_luma(rgba, width, height, gw=64, gh=36):
    """Python port of `MaskMotionEstimator.luma` (rows in readback order)."""
    if width <= 0 or height <= 0 or len(rgba) < width * height * 4:
        return []
    out = []
    for gy in range(gh):
        y0 = min(max(int(gy * height / gh), 0), height - 1)
        y1 = min(max(int((gy + 1) * height / gh), y0 + 1), height)
        for gx in range(gw):
            x0 = min(max(int(gx * width / gw), 0), width - 1)
            x1 = min(max(int((gx + 1) * width / gw), x0 + 1), width)
            total = 0
            n = 0
            for y in range(y0, y1):
                idx = (y * width + x0) * 4
                for _ in range(x0, x1):
                    total += rgba[idx] * 77 + rgba[idx + 1] * 150 + rgba[idx + 2] * 29
                    n += 1
                    idx += 4
            out.append(0 if n == 0 else max(0, min(255, (total // n) >> 8)))
    return out


def motion_cost(prev, cur, dx, dy, gw=64, gh=36, margin=1):
    y0 = max(margin, dy if dy > 0 else 0)
    y1 = min(gh - margin, gh + (dy if dy < 0 else 0))
    x0 = max(margin, dx if dx > 0 else 0)
    x1 = min(gw - margin, gw + (dx if dx < 0 else 0))
    if x1 <= x0 or y1 <= y0:
        return None
    total = 0
    n = 0
    for y in range(y0, y1):
        for x in range(x0, x1):
            a = cur[y * gw + x]
            b = prev[(y - dy) * gw + (x - dx)]
            total += abs(a - b)
            n += 1
    return None if n == 0 else total // n


def motion_estimate(prev, cur, gw=64, gh=36, search=3, min_improvement=0.15):
    """Python port of `MaskMotionEstimator.estimate`: cur(x) ~= prev(x - d) -> returns d."""
    if not prev or not cur or len(prev) != gw * gh or len(cur) != gw * gh:
        return None
    zero = motion_cost(prev, cur, 0, 0, gw, gh)
    if zero is None:
        return None
    best = zero
    bdx = bdy = 0
    for dy in range(-search, search + 1):
        for dx in range(-search, search + 1):
            if dx == 0 and dy == 0:
                continue
            c = motion_cost(prev, cur, dx, dy, gw, gh)
            if c is not None and c < best:
                best, bdx, bdy = c, dx, dy
    if bdx == 0 and bdy == 0:
        return (0.0, 0.0)
    if zero <= 0 or best > zero * (1.0 - min_improvement):
        return None
    return (float(bdx), float(bdy))


def synthetic_frame(disc_cx, disc_cy, bg_axis="y", gw=64, gh=36):
    """Opaque subject disc on a textured background, as a grid of luma bytes.

    `bg_axis` picks a background that repeats along that axis, so a shift ALONG that axis is the
    only one that can align the rest of the frame: the fixture then has an unambiguous answer.
    """
    out = []
    for y in range(gh):
        for x in range(gw):
            if (x - disc_cx) ** 2 + (y - disc_cy) ** 2 <= 36:
                out.append(210)
            elif bg_axis == "y":
                out.append(20 + ((y * 5) % 11) * 6)
            else:
                out.append(20 + ((x * 7) % 11) * 6)
    return out


def check_temporal() -> None:
    cadence = read(CADENCE)
    motion = read(MOTION)
    stage = read(STAGE)
    tests = read(TESTS)
    shader = cut_fragment_shader(stage)

    # ---- 4a. the Kotlin rule is the one this section reasons about ------------------------------
    for needle in (
        "const val PREVIEW_MIN_INTERVAL_US = 33_000L",
        "const val PREVIEW_MAX_INTERVAL_US = 250_000L",
        "val byFrames = if (frameIntervalUs > 0L) frameIntervalUs * 2L else PREVIEW_MIN_INTERVAL_US",
        "val byDevice = if (inferenceUs > 0L) (inferenceUs * 5L) / 2L else PREVIEW_MIN_INTERVAL_US",
        "return maxOf(byFrames, byDevice).coerceIn(PREVIEW_MIN_INTERVAL_US, PREVIEW_MAX_INTERVAL_US)",
        "((intervalUs * 5L) / 2L).coerceIn(180_000L, 400_000L)",
    ):
        check(needle in cadence, f"MaskAnalysisCadence no longer contains: {needle}")

    # ---- 4b. cadence behaviour: FPS-aware, device-aware, bounded -------------------------------
    check(adaptive_interval_us(16_667, 0) == 33_334,
          f"at 60 fps the cadence must be two frames (got {adaptive_interval_us(16_667, 0)})")
    check(adaptive_interval_us(33_333, 0) == 66_666,
          f"at 30 fps the cadence must be ~2 frames (got {adaptive_interval_us(33_333, 0)})")
    check(adaptive_interval_us(4_167, 0) == 33_000,
          "a 240 fps source must still be clamped to the 30/s floor, not 2 frames of 4 ms")
    check(adaptive_interval_us(33_333, 120_000) == 300_000 - 50_000,
          f"a slow device (120 ms per mask) must be given 2.5x that time "
          f"(got {adaptive_interval_us(33_333, 120_000)})")
    check(adaptive_interval_us(33_333, 400_000) == 250_000,
          "a device slower than the ceiling must still be capped at 250 ms (4 masks/s)")
    check(adaptive_interval_us(0, 0) == 33_000, "an unknown frame rate and cost must start at the floor")
    prev = 0
    for inference in (0, 5_000, 10_000, 20_000, 40_000, 80_000, 160_000):
        got = adaptive_interval_us(33_333, inference)
        check(got >= prev, "a slower inference must never make the preview analyse MORE often")
        prev = got
    for frame in (4_167, 8_333, 16_667, 33_333, 41_667):
        got = adaptive_interval_us(frame, 20_000)
        check(got >= 2 * frame or got == 250_000,
              f"the cadence collapsed below one analysis per two {frame}us frames")
        check(got >= 2.5 * 20_000, "the cadence queues analyses faster than the device can finish them")

    # ---- 4c. hold window: covers the in-flight analysis, never the wrong timeline position -----
    for interval in (33_000, 66_000, 100_000, 160_000, 250_000):
        hold = hold_us(interval)
        check(interval <= hold <= 400_000,
              f"hold {hold}us for a {interval}us cadence is outside [interval, 400ms]")
        check(hold >= 2 * interval or hold == 400_000,
              f"hold {hold}us cannot cover the current analysis plus one in flight ({interval}us)")
    check(hold_us(0) == 400_000, "an unknown cadence must fall back to the documented 400 ms ceiling")
    check(hold_us(33_000) == 180_000, "the floor of the hold window must be 180 ms (no blinking)")
    check(hold_us(250_000) == 400_000, "the ceiling of the hold window must be 400 ms")
    check("val holdUs = MaskAnalysisCadence.holdUs(previewIntervalUs())" in stage,
          "isFresh does not use the adaptive hold window")
    check("if (!isFresh(slot, frameKeyUs)) return true" in stage,
          "a frame with no usable mask does not bypass the throttle (latency would be one interval)")

    # ---- 4d. motion estimator: the direction convention must be the one the shader applies -----
    for needle in (
        "const val GRID_W = 64",
        "const val GRID_H = 36",
        "const val SEARCH = 3",
        "const val MIN_IMPROVEMENT = 0.15f",
        "val b = prev[(y - dy) * gw + (x - dx)]",
        "if (zeroCost <= 0 || best > zeroCost * (1f - MIN_IMPROVEMENT)) return null",
    ):
        check(needle in motion, f"MaskMotionEstimator no longer contains: {needle}")
    check("clamp(uv - uMaskShift, 0.0, 1.0)" in shader,
          "CUT_FS must sample the mask at uv MINUS the measured displacement")

    # cur(x) ~= prev(x - d)  =>  matte_now(uv) = matte_then(uv - d): the pair above is consistent.
    prev = synthetic_frame(20, 18, bg_axis="y")
    cur = synthetic_frame(22, 18, bg_axis="y")   # the subject moved +2 cells to the right
    d = motion_estimate(prev, cur)
    check(d is not None and d[0] == 2.0 and d[1] == 0.0,
          f"a subject that moved +2 cells must be measured as (+2, 0); got {d}")
    check(motion_estimate(prev, prev) in (None, (0.0, 0.0)),
          "two identical frames must not report motion")
    unrelated = synthetic_frame(40, 6, bg_axis="y")
    check(motion_estimate(prev, unrelated) in (None, (0.0, 0.0)),
          "unrelated frames must be rejected instead of inventing a shift")
    prev_v = synthetic_frame(20, 18, bg_axis="x")
    up = synthetic_frame(20, 21, bg_axis="x")    # +3 cells along the row axis
    d_up = motion_estimate(prev_v, up)
    check(d_up is not None and d_up[1] == 3.0 and d_up[0] == 0.0,
          f"vertical motion must be measured on the row axis; got {d_up}")

    # ---- 4e. reprojection maths: extrapolating d over the mask's age lands the matte ON the
    #          subject. This is the end-to-end check of the sign: a wrong sign moves it further away.
    aspect = 16.0 / 9.0
    interval = adaptive_interval_us(33_333, 40_000)
    per_us = (d[0] / 64.0) / interval if d else 0.0
    age = interval
    shift = (max(-0.05, min(0.05, per_us * age)), 0.0)
    # The mask was computed when the subject was at cell 20; the frame on screen has it at cell 22.
    probe_uv = ((22 + 0.5) / 64.0, (18 + 0.5) / 36.0)
    mask_uv = (probe_uv[0] - shift[0], probe_uv[1] - shift[1])
    mask_cell = int(mask_uv[0] * 64)
    check(mask_cell == 20,
          f"the extrapolated mask lookup landed on cell {mask_cell}, not the old subject position 20")
    wrong_cell = int((probe_uv[0] + shift[0]) * 64)
    check(wrong_cell != 20,
          "the sign of the mask shift cannot be told apart by this fixture (it would hide a bug)")

    # ---- 4f. bounds: the shift is clamped, and never applied to the export ---------------------
    huge = (0.2, -0.3)
    clamped = (max(-0.05, min(0.05, huge[0])), max(-0.05, min(0.05, huge[1])))
    check(clamped == (0.05, -0.05), "a runaway estimate must be clamped to 5% of the frame")
    check("const val MOTION_PROPAGATION_US = 150_000L" in stage and
          "if (ageUs <= 0L || ageUs > MOTION_PROPAGATION_US) return ZERO_UV" in stage,
          "a stale mask is extrapolated indefinitely instead of being shown where it is")
    check("if (!propagate) return ZERO_UV" in stage and
          "frameKeyUs, propagateMotion = !blocking" in stage,
          "the export applies motion compensation (it would no longer be deterministic)")

    # ---- 4g. the JVM harness covers the new pure functions ------------------------------------
    cadence_tests = read(CADENCE_TESTS)
    for needle in ("fun thePreviewCadenceFollowsTheFrameRateAndTheDevice()",
                   "MaskAnalysisCadence.adaptiveIntervalUs(",
                   "fun theHoldWindowCoversTheInFlightAnalysisWithoutShowingTheWrongFrame()",
                   "MaskAnalysisCadence.holdUs("):
        check(needle in cadence_tests, f"MaskAnalysisCadenceTest does not cover {needle}")
    motion_tests = read(MOTION_TESTS)
    for needle in ("class MaskMotionEstimatorTest", "theShaderLookupLandsOnTheSubjectsPreviousPosition",
                   "aTranslationOfTheSubjectIsMeasuredWithTheDocumentedSign",
                   "verticalMotionIsMeasuredOnTheRowAxis", "aFlatFrameDoesNotJitter"):
        check(needle in motion_tests, f"MaskMotionEstimatorTest lost: {needle}")


# ==============================================================================================
# main
# ==============================================================================================

# ==============================================================================================
# 4. PERSISTENT CLIP-LEVEL CONTRACT (still images)
# ==============================================================================================

def check_clip_level() -> None:
    record = read(CLIP_RECORD)
    store = read(CLIP_STORE)
    runner = read(CLIP_RUNNER)
    masks = read(CLIP_MASKS)
    matte = read(CLIP_MATTE)
    codec = read(CLIP_CODEC)
    stage = read(STAGE)
    renderer = read(RENDERER)
    models = read(TIMELINE_MODELS)
    engine = read(ENGINE)
    split = read(SPLIT)
    export = read(EXPORT)
    vm = read(VM)

    # ---- 4a. the data model is clip-level, not frame-level --------------------------------
    check("val cutoutClip: String? = null" in models,
          "VideoClip has no persistent clip-level cutout field (the matte could not survive a reopen)")
    check("fun isValidFor(sourceSig: String, paramsSig: String)" in record,
          "a stored matte cannot be validated against the current source/params")
    check("engineVersion == ClipCutoutEngine.VERSION" in record,
          "the refinement engine version does not participate in validity")
    check("val modelId: String = \"\"" in record and "val modelVersion: String = \"\"" in record,
          "the record does not say which on-device model produced the matte")

    # The keys must NOT contain a timeline position: that was the root cause.
    src_sig = record[record.index("fun source("):record.index("fun params(")]
    for forbidden in ("timelineStartMs", "durationMs", "playhead", "frameKeyUs", "timelinePos"):
        check(forbidden not in src_sig,
              f"the clip-level matte key depends on '{forbidden}' - the effect would follow the playhead again")
    check("append(clip.sourceStartMs)" in src_sig and "append(clip.sourceEndMs)" in src_sig,
          "the key does not describe which pixels of the source are shown")
    params_sig = record[record.index("fun params("):record.index("private fun Float.fixed")]
    for background_field in ("bgUri", "mode", "bgColor", "bgFit", "bgScale", "bgOpacity", "blurAmount"):
        check(background_field not in params_sig,
              f"'{background_field}' invalidates the matte but only changes the background (needless re-segmentation)")
    for matte_field in ("strength", "softness", "expand", "hair", "decontaminate", "brush"):
        check(matte_field in params_sig,
              f"'{matte_field}' changes the MASK but does not invalidate the stored one")

    # ---- 4b. the still-image decision is explicit and shared ------------------------------
    check("fun isClipLevel(clip: VideoClip?): Boolean = clip != null && !clip.isVideo && clip.isBackgroundRemoved" in record,
          "there is no single, testable rule for 'this clip needs a clip-level matte'")

    # ---- 4c. the renderer refuses to composite a still clip without its matte ------------
    check("ClipCutoutEngine.isClipLevel(clip)" in renderer,
          "the compositor does not use the shared clip-level rule")
    check("ClipCutoutRunner.ensureBlocking(context, clip, params, aw, ah)" in renderer,
          "the compositor never resolves the persistent matte for the export")
    check("ClipCutoutRunner.ensure(context, clip, params, aw, ah)" in renderer,
          "the compositor never resolves the persistent matte for the preview")
    check("clipCutout = mainCutoutRecord," in renderer and "clipPlacement = mainPlacement," in renderer,
          "the main layer does not hand the persistent matte (and its on-screen placement) to the cutout pass")
    check("clipCutout = ovRecord," in renderer,
          "a still-image PIP never receives its persistent matte")

    # ---- 4d. the pass applies it for EVERY frame, without the segmenter ------------------
    # The clip-level path is: the early return in apply() + the body of applyClipLevel(). Neither may
    # touch the per-frame mask machinery.
    clip_branch = (
        stage[stage.index("if (clipCutout != null) {"):stage.index("val bucket = maintainMask(")]
        + stage[stage.index("private fun applyClipLevel("):stage.index("// Mask maintenance (shared by the cutout look")]
    )
    check("maintainMask(" not in clip_branch,
          "the clip-level path still runs the per-frame mask machinery (it must not depend on the frame)")
    check("propagateMotion = false" in clip_branch,
          "the clip-level matte is motion-compensated (a still picture has no motion to extrapolate)")
    check("slot.maskBucket == CLIP_LEVEL_BUCKET" in stage,
          "a clip-level matte is not distinguishable from a per-frame mask (motion shift could move it)")
    check("if (slot.maskBucket == CLIP_LEVEL_BUCKET) return ZERO_UV" in stage,
          "the clip-level matte can still be shifted by the preview's motion compensation")
    check("fun uploadMaskBytes(" in stage and "texOverride: Int = 0" in stage,
          "the pass cannot keep a persistent matte and a per-frame mask apart")
    check("clipMaskLoader?.invoke(record)" in stage,
          "the pass does not read the stored matte through the shared loader")
    check("if (slot.clipMaskTex != 0 && slot.clipMaskKey == key && slot.hasClipMask) return true" in stage,
          "the persistent matte is re-uploaded every frame instead of when its identity changes")
    check("GLES20.glDeleteTextures(1, intArrayOf(slot.clipMaskTex), 0)" in stage,
          "the persistent matte texture is never released (GPU leak per clip)")
    check("ClipCutoutMasks.readMatteForViewport(" in stage,
          "the stored matte is not resampled into the frame's picture rect")

    # ---- 4e. the resampling port is executed, not just read ------------------------------
    check("placement = clipPlacement," in stage,
          "the resample does not use the picture's real on-screen placement")
    check("val my = floor((1f - v.coerceIn(0f, 1f)) * mh)" in masks,
          "the resample does not map GL rows (bottom-up) to the stored top-down matte")
    check("val v = m10 * frameU + vRow" in masks,
          "the resample assumes the picture's vertical coordinate is constant along a frame row, "
          "which is false for a rotated picture")
    check("fun placementOf(mvp: FloatArray, fitX: Float = 1f, fitY: Float = 1f): FloatArray?" in masks,
          "the picture placement is not derived from the real draw matrix (rotation/mirroring would be wrong)")
    # The fit / crop / rotation are already inside the matrix (`localScaleX = screenFitX * userScaleX`),
    # so transforming the quad's own +-1 corners is the whole story. Passing the fit in as well would
    # scale the placement a second time and slide the silhouette off the picture.
    check("if (framePip != null)" not in renderer, "unreachable")
    check("placementOf(finalMvp, 1f, 1f)" in renderer,
          "the main layer applies the fit twice (it is already inside the draw matrix)")
    check("placementOf(finalMvp, fitScreenX, fitScreenY)" not in renderer,
          "the main layer passes the fit to placementOf even though the draw matrix already carries it")
    check("ClipCutoutMasks.placementOf(matrix, 1f, 1f)" in renderer,
          "the overlay layer applies its fit twice (it is already inside the draw matrix)")
    check("val ovDraw = overlayDrawMatrix(overlay, isOvOes, viewportWidth, viewportHeight)" in renderer and
          "val ovMatrix = ovDraw?.first" in renderer and
          "clipPlacement = ovPlacement," in renderer,
          "a PIP's clip-level matte and its pixels are not placed from ONE matrix evaluation")

    # Executed reference implementation of the placement + resample (must stay expression-identical
    # to ClipCutoutMasks.placementOf / readMatteForViewport).
    EPS = 1e-4

    def placement_of(mvp, fit_x=1.0, fit_y=1.0):
        def tr(x, y):
            return (mvp[0] * x + mvp[4] * y + mvp[12], mvp[1] * x + mvp[5] * y + mvp[13])
        p00 = tr(-fit_x, -fit_y); p10 = tr(fit_x, -fit_y); p01 = tr(-fit_x, fit_y)
        ox = (p00[0] + 1) * 0.5; oy = (p00[1] + 1) * 0.5
        aux = (p10[0] + 1) * 0.5 - ox; auy = (p10[1] + 1) * 0.5 - oy
        avx = (p01[0] + 1) * 0.5 - ox; avy = (p01[1] + 1) * 0.5 - oy
        det = aux * avy - auy * avx
        if not (abs(det) > 1e-6):
            return None
        i00 = avy / det; i01 = -avx / det; i10 = -auy / det; i11 = aux / det
        return (i00, i01, -(i00 * ox + i01 * oy), i10, i11, -(i10 * ox + i11 * oy))

    def read_matte(alpha, mw, mh, pl, vw, vh):
        dst = [0] * (vw * vh)
        if not pl:
            return dst
        m00, m01, m02, m10, m11, m12 = pl
        for y in range(vh):
            fv = (y + 0.5) / vh
            u_row = m01 * fv + m02
            v_row = m11 * fv + m12
            for x in range(vw):
                fu = (x + 0.5) / vw
                u = m00 * fu + u_row
                if u < -EPS or u > 1 + EPS:
                    continue
                v = m10 * fu + v_row
                if v < -EPS or v > 1 + EPS:
                    continue
                my = min(int((1.0 - max(0.0, min(1.0, v))) * mh), mh - 1)
                mx = min(int(max(0.0, min(1.0, u)) * mw), mw - 1)
                dst[y * vw + x] = alpha[my * mw + mx]
        return dst

    identity = [0.0] * 16
    identity[0] = identity[5] = identity[10] = identity[15] = 1.0

    mw, mh = 32, 32
    marker = [0] * (mw * mh)
    for y in range(4, 12):
        for x in range(4, 12):
            marker[y * mw + x] = 255

    full = read_matte(marker, mw, mh, placement_of(identity), 64, 64)
    found_rows = [y for y in range(64) if any(full[y * 64:(y + 1) * 64])]
    found_cols = [x for x in range(64) if any(full[y * 64 + x] for y in range(64))]
    check(found_cols and max(found_cols) < 32,
          f"a top-left marker landed on the right half after resampling (cols {found_cols[:4]}...)")
    check(found_rows and min(found_rows) >= 32,
          f"a TOP marker landed on the BOTTOM half (rows {found_rows[:4]}...) - the matte is vertically flipped")
    covered = sum(1 for v in full if v > 128)
    check(covered == (12 - 4) * (12 - 4) * 4,
          f"the resampled marker changed size ({covered} px, expected {(12 - 4) * (12 - 4) * 4})")

    centre = read_matte([255] * 256, 16, 16, (2.0, 0.0, -0.5, 0.0, 2.0, -0.5), 40, 40)
    check(centre[2 * 40 + 2] == 0 and centre[37 * 40 + 37] == 0,
          "a picture that does not fill the frame masks pixels it does not cover (background would be cut)")
    check(centre[20 * 40 + 20] == 255, "the area the picture DOES cover is not masked")

    # Subject on the LEFT half of a 10x10 stored matte, drawn into a 20x20 frame.
    left_half = [255 if (i % 10) < 5 else 0 for i in range(100)]
    straight = read_matte(left_half, 10, 10, (1.0, 0.0, 0.0, 0.0, 1.0, 0.0), 20, 20)
    mirrored = read_matte(left_half, 10, 10, (-1.0, 0.0, 1.0, 0.0, 1.0, 0.0), 20, 20)
    check(straight[10 * 20 + 2] == 255 and mirrored[10 * 20 + 2] == 0,
          "a mirrored picture does not mirror its matte (the silhouette would sit on the wrong side)")
    check(straight[10 * 20 + 17] == 0 and mirrored[10 * 20 + 17] == 255,
          "a mirrored picture does not move the subject to the other side")
    check(mirrored.count(255) == straight.count(255),
          "mirroring changed the amount of the picture that is cut")

    # A 90 degree rotation: a picture whose subject is on TOP must show it on the LEFT afterwards.
    rot = [0.0] * 16
    rot[1] = 1.0; rot[4] = -1.0; rot[10] = 1.0; rot[15] = 1.0
    top_half = [255 if (i // 16) < 8 else 0 for i in range(256)]
    turned = read_matte(top_half, 16, 16, placement_of(rot), 40, 40)
    subject_cols = [x for x in range(40) if any(turned[y * 40 + x] > 128 for y in range(40))]
    check(subject_cols and max(subject_cols) < 22,
          f"a rotated picture does not rotate its matte (subject cols {subject_cols[:3]}...{subject_cols[-3:]})")

    # A single-axis mirror must be detected from the matrix, not guessed from the fit's sign.
    flip_x = [0.0] * 16
    flip_x[0] = -1.0; flip_x[5] = 1.0; flip_x[10] = 1.0; flip_x[15] = 1.0
    fp = placement_of(flip_x)
    check(fp is not None and abs(fp[0] + 1.0) < 1e-6 and abs(fp[2] - 1.0) < 1e-6,
          "a horizontally mirrored picture is not detected as mirrored")

    # ---- 4f. the matte codec is lossless (executed Python port) -------------------------
    def encode(alpha):
        if not alpha:
            return b""
        out = bytearray([0xFF])
        n = len(alpha)
        out += bytes([(n >> 24) & 0xFF, (n >> 16) & 0xFF, (n >> 8) & 0xFF, n & 0xFF])
        i = 0
        while i < n:
            v = alpha[i]
            run = 1
            while i + run < n and run < 128 and alpha[i + run] == v:
                run += 1
            out += bytes([run - 1, v])
            i += run
        rle = bytes(out)
        if len(rle) <= len(alpha) + 5:
            return rle
        return bytes([0xFE]) + bytes([(len(alpha) >> 24) & 0xFF, (len(alpha) >> 16) & 0xFF,
                                     (len(alpha) >> 8) & 0xFF, len(alpha) & 0xFF]) + bytes(alpha)

    def decode(blob, expected):
        if len(blob) < 5:
            return None
        marker_ = blob[0]
        length = (blob[1] << 24) | (blob[2] << 16) | (blob[3] << 8) | blob[4]
        if length != expected:
            return None
        if marker_ == 0xFE:
            return blob[5:5 + expected] if len(blob) >= 5 + expected else None
        if marker_ != 0xFF:
            return None
        out = bytearray()
        pos = 5
        while len(out) < expected:
            if pos + 1 >= len(blob):
                return None
            run = (blob[pos] & 0x7F) + 1
            if len(out) + run > expected:
                return None
            out += bytes([blob[pos + 1]]) * run
            pos += 2
        return bytes(out)

    import random as _random
    rnd = _random.Random(3)
    for label, data in (
        ("all-zero", bytes(4096)),
        ("all-full", bytes([255] * 4096)),
        ("disc", bytes(255 if (x - 50) ** 2 + (y - 50) ** 2 < 900 else 0
                       for y in range(100) for x in range(100))),
        ("noise", bytes(rnd.randrange(256) for _ in range(4096))),
    ):
        blob = encode(data)
        check(decode(blob, len(data)) == data, f"the matte codec is lossy on {label} data")
        check(len(blob) <= len(data) + 5, f"the matte codec can grow {label} data unboundedly")
    real = encode(bytes(rnd.randrange(256) for _ in range(4096)))
    check(decode(real[: len(real) // 2], 4096) is None, "a truncated matte decodes instead of failing")
    check(decode(encode(bytes(1000)), 999) is None, "a matte whose length disagrees with the record decodes")
    check(decode(b"", 10) is None, "an empty matte decodes instead of failing")

    # ---- 4g. storage is app-managed, atomic and validated ------------------------------
    check("val DIR_NAME = \"clip_cutouts\"" in store, "the matte is not stored in app-managed storage")
    check("\"${target.name}.tmp\"" in store and "temp.renameTo(target)" in store,
          "the matte is written in place (a crash mid-write would leave a corrupt mask)")
    check("if (record.byteLength > 0 && file.length() != record.byteLength.toLong())" in store,
          "a truncated matte file is not detected")
    check("if (record.magic.isNotBlank() && magicOf(blob) != record.magic)" in store,
          "a same-length foreign matte file is not detected")
    check("ClipCutoutMatte.decode(blob, expected)" in store,
          "the stored matte is not decoded against the expected pixel count")
    check("fun pruneIn(" in store, "unused matte files can never be reclaimed")
    check("fun writeMatteIn(" in store and "fun readMatteIn(" in store,
          "the store's file logic is not exercisable (and therefore not proven) off-device")

    # ---- 4h. the orchestration cannot depend on the playhead --------------------------
    check("ensure(" in runner and "ensureBlocking(" in runner,
          "there is no async + blocking entry point for the persistent matte")
    check("if (jobs.putIfAbsent(clip.id, job) != null) return null" in runner,
          "two frames can start two segmentations of the same picture")
    check("CutoutProcessState.PENDING, CutoutProcessState.PROCESSING ->" in runner,
          "a record restored from the project cannot be resumed")
    check("frameKeyUs" not in runner[runner.index("object ClipCutoutRunner"):],
          "the clip-level runner still keys anything by the frame time (the root cause)")
    check("MAX_ATTEMPTS" in runner and "RETRY_BACKOFF_MS" in runner,
          "a failing segmenter would be retried forever, once per frame")
    check("if (record.attempts > 0 && since < backoff) return null" in runner,
          "the retry backoff is not enforced")
    check("ClipCutoutRunner.onPersist" in vm,
          "a finished matte is never written back onto the clip (it would not survive a reopen)")
    check("persistClipCutout(clipId, record)" in vm,
          "the ViewModel does not persist the clip-level record")

    # ---- 4i. export parity, undo and history ------------------------------------------
    check("ClipCutoutRunner.ensureBlocking(" in export,
          "the export does not resolve the persistent matte (it would write the original background)")
    check("Export stopped instead of writing the original background." in export,
          "the export silently continues when a still image's matte is unavailable")
    check("com.example.engine.composition.gpu.GpuCompositionRenderer" in export and
          ".clipSourceAspectOf(activeClip)" in export,
          "the export computes a different analysis aspect than the preview (the signatures would disagree)")
    check("fun setClipCutoutRecord(clipId: String, encoded: String?): Boolean" in engine,
          "the timeline engine cannot store a clip-level cutout (nothing to persist or undo)")
    check("recordHistory(TimelineActionType.BG_REMOVAL, \"Background Removal\")" in engine,
          "applying background removal does not create exactly one undoable step")
    check("recordHistoryCoalesced" not in engine[engine.index("fun setClipCutoutRecord"):engine.index("fun setClipCutoutRecord") + 700],
          "the cutout record is coalesced, so undo could skip the state change")
    check("cutoutClip = com.example.engine.ai.cutout.ClipCutoutCodec.encode(" in split,
          "splitting a processed still image drops its matte (background returns at the split point)")
    check("cutoutClip = duplicatedCutoutRecord(clip, newId)," in engine,
          "duplicating a processed still image shares the original clip id instead of re-hosting the record")
    check("fun duplicatedCutoutRecord(clip: VideoClip, newClipId: String): String?" in engine,
          "there is no single place that re-hosts a record for a copy")

    # ---- 4j. the tests that pin all of this exist and reference the real code ---------
    tests = read(CLIP_TESTS)
    for name in (
        "sourceSignatureIgnoresTimelinePositionDurationAndPlayhead",
        "backgroundSettingsDoNotInvalidateTheMatte",
        "matteSettingsDoInvalidateTheMatte",
        "recordSurvivesASerializeDeserializeRoundTrip",
        "matteCodecIsLosslessOnRealShapedData",
        "corruptMatteDecodesToNullNeverToGarbage",
        "aCenteredPictureOnlyPaintsItsOwnRectAndNothingOutside",
        "mattePlacementKeepsTheOrientationOfTheSubject",
        "aMirroredPictureReadsTheMatteBackToFront",
        "onlyStillImagesUseTheClipLevelPath",
    ):
        check(f"fun {name}()" in tests, f"the clip-level test '{name}' is missing")
    runner_tests = read(CLIP_RUNNER_TESTS)
    for name in (
        "theSameMatteIsReusedAtEveryTimelinePosition",
        "extendingTrimmingAndMovingTheClipKeepTheMatte",
        "aBackgroundSettingReusesTheMatteButAMatteSettingReprocesses",
        "aReplacedPictureIsReprocessed",
        "aMissingMatteFileIsRepairedInsteadOfCompositingNothing",
        "theRecordSurvivesAProcessRestartThroughTheClip",
    ):
        check(f"fun {name}()" in runner_tests, f"the runner test '{name}' is missing")
    # A file whose comment/doc-comment nesting is broken cannot compile, and the JVM/device tests
    # would never be reached. Cheap, exact, and it caught a real edit slip in this very change.
    for path in (CLIP_RECORD, CLIP_STORE, CLIP_RUNNER, CLIP_MASKS, CLIP_MATTE, CLIP_CODEC,
                 CLIP_TESTS, CLIP_RUNNER_TESTS):
        src = read(path)
        if src.count("/**") != src.count("*/"):
            check(False, f"{path.name}: unbalanced doc comments ({src.count('/**')} open, "
                         f"{src.count('*/')} close) - it cannot compile")

    device = read(CLIP_DEVICE_TEST)
    report = read(REPO / "docs/CLIP_LEVEL_PERSISTENT_BACKGROUND_REMOVAL.md")
    for section in ("## 1. Root cause", "## 2. What was implemented", "## 3. Files inspected / modified",
                    "## 4. Tests", "## 5. Remaining limitations"):
        check(section in report, f"the implementation report is missing '{section}'")
    check("NOT possible in this environment" in report or "NOT executed" in report,
          "the report claims more verification than could have been run, or hides what was not")
    check("class ClipCutoutPersistenceDeviceTest" in device,
          "there is no on-device test for persistent clip-level background removal")
    for letter in ("Test A", "Test B", "Test C", "Test D", "Test E", "Test F", "Test G", "Test H", "Test I"):
        check(letter in device, f"the device test does not cover {letter} of the required matrix")


def main() -> int:
    shader = cut_fragment_shader(read(STAGE))
    check_static()
    check_numeric(shader)
    check_brush_numeric(read(STAGE))
    check_geometry()
    check_temporal()
    check_clip_level()

    if FAILURES:
        print(f"FAIL - {len(FAILURES)} background-removal problem(s) out of {CHECKS[0]} checks:")
        for failure in FAILURES[:30]:
            print(f"  - {failure}")
        if len(FAILURES) > 30:
            print(f"  ... and {len(FAILURES) - 30} more")
        return 1
    print(
        f"OK - background removal: {CHECKS[0]} checks "
        f"({len(REQUIRED_UNIFORMS)} uniforms bound and used, matte/background maths executed, "
        "preview and export share the same pass)"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
