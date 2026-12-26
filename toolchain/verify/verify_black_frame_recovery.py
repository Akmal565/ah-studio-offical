#!/usr/bin/env python3
"""Black-frame export recovery guard.

The files this checks (`GpuCompositionRenderer`, `AsyncFramePipelineEngine`, the native
`NextGenGpuCompositionEngine`) need Gradle + the Android SDK + the NDK to compile. Where that
toolchain is unavailable this script still *executes* a check on them: it parses the checked-in
sources and asserts the contract that was broken, so a future edit that reintroduces it fails here.

The bug: an export could finish with every frame black while the file looked perfect - right
duration, right size, key frames, EOS, muxer finalised - and only the post-export validator noticed.
Two silent paths produced it:

  A. The native C++ compositor allocated its ping-pong targets without checking that the framebuffers
     were complete. On a driver that refused the textures (out of memory at 1088x1920), every draw
     into them was dropped and `endOffscreen()` handed back a texture that was never written - i.e.
     zeros. `ensureTargets` logged "FBO incomplete" and continued.
  B. Kotlin treated any texture id > 0 as a composed picture, so that empty texture was blitted to
     the encoder. When the native path returned 0 it silently fell back to `fboA`, which had only
     been cleared - black again (export-pipeline-audit R-2).

Contract now enforced:
  1. the native targets are validated and refused (`ensureTargets` returns false, `beginOffscreen`
     reports it, `endOffscreen` returns 0, `renderFrame` does not draw into a dead target);
  2. the JNI + Kotlin boundary carries that failure (`nativeBeginOffscreen` returns jboolean);
  3. the Kotlin compositor re-draws with its own path instead of blitting a cleared buffer, and
     reports what it drew (`RenderReport`);
  4. the export consumes that report, abandons an all-black attempt early, verifies the decoded
     frames of the muxed file, and retries once with the fallback compositor.

Run: python3 toolchain/verify/verify_black_frame_recovery.py
"""

from __future__ import annotations

import os
import re
import sys

REPO = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
MAIN = os.path.join(REPO, "app", "src", "main")

NATIVE_ENGINE = os.path.join(MAIN, "cpp/render/NextGenGpuCompositionEngine.cpp")
NATIVE_HEADER = os.path.join(MAIN, "cpp/render/NextGenGpuCompositionEngine.h")
NATIVE_BRIDGE = os.path.join(MAIN, "cpp/native_bridge.cpp")
BRIDGE_KT = os.path.join(MAIN, "java/com/example/engine/composition/gpu/NativeRenderBridge.kt")
TRANSITION = os.path.join(MAIN, "java/com/example/engine/composition/gpu/ShaderTransitionCompositor.kt")
RENDERER = os.path.join(MAIN, "java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt")
GPU = os.path.join(MAIN, "java/com/example/engine/composition/gpu")
ENGINE = os.path.join(MAIN, "java/com/example/engine/playback/VideoPlaybackEngine.kt")
GRAPH = os.path.join(MAIN, "java/com/example/engine/composition/CompositionRenderGraph.kt")
EXPORT = os.path.join(MAIN, "java/com/example/engine/export/AsyncFramePipelineEngine.kt")
GUARD = os.path.join(MAIN, "java/com/example/engine/export/ExportBlackFrameGuard.kt")
VALIDATOR = os.path.join(MAIN, "java/com/example/engine/export/ProfessionalExportEngine.kt")
BODY_FX_STAGE = os.path.join(MAIN, "java/com/example/engine/composition/gpu/BodyMaskFxStage.kt")
COMPOSITOR = os.path.join(MAIN, "java/com/example/engine/preview/PreviewCompositor.kt")
GUARD_TEST = os.path.join(REPO, "app", "src", "test", "java", "com/example/engine/export/ExportBlackFrameGuardTest.kt")
GPU_TEST = os.path.join(REPO, "app", "src", "androidTest", "java",
                        "com/example/engine/effects/ColorPipelineGpuInstrumentedTest.kt")
