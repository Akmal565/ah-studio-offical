# Background Removal — audit and repair

**Date:** 2026-11-23
**Branch:** `arena/253226ad-app` (base `212cff4`)
**Scope:** Background Removal (Remove Background / AI matting) in AH Video Studio — the reported
defect, the segmentation paths, the alpha/GPU pipeline, the preview/export agreement, the
non-destructive model, and the controls.

**Verdict in one line:** the reported "project background turns black" defect was an architectural
omission — the project canvas was never a layer of the rendered frame — and it is fixed at that
level; the segmentation engine itself was already real and is extended with a colour-key path for
plain backgrounds, graphics and type.

---

## 1. Root cause

### 1.1 The defect

Applying **Remove Background** to a still image turned the **whole project background black**. Only
the selected picture's background should have become transparent, revealing whatever the project
already showed (canvas colour, a lower clip, a sticker, text).

### 1.2 Why it happened — two independent failures

**A. The project canvas was not part of the rendered frame.**
`Timeline.canvasBackgroundColor` existed and was drawn by the Compose container *behind* the player's
`TextureView`. The renderer owns that surface completely: it clears its offscreen target and draws
every layer over the full viewport. So the canvas was only ever visible where the renderer happened
not to paint — and it was never composited, never exported, and never available to blend against.

**B. The compositor replaced it with opaque black.**
`composeOnce()` cleared `fboA` to `(0,0,0,1)` unless a chroma key was in `Transparent` mode. The
matte's empty pixels then composited as
`out = src.rgb * 0 + (0,0,0,1) * 1 = opaque black`, and the base layer forced `color.a = 1.0`
(`GpuShaders.kt`, the "video frames arrive with A=0" override), so even a correct matte could not
show anything through it.

Either failure alone produces a black project background. Both were present.

### 1.3 The fix (architectural, not cosmetic)

The canvas is now a **layer of the frame**, built before any clip stage runs:

| Piece | Change |
| --- | --- |
| `ProjectBackground.kt` (new) | `LAYER_ID` / `Z_ORDER` reserved below every clip, `premultipliedRgbaBytes()`, `compositeOver()`, `keyAlpha()`, `isTransparent()` |
| `GpuCompositionRenderer.render()` | `projectBackgroundLayer(canvasBackgroundColor)` is added to `nativeLayers` **first**, as a full-screen premultiplied quad; it is never a parameter of the cutout stage |
| `CompositionRenderGraph.present()` | new `canvasBackgroundColor: Long? = null` (null keeps bare-frame callers such as the effect-thumbnail gallery unchanged) |
| `PreviewCompositor` | passes `tl.canvasBackgroundColor` |
| `AsyncFramePipelineEngine` | passes `timeline.canvasBackgroundColor` — an MP4 cannot carry transparency, so the canvas is composited **before** encoding |
| `VideoCompositionEngine.renderGpuFrame()` | accepts and forwards the canvas colour |
| `GpuShaders.kt` (FS2D) | new `uPreserveAlpha`: the `color.a = 1.0` override is skipped for a texture whose alpha is a real matte |
| `GpuCompositionRenderer` | `bindCommonUniforms(..., preserveAlpha)`; main layer `preserveAlpha = !isOes && clip?.isVideo == false`; base layer `blendMode = PREMULTIPLIED`, `preserveAlpha = mainCutoutTransparent \|\| mainIsStillImage` |
| `composeOnce()` | the transparent clear now also covers `canvasIsTransparent` |

Because the canvas is a layer, it is composited identically by the native C++ compositor and by the
Kotlin fallback (`renderNativeLayersKotlin` sorts by `zOrder`, and `Z_ORDER = Int.MIN_VALUE` puts it
first), in the preview, in the export and in every still capture.

---

## 2. Segmentation: what is real, and what was added

The app already had a complete on-device engine (ML Kit Subject Segmentation + a bundled selfie
model, persistent clip-level still mattes, per-frame video masks, a GPU cut shader, a brush codec and
a panel). It was audited and repaired, **not** replaced. No second model was introduced.

### 2.1 Three methods, one pipeline

`BgRemoveParams.method` (`METHOD_AUTO = 0`, `METHOD_SUBJECT = 1`, `METHOD_COLOUR = 2`), persisted in
`BgRemoveCodec` fields 19–22 with the 19-field legacy decode preserved.