LOGIC_TESTS = os.path.join(REPO, "toolchain", "verify", "run_logic_tests.sh")

RESULTS: list[tuple[bool, str]] = []


def read(path: str) -> str:
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def check(condition: bool, label: str) -> None:
    RESULTS.append((bool(condition), label))


def slice_between(text: str, start: str, end: str) -> str:
    """The text from the first `start` to the first `end` after it ('' when either is missing)."""
    begin = text.find(start)
    if begin < 0:
        return ""
    stop = text.find(end, begin + len(start))
    return text[begin:stop if stop >= 0 else len(text)]


def main() -> int:
    native = read(NATIVE_ENGINE)
    header = read(NATIVE_HEADER)
    bridge = read(NATIVE_BRIDGE)
    bridge_kt = read(BRIDGE_KT)
    renderer = read(RENDERER)
    graph = read(GRAPH)
    export = read(EXPORT)
    guard = read(GUARD)
    validator = read(VALIDATOR)

    print("-- native compositor refuses unusable targets --")
    check("bool NextGenGpuCompositionEngine::ensureTargets" in native, "ensureTargets reports success/failure")
    check("bool ensureTargets(int width, int height);" in header, "header declares bool ensureTargets")
    ensure = slice_between(native, "bool NextGenGpuCompositionEngine::ensureTargets", "void NextGenGpuCompositionEngine::destroyTargets")
    check("targetsValid_ = true" in ensure, "ensureTargets marks the targets valid only after every check")
    check("glCheckFramebufferStatus(GL_FRAMEBUFFER)" in ensure, "ensureTargets checks framebuffer completeness")
    check("glGetError()" in ensure, "ensureTargets checks the texture allocation error")
    check("destroyTargets();\n            return false;" in ensure, "a refused target is released, not kept")
    check(
        not re.search(r"__android_log_print\([^)]*FBO %d incomplete", ensure),
        "no 'log incomplete FBO and continue' path remains",
    )
    check("targetsValid_ = false;" in slice_between(native, "void NextGenGpuCompositionEngine::destroyTargets", "void NextGenGpuCompositionEngine::destroyPrograms"),
          "destroyTargets clears the validity flag")
    begin = slice_between(native, "bool NextGenGpuCompositionEngine::beginOffscreen", "GLuint NextGenGpuCompositionEngine::endOffscreen")
    check("if (!ensureTargets(width_, height_)) return false;" in begin, "beginOffscreen fails when the target cannot be prepared")
    end = slice_between(native, "GLuint NextGenGpuCompositionEngine::endOffscreen", "void NextGenGpuCompositionEngine::onContextLost")
    check("if (!targetsValid_) return 0;" in end, "endOffscreen never returns a target nothing was drawn into")
    frame = slice_between(native, "void NextGenGpuCompositionEngine::renderFrame", "void NextGenGpuCompositionEngine::applyEffectPass")
    check("offscreenActive_ && !targetsValid_" in frame, "renderFrame does not draw into a dead offscreen target")
    check("targetsValid_ = false;" in slice_between(native, "void NextGenGpuCompositionEngine::onContextLost", "void NextGenGpuCompositionEngine::release"),
          "onContextLost clears the validity flag")

    print("-- the failure crosses JNI and reaches Kotlin --")
    check(
        re.search(r"JNIEXPORT jboolean JNICALL\s*\nJava_[A-Za-z0-9_]*nativeBeginOffscreen", bridge) is not None,
        "nativeBeginOffscreen returns jboolean",
    )
    check("fun beginOffscreen(handle: Long): Boolean" in bridge_kt, "NativeRenderBridge.beginOffscreen returns Boolean")
    check("private external fun nativeBeginOffscreen(handle: Long): Boolean" in bridge_kt, "external declaration matches the JNI signature")

    print("-- the Kotlin compositor never presents a cleared buffer as a frame --")
    compose = slice_between(renderer, "fun composeOnce(): Pair<Int, String?>", "var (currentInputTex, composeFailure)")
    check("if (NativeRenderBridge.beginOffscreen(nativeHandle))" in compose, "the native path is only used when its target bound")
    check("if (nativeTexture > 0)" in compose, "a native texture is only accepted when it is real")
    check('else "the native compositor returned no texture"' in compose, "an empty native texture is reported as a failure")
    check('to "the native offscreen target could not be prepared"' in compose, "a refused native target is reported as a failure")
    kotlin_branch = compose[compose.find("val drew = renderNativeLayersKotlin"):]
    check("if (drew) fboA.getTextureId() to null" in kotlin_branch, "the Kotlin path reports whether it actually drew")
    retry = slice_between(renderer, "var (currentInputTex, composeFailure)", "if (hasPostProcess")
    check("if (nativeFailure != null && nativeAttempted)" in retry, "a failed native composition is retried")
    check("disableNativeCompositor(nativeFailure)" in retry, "the retry sticks: the native compositor stays off")
    check(retry.count("composeOnce()") >= 1, "the retry composes again with the Kotlin compositor")
    check("private fun renderNativeLayersKotlin" in renderer and "): Boolean {" in slice_between(renderer, "private fun renderNativeLayersKotlin", "GLES20.glUseProgram(program2D)"),
          "renderNativeLayersKotlin reports whether it drew")
    check("data class RenderReport" in renderer, "render reports what it drew")
    check(
        "val drewNothing: Boolean get() = layersDrawn <= 0 || compositedTexture <= 0 ||" in renderer
        and "mainTextureFailed || blitFailed" in renderer,
        "an empty/failed frame is detectable by the caller")
    check("): RenderReport {" in slice_between(renderer, "  fun render(", "if (viewportWidth <= 0"), "render returns the report")
    check("var nativeCompositorEnabled: Boolean = true" in renderer, "the compositor can be switched off per render surface")
    check("var shaderTransitionsEnabled: Boolean = true" in renderer, "the ES3 transition engine can be switched off per render surface")
    check("if (!shaderTransitionsEnabled || !shaderTransitions.isAvailable()) return 0" in renderer,
          "a disabled transition engine falls back to the legacy single-texture path")
    transitions = read(TRANSITION)
    check("val glError = GLES20.glGetError()" in transitions and "using legacy path" in transitions,
          "a transition pass that left a GL error is reported as a failure, not success")
    check("): GpuCompositionRenderer.RenderReport = renderer.render(" in graph, "the shared render graph forwards the report")

    print("-- the export acts on it instead of muxing black frames --")
    check("val composed = CompositionRenderGraph.present(" in export, "the render loop keeps the composition report")
    check("if (composed.drewNothing) emptyFrames++ else composedFrames++" in export, "frames with no picture are counted")
    check("frameIndex in probeFrames && !composed.drewNothing" in export, "only frames that drew something are probed")
    check("ExportBlackFrameGuard.shouldAbortAttempt(" in export, "an all-black attempt is abandoned while rendering")
    check("failure = ExportFailure.ALL_FRAMES_BLACK" in export, "the black failure is tagged for the retry ladder")
    check("if (composedFrames == 0L && emptyFrames > 0L && hiddenStackCanvas == null)" in export, "an unintentionally empty export is refused")
    check("ExportValidator.checkDecodedFrames(outputFile, hiddenStackCanvas)" in export, "the muxed file's decoded frames are verified")
    check("ExportBlackFrameGuard.mayRetryBlackOutput(blackOutputAttempts)" in export, "a black output is retried a bounded number of times")
    check("ExportBlackFrameGuard.useNativeCompositor(lastFailureKind)" in export,
          "the retry switches compositor, driven by the failure KIND (EX-03)")
    check("rend.nativeCompositorEnabled = useNativeCompositor" in export, "the retry's renderer really uses the fallback compositor")
    check("fun checkDecodedFrames(file: File, hiddenStackCanvas: Long? = null): FrameCheckResult" in validator, "the validator exposes a frames-only check")
    check("if (black == stats.size && !ExportContentRules.expectedBlackCanvas(hiddenStackCanvas)) ExportFailure.ALL_FRAMES_BLACK else null" in validator, "the frames-only check reports all-black output")

    print("-- the GPU case samples the fade where a correct fade is not black --")
    gpu_test = read(GPU_TEST)
    check("renderFade(0.25f)" in gpu_test and "renderFade(0.75f)" in gpu_test,
          "the never-blank assertion samples 25% and 75%, not the black midpoint")
    check("renderFade(0.5f)" in gpu_test and "behaves like a dissolve again" in gpu_test,
          "the 50% dip through black is pinned as intended behaviour")
    check("did not render at progress" in gpu_test, "a failed pass is asserted, not just logged")
    check('"transition@%s output vs clip A' in gpu_test,
          "the sample-point label is passed as a format argument, not into the format string")
    receivers = re.findall(r'"((?:[^"\\\n]|\\.)*)"\s*\.format\(', gpu_test)
    bad = [r for r in receivers if "$label" in r or "$progress" in r]
    check(not bad, f"no format string interpolates a percent-bearing label {bad}")
    trans = read(TRANSITION)
    check("while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {}" in trans,
          "pending GL errors are drained before the pass so the check is attributable to it")

    print("-- the policy itself is pure Kotlin and executable on a plain JVM --")
    check("import android" not in guard and "import androidx" not in guard, "ExportBlackFrameGuard has no android/androidx import")
    check("fun shouldAbortAttempt(" in guard and "fun probeFrames(" in guard and "fun mayRetryBlackOutput(" in guard, "the policy functions exist")
    check("ExportBlackFrameGuard.kt" in read(LOGIC_TESTS) and "ExportBlackFrameGuardTest.kt" in read(LOGIC_TESTS),
          "run_logic_tests.sh compiles the guard and its test")
    check(os.path.exists(GUARD_TEST), "the guard has a unit test")
    guard_test = read(GUARD_TEST)
    for name in ("probes cover the first frames", "abandoned only when every readable probe is black",
                 "dark intro or fade-in does not abort", "unavailable readbacks never count as black",
                 "retried once", "only a black-output verdict switches to the fallback compositor"):
        check(name in guard_test, f"test covers: {name}")

    print("-- the live preview's effect pass never swaps a black output for the composed frame --")
    # The reported bug: applying an Effects-tool effect switched the preview to the GPU compositor,
    # whose post-process pass cleared its output FBO and adopted it even when the effect draw
    # failed (shader program unavailable / GL error at draw time). The composed picture was
    # replaced by black while the frame still counted as presented, so every watchdog stayed
    # silent and the preview stayed black until the effect was set back to None.
    fx = slice_between(renderer, "var effectPassFailure: String?", "// 8. Final Blit Pass")
    check("if (currentOutputFbo.getTextureId() == currentInputTex)" in fx,
          "an effect pass never draws into the texture it reads (GL feedback loop guard)")
    check("val drewEffect = applyEffect(" in fx, "the effect pass captures whether the draw succeeded")
    check("): Boolean {" in slice_between(renderer, "private fun applyEffect(", "val errorsBefore"),
          "applyEffect reports whether it actually drew")
    check("return frameGlErrors.size == errorsBefore" in renderer,
          "a draw that raised GL errors is reported as failed, not successful")
    check("if (drewEffect) {" in fx and "currentInputTex = currentOutputFbo.getTextureId()" in fx,
          "a successful pass's output becomes the chain input")
    check("if (effectPassFailure == null) effectPassFailure = detail" in fx,
          "a failed pass is recorded for the RenderReport instead of silently blackening the frame")
    check("val effectPassFailure: String? = null" in renderer,
          "the RenderReport carries the effect-pass failure")
    check('append(" effectPassFailure={")' in renderer,
          "describe() surfaces the effect-pass failure to the export validator / diagnostics")
    check("effectPassFailure = effectPassFailure" in slice_between(renderer, "return RenderReport(", "// 8. Final Blit Pass") or
          "effectPassFailure = effectPassFailure" in renderer,
          "render() forwards the effect-pass failure in its report")
    # The compositor must not present frames on a renderer with missing programs: presenting
    # identity frames would keep the compositor "alive" and hide the failure from every watchdog.
    compositor = read(COMPOSITOR)
    check("if (!rend.glProgramsReady)" in compositor,
          "the preview compositor refuses to present on a renderer with missing shader programs")
    check("check(renderer.glProgramsReady)" in read(
        os.path.join(MAIN, "java/com/example/engine/effects/thumbnails/EffectThumbnailPipeline.kt")),
        "the thumbnail pipeline still enforces the same readiness contract")

    print("-- BodyMaskFxStage never adopts its cleared output as the frame (Body Effects black preview) --")
    # The reported bug: selecting any Body Effects preset turned the playback preview BLACK and
    # selecting None did not restore it. The mask-FX pass cleared its own output FBO to
    # transparent black, drew the effect quad, and returned that FBO's texture UNCONDITIONALLY —
    # GL errors do not throw, so a draw that failed at driver level left the CLEARED BLACK
    # texture in place, adopted it as the frame's main texture, and the 3-strike latch (which
    # only counted THROWN exceptions) never fired. The stage now drains stale errors before the
    # pass, gates the output adoption on a clean post-draw glGetError, keeps the ORIGINAL frame
    # on any failure, and counts silent GL errors toward the latch like the renderer's
    # applyEffect contract does.
    #
    # That stage gate was necessary but NOT sufficient: the same silent-black class lived in the
    # other full-frame adoptions that a body-effect tap runs for the first time (the GPU
    # compositor activates on the first draft): the main OES→2D conversion, the native/Kotlin
    # composition adoption, and the final blit into the cleared framebuffer 0 — and the preview
    # compositor presented every report that carried a texture id, counting black frames toward
    # renderedFrames so every watchdog stayed silent. The checks below pin each layer.
    body_fx = read(BODY_FX_STAGE)
    pass_body = slice_between(body_fx, "return try {", "private fun ensureGl()")
    check("drainPendingGlErrors()" in pass_body,
          "pending GL errors are drained before the pass so the post-draw check is attributable to it")
    check("val drawError = GLES20.glGetError()" in pass_body,
          "the pass verifies the draw with an explicit GL error read (silent errors are the failure signal)")
    check("return srcTex" in pass_body,
          "a failed pass returns the ORIGINAL video frame, never the cleared output texture")
    check("latch.onFailure()" in pass_body and "latch.onSuccess()" in pass_body,
          "both the silent-GL-error path and the thrown-exception path count toward the same latch")
    check("out.getTextureId()" in pass_body,
          "the output texture is adopted only on the verified-clean path")
    check("THE BLACK-FRAME GATE" in body_fx,
          "the adoption gate is documented in the stage source")
    # The pure decision helpers are the JVM-testable half of the contract.
    check("fun reArmNeeded(previousMode:" in body_fx,
          "the re-arm rule is a pure, testable function")
    check("fun stageInactive(params: Params?," in body_fx,
          "the None/pass-through gate is a pure, testable function")
    check("internal class StrikeLatch" in body_fx,
          "the 3-strike latch is a pure, testable state machine")
    latch_body = slice_between(body_fx, "internal class StrikeLatch", "internal companion object")
    check("fun onSelectionChanged()" in latch_body and "fun onContextRestored()" in latch_body,
          "a new selection and a context restore both re-arm the latch")
    check("strikes >= maxStrikes" in latch_body,
          "the latch disables after 3 consecutive strikes (bounded, not instant)")

    print("-- every full-frame adoption is gated (Body Effects black preview, final layers) --")
    # Layer 1: the main OES→2D conversion. It clears fboMain2D, draws the video into it and used to
    # return that texture unconditionally — a failed draw handed the CLEARED BLACK frame to the
    # entire downstream chain (grade → face → body → mask FX → retouch → cutout), and the composited
    # result counted as presented. It now drains pending errors, checks the draw and returns 0.
    main_pass = slice_between(renderer, "private fun processMainVideoTo2D", "private fun resolveClipCutout")
    check("drainGlErrors()" in main_pass,
          "the main OES→2D pass drains pending errors so its failure check is attributable")
    check("var drawFailed: Boolean" in main_pass and "drawFailed = checkDrawErrors(" in main_pass,
          "the main pass captures whether its draw raised GL errors")
    check("return if (drawFailed) 0 else targetFbo.getTextureId()" in main_pass,
          "a failed main pass returns 0, never the cleared output texture")
    check("mainPassFailed = shaderTransitionTexId == 0 && mainTextureId > 0 && main2dTexRaw <= 0" in renderer,
          "render() converts a failed main conversion into an explicit report flag")
    check("mainTextureFailed = mainPassFailed" in renderer,
          "the report carries the main-pass failure")
    # Layer 2: the native composition. endOffscreen() hands back the cleared target whenever the
    # native draws were silently dropped, so the adoption needs the same gate.
    compose = slice_between(renderer, "fun composeOnce(): Pair<Int, String?>", "var (currentInputTex, composeFailure)")
    check("drainGlErrors()" in compose and 'checkDrawErrors("nativeCompositor"' in compose,
          "the native composition draw is verified with an attributable GL error check")
    check("if (nativeTexture > 0 && nativeDrewClean)" in compose,
          "a native texture is adopted only when the native draws were clean")
    check('"the native compositor raised GL errors while drawing"' in compose,
          "a failed native draw is reported as a composition failure (Kotlin retry follows)")
    # Layer 3: the Kotlin composition batch. "Had layers" is not "drew clean".
    kotlin_tail = slice_between(renderer, "val drewClean = frameGlErrors.size == errorsBefore", "private fun effectClipsFor")
    check("val errorsBefore = frameGlErrors.size" in slice_between(renderer, "private fun renderNativeLayersKotlin", "GLES20.glUseProgram(program2D)") or
          "val errorsBefore = frameGlErrors.size" in renderer,
          "the Kotlin compositor batch records its clean-error baseline")
    check("return sortedLayers.isNotEmpty() && drewClean" in kotlin_tail,
          "a Kotlin compositor batch whose draws failed reports no picture")
    # Layer 4: the final blit. FB0 is cleared opaque black right before it, so a skipped/failed
    # blit used to present the clear colour as the frame.
    blit = slice_between(renderer, "private fun blitToSurface(", "private fun applyEffect(")
    check("private fun blitToSurface(textureId: Int, flipY: Boolean, flipX: Boolean = false): Boolean {" in blit,
          "blitToSurface reports whether the destination actually received the picture")
    check("if (programBlit == 0 || textureId <= 0) return false" in blit,
          "a skipped blit (missing program / dead texture) is a failure, not a success")
    check("val blitFailed = !blitToSurface(" in renderer,
          "render() converts a failed final blit into an explicit report flag")
    check("blitFailed = blitFailed" in renderer,
          "the report carries the blit failure")
    # Layer 5: the preview compositor must not present a frame the report says has no picture.
    compositor = read(COMPOSITOR)
    check("val noVisualLayers = evaluated.visualIds().isEmpty()" in compositor,
          "the preview compositor computes the canvas-only (gap) frame case")
    check("val draftForcingCompositor =" in compositor,
          "the preview compositor knows when a tap-preview draft keeps the compositor mounted")
    check("if (report.drewNothing || (noVisualLayers && draftForcingCompositor)) {" in compositor,
          "the presentation gate refuses drewNothing AND canvas-only gap frames under a draft")
    check("Not presenting a frame without picture" in compositor,
          "the refusal is logged with the report's own evidence")
    check("scheduleRetryPulse()" in slice_between(compositor, "THE PRESENTATION GATE", "return true\n  }"),
          "a refused frame schedules the retry pulse instead of stalling the preview")
    check("val mainTextureFailed: Boolean = false" in renderer and "val blitFailed: Boolean = false" in renderer,
          "the new report fields default to false so existing constructors are unchanged")
    check('if (mainTextureFailed) append(" mainTextureFailed=true")' in renderer and
          'if (blitFailed) append(" blitFailed=true")' in renderer,
          "describe() surfaces the new failure flags for diagnostics")
    # Layer 6 (8-agent effects audit): the remaining black classes around the shipped gates.
    check("val mainInputMissing = !mainPassFailed && shaderTransitionTexId == 0 &&" in renderer,
          "a main video clip that contributed NO texture is reported as picture-less")
    check("mainTextureFailed = mainPassFailed || mainInputMissing" in renderer,
          "the report folds main-input-missing into the no-picture verdict")
    check("var onImageTextureEvicted: ((id: String) -> Unit)? = null" in renderer,
          "image-texture eviction notifies the consumer holding the dead texture id")
    check("TOUCH every image texture this frame actually binds" in renderer and
          "entry.lastFrameUsed = currentFrameCounter" in renderer,
          "every image texture the frame binds is touched so the sweep cannot delete an in-use one")
    check("onImageTextureEvicted?.invoke(id)" in renderer,
          "the sweep invokes the eviction callback")
    check("it.onImageTextureEvicted = { id ->" in compositor,
          "the preview compositor drops its cache entry when the renderer evicts an image")
    check("rend.onImageTextureEvicted = { uri -> imageTextures.remove(uri) }" in export,
          "the export engine drops its cache entry when the renderer evicts an image")
    check("@Volatile var lastLatchFailed: Boolean = false" in read(GPU + "/HardwareVideoTextureSource.kt"),
          "updateTexImage failures are recorded instead of swallowed")
    check("if (source.lastLatchFailed)" in compositor,
          "a failed SurfaceTexture latch routes the frame into the decode-failure ladder")
    for stage_file, stage in (
        ("FaceWarpStage.kt", "Face warp draw raised GL error"),
        ("BodyWarpStage.kt", "Body warp draw raised GL error"),
        ("FaceBeautyStage.kt", "Face beauty draw raised GL error"),
        ("ArOverlayStage.kt", "AR overlay draw raised GL error"),
        ("RetouchStage.kt", "Retouch warp draw raised GL error"),
        ("SubjectCutoutStage.kt", "Background-removal $site draw raised GL error"),
    ):
        check(stage in read(GPU + "/" + stage_file),
              f"{stage_file} gates its own draw so a failed pass returns the original frame")
    check("delay(if (compositorFailedTransient) COMPOSITOR_TRANSIENT_RETRY_MS else COMPOSITOR_RETRY_MS)" in read(ENGINE),
          "the compositor self-retry delay is failure-class-aware (transient = 200ms)")
    check("val savedTimeline = currentTimeline" in read(ENGINE) and
          "engineController.updateTimeline(currentTimeline)" in read(ENGINE),
          "recreatePreviewPlayer restores the wiped timeline instead of pushing an empty one")
    check('schedulePlayerPathPresentationRecovery("playerRecreate:$reason", 0L)' in read(ENGINE),
          "recreatePreviewPlayer arms the presentation-verified player recovery")

    print()
    failures = [label for ok, label in RESULTS if not ok]
    for ok, label in RESULTS:
        print(f"  {'PASS' if ok else 'FAIL'}  {label}")
    print()
    print("=" * 78)
    print(f"RESULT: {len(RESULTS)} checks, {len(failures)} failures")
    print("=" * 78)
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