| Method | What finds the foreground | Needs the model? |
| --- | --- | --- |
| **Auto** | the on-device subject segmenter; **falls back to the colour key when no model can run** | usually |
| **Human / object** | the on-device subject segmenter, forced (people, pets, products, furniture, vehicles) | yes |
| **Colour background** | the picture's own pixels against a key colour (white/black/green/blue/solid, graphics, logos, icons, type) | **no** |

### 2.2 The colour-key path (new)

- `CUT_FS` gained `uKeyEnabled`, `uKeyColor`, `uKeyTolerance`, `uKeySoftness`.
- `rawMatte(uv)` is now the single source of foreground confidence: `keyConfidence(srcAt(uv))` when
  the key is enabled, otherwise `maskAt(uv)`. Every downstream refinement — cut point, feather,
  expand/contract, hair recovery, edge decontamination **and the brush** — therefore works on the
  colour-key matte exactly as it does on the model matte.
- `keyDistance()` weights the channels `(0.90, 1.20, 0.75)` and normalises by `1.56`, so off-white
  paper is "close" to a white key while a saturated subject is far, whatever its luminance.
- `keyConfidence()` is a `smoothstep` around the tolerance, widened by softness, with a minimum ramp
  width (`smoothstep(x, x, d)` is undefined in GLSL ES).
- A keyed `backgroundEstimate()` returns **the key colour**, not an average of the neighbourhood.
  That average is what used to leave a pale fringe around dark type on white.
- `SubjectCutoutStage.applyColorKey()` binds a 1×1 **opaque** placeholder as the mask texture, sets
  the slot's mask fields to the frame size and the clip-level bucket, and calls the same `cut()`
  (`propagateMotion = false` — there is no temporal mask to shift). The placeholder is owned by the
  slot (`Slot.keyMaskTex`) and deleted in `releaseSlot`.
- `resolveClipCutout()` / `resolveOverlayClipCutout()` return `NONE` / `null` for a colour key, so
  the renderer never waits for a segmenter that is not needed.
- `ColorKeyDetector` (pure Kotlin, unit-tested) finds the dominant border colour from a 5-bit
  histogram over a 6 % border ring, with a dominance threshold (0.55) and a minimum pixel count, and
  returns `null` rather than guessing on gradients, split borders or transparent borders.
- `KeyColourDetector` decodes a still or the first video frame bounded to a 96 px long side
  (`OPTION_CLOSEST_SYNC`) and hands the pixels to the detector; the ViewModel runs it on
  `Dispatchers.IO` and writes the result back through `setBackgroundRemoval`, so the pick is
  undoable, saved and used identically by preview and export.

### 2.3 Temporal behaviour (stated honestly)

Video clips are segmented **frame by frame**, with the existing preview-only motion compensation
(`MaskMotionEstimator` / `MaskTemporalFilter`, 200–400 ms cadence) that slides and blends the held
mask between analyses. There is **no** optical-flow-stabilised matte and no per-clip temporal
optimisation; the colour key is per-pixel with no temporal smoothing. The panel says "frame-by-frame"
nowhere it should not, and no temporal claim is made in the UI.

---

## 3. Alpha / GPU pipeline

- **One alpha convention per layer.** The cut pass writes **premultiplied** output for the base layer
  (`uPremul = 1`, `rgb = src * a`) and **straight** alpha for an overlay (`uPremul = 0`). The base
  layer blends `GL_ONE, GL_ONE_MINUS_SRC_ALPHA`; overlays blend `SRC_ALPHA, ONE_MINUS_SRC_ALPHA`.
  They are never mixed for the same texture.
- **`uPreserveAlpha`** lets a real matte survive the `color.a = 1.0` override in the 2D layer shader.
  It is requested only for a texture that actually carries alpha: a still image (its letterbox is
  transparent) or a cutout FBO produced this frame. An OES video frame keeps the override.
- **Framebuffers:** `fboA` is cleared to transparent only when something in the frame really is
  transparent — a transparent-mode cutout, a transparent canvas, or a transparent chroma key — and to
  opaque black otherwise (the safe MP4 fallback). The cut pass saves and restores framebuffer,
  viewport, program, all four texture units, VAO, array buffer, blend/depth/scissor state.
- **Textures:** the canvas is a 1×1 `GL_RGBA` texture uploaded once per colour change, with
  `GL_UNPACK_ALIGNMENT` forced to 1 and restored to 4 (a stray value would corrupt the next mask
  upload). The key placeholder follows the same discipline.
- **Never opaque black:** the canvas is never cleared away, and a frame that carries only the canvas
  is still reported as "nothing drawable" for the export's black-frame guard (the canvas layer is
  excluded from that count on purpose).

---

## 4. Preview and export

- Both call `CompositionRenderGraph.present(..., canvasBackgroundColor = ...)`, so the canvas colour
  is identical in the player and in the file.
- **New:** `SubjectCutoutRegistry.hydrateFrom(clips)` is the single rule that turns a timeline into
  the compositor's parameter map. `StudioViewModel` uses it for the preview and
  `AsyncFramePipelineEngine.export()` uses it for the export. Previously only the editor hydrated the
  registry, so an export started without the editor composed with **no cutout at all** and silently
  wrote the original background.
- MP4 export composites the canvas before encoding; there is no expectation of a transparent MP4.
  (VP9-in-WebM remains the only alpha-preserving path and is untouched by this work.)

---

## 5. Non-destructive model and controls

- The source media is never modified: a cutout is a **matte plus parameters**, stored per clip
  (`ClipCutoutStore`), never an overwrite of the picture.
- **Apply** writes `isBackgroundRemoved` + `bgRemove` (one history step). **Reprocess** invalidates the
  stored matte and produces it again (`ClipCutoutRunner.retry`). **Reset**
  (`TimelineEngine.resetClipBackgroundRemoval`) switches removal off, clears `bgRemove` and
  `cutoutClip`, and drops the stored record *and its file* (`ClipCutoutRunner.forget`) in one undo
  step — transform, crop, duration and timeline placement are untouched, and Undo restores the
  cutout exactly.
- Panel controls, all real: **Auto remove background** (one tap, neutral defaults + detected key),
  **Subject type** (Auto / Human-object / Colour background, with a description of each), **Key**
  colour row + **Detect from image** + **Key tolerance** + **Key softness** (colour method only),
  the existing edge-refinement sliders (cut point, feather, expand/contract, hair, decontamination),
  the restore/erase brush with size/hardness/strength and its own undo, the replacement background
  section, and **Reprocess** / **Reset to original**.
- The brush rasterises into the mask texture the cut shader samples, so a stroke changes the real
  matte — for the model path and for the colour-key path alike.

---

## 6. Files

**New**

| File | Purpose |
| --- | --- |
| `app/src/main/java/com/example/engine/composition/ProjectBackground.kt` | canvas layer identity, premultiplied bytes, over-composite, colour-key alpha maths |
| `app/src/main/java/com/example/engine/ai/cutout/ColorKeyDetector.kt` | pure border-histogram key detector |
| `app/src/main/java/com/example/engine/ai/cutout/KeyColourDetector.kt` | Android decode (still / first video frame) feeding the detector |
| `app/src/test/java/com/example/engine/composition/ProjectBackgroundTest.kt` | 18 JVM tests: canvas compositing, premultiplied bytes, `keyAlpha` |
| `app/src/test/java/com/example/engine/ai/cutout/ColorKeyDetectorTest.kt` | 14 JVM tests: detection, refusals, ring geometry |
| `app/src/androidTest/java/com/example/engine/ai/cutout/ProjectCanvasIndependenceDeviceTest.kt` | device tests A–H for the canvas requirement (not executed here) |
| `toolchain/verify/run_cutout_logic_tests.sh` | JVM harness for the cutout/composition logic |
| `toolchain/verify/kotlin_logic/{AndroidContextStub,AndroidLogStub,MasterAudioSettingsStub,SubjectMaskWorkerStub}.kt` | shape-only stubs so pure production files compile without the Android SDK |

**Modified**

`SubjectCutout.kt` (method/key params + codec fields 19–22 + `hydrateFrom`), `ClipCutoutRecord.kt`
(signature includes the new fields), `SubjectCutoutStage.kt` (colour-key uniforms, `rawMatte`,
keyed decontamination, `applyColorKey`, `ensureKeyMaskTexture`, `Slot.keyMaskTex`),
`GpuCompositionRenderer.kt` (canvas layer, `uPreserveAlpha`, base-layer blending, clear policy,
cutout resolvers), `GpuShaders.kt` (`uPreserveAlpha`), `CompositionRenderGraph.kt`,
`PreviewCompositor.kt`, `AsyncFramePipelineEngine.kt`, `VideoCompositionEngine.kt`,
`TimelineEngine.kt` (`resetClipBackgroundRemoval`), `StudioViewModel.kt` (`resetBackgroundRemoval`,
`autoRemoveBackground`, `ensureKeyColour`, `reprocessBackgroundRemoval`, shared hydration),
`AiMattingToolPanel.kt` (auto button, method chips, colour-key controls, reprocess/reset),
`BgRemoveContractTest.kt` (+4 tests), `ClipCutoutPersistenceDeviceTest.kt` (registry hydration),
`LayerOrderRenderParityTest.kt` (passes the canvas colour), `verify_bg_remove_engine.py`
(+78 checks, Python port of the key maths), `JUnitShim.kt` / `TestRunner.kt` (`@Before`/`@After`,
`assertSame`, `assertArrayEquals`).

---

## 7. Tests actually executed

| What | Result |
| --- | --- |
| `toolchain/verify/run_cutout_logic_tests.sh` — 9 JVM test classes (parameter codec, stored-matte codec and placement, mask maths, temporal filter, store, canvas, colour key) | **101 passed, 0 failed, 0 skipped** |
| `toolchain/verify/verify_bg_remove_engine.py` — static render contract + executed Python port of the shader maths | **680 checks, 1 failure** — `ExportScreen` VP9 label, pre-existing and unrelated to background removal |
| `./gradlew`, Robolectric, instrumented tests | **not executed** — this sandbox has no Android SDK, no Gradle distribution and no device |

The JVM harness compiles 102 production + test files with kotlinc 2.4.21 on a JDK 25 and runs them
with a JUnit shim. It covers the parameter codec (23 fields, legacy decode, garbage safety, cache
key), the stored-matte codec and placement maths, the mask decoders, the analysis cadence, the
motion estimator, the frame cache, the matte store (real files: atomic write, digest validation,
prune), the temporal filter, the canvas compositing maths and the colour-key maths.

### 7.1 A defect found in the existing device suite (fixed)

`ClipCutoutPersistenceDeviceTest` drove the renderer directly but never hydrated
`SubjectCutoutRegistry`, so `SubjectCutoutStage.apply()` saw `params == null` and returned the source
texture untouched: the suite could not have applied any cutout. It now calls
`SubjectCutoutRegistry.hydrateFrom(listOf(clip))` — the same rule the editor uses — before each
render. The same gap existed for any export started without the editor and is fixed in the export
engine itself (§4).

---

## 8. Limitations (explicit)

1. **No build or device run in this environment.** No Android SDK, no Gradle, no device: no APK was
   produced, no Robolectric test ran, and the instrumented suites
   (`ProjectCanvasIndependenceDeviceTest`, `ClipCutoutPersistenceDeviceTest`) were **written but not
   executed**. Their assertions are real (`glReadPixels`, decoded MP4 frames), but they are unproven
   until run on hardware.
2. **Android-dependent files were not compile-checked.** The JVM harness compiles the pure-Kotlin
   surface only; `GpuCompositionRenderer.kt`, `SubjectCutoutStage.kt`, `StudioViewModel.kt` and
   `AiMattingToolPanel.kt` were reviewed symbol by symbol (every helper, uniform and call signature
   was grepped against its definition) but not compiled.
3. **Offline capability is not claimed.** ML Kit Subject Segmentation may need the model downloaded;
   the bundled selfie model is a separate path. Nothing here asserts "works with no internet".
4. **Video is frame-by-frame** with motion-compensated mask hold, not a temporally stabilised matte
   (§2.3).
5. **The project canvas is a single colour.** This app has no gradient/image/video *project canvas* —
   those are the chroma-key and background-replacement backgrounds, which are unaffected by the fix.
6. **Pre-existing defects left alone (documented, out of scope):** overlay `MODE_VIDEO` background
   uses a single `BACKGROUND_CLIP_ID`; six overlay blend modes collapse to `MULTIPLY`.
7. **Colour key is global per picture.** It keys every pixel near the key colour, including a subject
   region that happens to match it (a white shirt on a white background). The tolerance/softness
   sliders and the restore brush are the tools for that case; there is no spatial model.
