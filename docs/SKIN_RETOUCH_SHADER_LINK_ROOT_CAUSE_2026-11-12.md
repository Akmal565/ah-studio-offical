# Skin Retouch — Root Cause, Fix and Verification (2026-11-12)

**Symptom reported:** every skin preset (Natural, Smooth, Soft, Fair, Warm, Golden, Rosy,
Bright, Fresh, …) highlights as *selected* in the panel, the intensity slider moves, and the
face in the preview **never changes**. Export behaves the same way.

**Verdict:** the skin shader never compiled. `SKIN_FS` was a GLSL **compile error** on every
GLES driver, so `RetouchRenderEngine.ensurePrograms()` returned `false`, `RetouchStage` latched
itself `disabled`, and every retouch frame was passed through **unchanged** — while the panel,
the presets, the state codec, the timeline, and the CPU verification harness all looked
perfectly healthy.

---

## 1. Exact root cause

`app/src/main/java/com/example/engine/retouch/render/RetouchShaders.kt`

```
void main() {            // line 65
    ...
    outColor = skinLookGrade(outColor, skin);   // line 172  <-- CALL
    ...
}

vec3 skinLookGrade(vec3 c, float skinW) {        // line 189  <-- DEFINITION (too late)
    ...
}
```

GLSL ES 1.00 (the language of a `precision mediump float;` fragment shader on GLES 2 hosts)
has **no forward references**: a function must be *declared or defined before* it is called.
Only global variables and prototypes may be forward-referenced; functions may not. Every
conformant compiler rejects the file.

Measured with `glslangValidator` (default ES2/ES 1.00 mode) against the literal extracted
from `RetouchShaders.kt`:

```
ERROR: 0:172: 'skinLookGrade' : no matching overloaded function found
ERROR: 0:172: 'assign' :  cannot convert from 'const float' to 'temp mediump 3-component vector of float'
ERROR: 0:172: 'assign' :  cannot convert from 'const float' to 'temp mediump 3-component vector of float'
ERROR: 3 compilation errors.  No code generated.
```

Moving the function above `main()` and changing **nothing else** → `exit 0`, clean compile.

### Why the failure was silent (the real severity multiplier)

`RetouchRenderEngine.ensurePrograms()` was **all-or-nothing**:

```kotlin
val ok = skinProgram != 0 && blurProgram != 0 && beautyProgram != 0 && ...
if (!ok) Log.e(TAG, "SKIN_PROGRAMS_FAILED ...")
return ok
```

and `RetouchStage.apply()` treated `false` as *"disable the whole retouch stack"*:

```kotlin
if (!renderEngine.ensurePrograms()) { disabled = true; return srcTex }   // silent pass-through
```

One broken shader therefore killed **every** retouch feature (skin, sculpt, eyes/lips, makeup,
hair, lighting, body). The only trace was one `Log.e` and a breadcrumb; the UI kept showing the
preset as applied. That is precisely the reported "preset is selected but does nothing".

### The second root cause: verification could not see it

* `toolchain/verify/verify_effect_shaders.py` ran 1070 checks over these shaders — braces,
  ES3 constructs, uniform decls, mask coordinate contract — but it had **no
  call-before-definition check**, so it passed 1070/1070 on a shader that does not compile.
* `SkinRetouchReference` (the JVM "CPU mirror" the preset tests and the audit harness trusted)
  **did not implement `skinLookGrade()` at all**. It mirrored the frequency separation only.
  So every preset-visibility test was measuring a pipeline with the grade term *removed*, and
  no test could tell the difference.
* No CI step ever invoked a real GLSL compiler.

Two independent blind spots lined up exactly, which is why this shipped.

---

## 2. Files audited

| Area | Files |
| --- | --- |
| Shaders | `retouch/render/RetouchShaders.kt`, `GlShaderUtil.kt` |
| Renderer | `retouch/render/RetouchRenderEngine.kt`, `SkinUniforms.kt`, `RetouchMaskKeys.kt` |
| Stage | `composition/gpu/RetouchStage.kt`, `FaceStageSupport.kt`, `GlFramebuffer.kt`, `GpuCompositionRenderer.kt` |
| Plan / CPU | `retouch/video/RetouchPlans.kt`, `RetouchFrameProcessor.kt`, `RetouchTemporalSmoother.kt` |
| Skin model | `retouch/skin/SkinRetouchEngine.kt`, `SkinLookPresets.kt`, `SkinRetouchReference.kt` |
| Mask | `retouch/core/RetouchMaskBaker.kt`, `RetouchCatalog.kt` |
| Mesh / tracking | `retouch/mesh/ClipMeshTracker.kt`, `RetouchMeshTypes.kt`, `RetouchFallbackMesh.kt` |
| Detection | `face/detection/RetrieverFrameProvider.kt`, `face/tracking/ClipFaceTracker.kt` |
| State / timeline | `retouch/state/RetouchState.kt`, `TimelineEngine.kt:2734 setClipRetouch` |
| UI | `ui/StudioViewModel.kt`, `ui/components/retouch/{RetouchPanel,SkinLookControls,RetouchPreviewOverlay}.kt` |
| Preview policy | `preview/PreviewCompositionPolicy.kt`, `PreviewCoveragePolicy.kt`, `playback/VideoPlaybackEngine.kt` |
| Verification | `toolchain/verify/*.py`, `app/src/test/.../retouch/*.kt`, `app/src/androidTest/.../retouch/*.kt` |

---

## 3. Trace: Skin Preset Click → Preview Frame (the named stop point)

| # | Step | File / symbol | State before the fix |
| --- | --- | --- | --- |
| 1 | Preset tap | `SkinLookControls` → `viewModel.applySkinLook(id)` | OK |
| 2 | State write | `RetouchState.face.skinLook` / `skinAdjust[intensity]` | OK |
| 3 | Commit + undo | `StudioViewModel.applySkinLook` → `TimelineEngine.setClipRetouch` | OK |
| 4 | Plan build | `RetouchFrameProcessor.buildPlan` → `SkinRetouchEngine.buildForFace` → `SkinPlan.lookAmount/tone*` | OK |
| 5 | Face detection | `RetouchDetection.meshesAt` (ML Kit) | OK |
| 6 | Tracking | `ClipFaceTracker` / `FaceIdentityTracker` (stable `face_1` slot) | OK |
| 7 | Skin mask | `RetouchMaskBaker.bake` (256², 3-pass feather) | OK |
| 8 | Mask → GPU | `RetouchRenderEngine.uploadRgba` + `retouchMaskAffine` | OK |
| 9 | Uniforms | `SkinUniforms.floats(plan)` → `uLookAmount`, `uLookWarmth`, … | OK — uniforms correct |
| 10 | **Shader link** | `RetouchRenderEngine.ensurePrograms()` → `GlShaderUtil.createProgram(SKIN_FS)` | **✗ FAILS — `skinLookGrade` used before definition** |
| 11 | Stage gate | `RetouchStage.apply()` sees `ensurePrograms() == false` | **✗ latches `disabled = true`** |
| 12 | Frame out | `return srcTex` | **✗ unchanged frame** |

**The pipeline stops at step 10/11.** Steps 1–9 are provably correct: the state is written,
the plan carries the preset constants, the mask is non-empty, and the uniform binder emits the
right values — but none of it can run because there is no linked program.

---

## 4. Files modified

| File | Change |
| --- | --- |
| `retouch/render/RetouchShaders.kt` | `skinLookGrade()` moved **above** `main()` (pure move, no math change); comment records why. |
| `retouch/render/RetouchRenderEngine.kt` | `ensurePrograms(): Boolean` → `ensurePrograms(): Programs` (per-shader availability, de-duplicated failure log, `skinRenderable`); `SKIN_MASK_COVERAGE` (frame + **face-bbox** coverage, `SKIN_MASK_EMPTY` warning); **`pixelDiff()`** — real input/output readback statistics. |
| `composition/gpu/RetouchStage.kt` | Per-program pass gating (a missing makeup/hair/light program can no longer kill skin); loud `SKIN_PASS_SKIPPED`; **real pixel diff** replaces the `tex != srcTex` texture-id test; `SKIN_PASS_NO_VISIBLE_CHANGE` with a named reason; mandatory `SKIN_FACE_DETECTED` (count + bbox) / `SKIN_PRESET_APPLIED` (preset + intensity + master) / `SKIN_MASK_COVERAGE` logs; every pass-through path publishes a **blocked reason**; export throws instead of shipping a frame without the applied skin pass. |
| `retouch/RetouchRenderFeedback.kt` | Carries real diff stats + a human-readable blocked reason; `notePreview(..., diff)`. |
| `retouch/skin/SkinRetouchReference.kt` | **Added the missing `skinLookGrade()`** mirror and applied it at the blend site exactly like the shader. |
| `preview/PreviewCompositionPolicy.kt` | `explain()` now names Master Retouch as a gate (it previously could not say why the compositor was in use). |
| `preview/PreviewCoveragePolicy.kt` | `retouchActiveIn(timeline)` exposed for the policy text. |
| `ui/StudioViewModel.kt` | `retouchBlockedReason` StateFlow. |
| `ui/components/retouch/RetouchPreviewOverlay.kt` | Pill shows the real Δ metric and the blocked reason. |
| `toolchain/verify/verify_effect_shaders.py` | **New failure class:** call-before-definition / duplicate definition / undeclared callee, for every named retouch shader, plus an optional real compile via `GLSLANG_VALIDATOR`. |
| `app/src/test/.../SkinRetouchReferenceTest.kt` | Two tests locking the look grade (visibility on skin, zero on background, byte-exact at intensity 0). |
| `app/src/androidTest/.../SkinRetouchPixelDiffInstrumentedTest.kt` | `ensurePrograms().skinRenderable`. |

---

## 5. Build and test results

> **Environment limit (stated plainly):** this sandbox has no JDK, Gradle, Android SDK/NDK or
> device, so no `./gradlew` run and no on-device run happened here. Everything below is real
> and reproducible; nothing is claimed beyond what was executed.

### 5.1 Real GLSL compilation (the decisive check)

`glslangValidator` (glslang, ES 1.00 default profile) over all seven retouch fragment shaders
extracted from the Kotlin literals:

| Shader | Before | After |
| --- | --- | --- |
| `SKIN_FS` | **FAIL** — 3 errors, `skinLookGrade` unknown at 0:172 | **PASS** (exit 0) |
| `BLUR_FS` | PASS | PASS |
| `BEAUTY_FS` | PASS | PASS |
| `MAKEUP_FS` | PASS | PASS |
| `HAIR_FS` | PASS | PASS |
| `LIGHT_FS` | PASS | PASS |
| `CLEANUP_BLEND_FS` | PASS | PASS |
| `VERTEX` | PASS | PASS |

### 5.2 Regression check proven to fail on the old code

`verify_effect_shaders.py` was run against the **original** `RetouchShaders.kt` from git:

```
FAIL  RetouchShaders.SKIN_FS: 'skinLookGrade' defined before first call
      called at line 147 but defined at line 151 - GLSL ES 1.00 has no forward references,
      this is a compile error on every driver
RESULT: 1098 checks, 1 FAILURES      (exit 1)
```

and against the fixed tree: `RESULT: 1105 checks, 0 failures` (exit 0), with
`GLSLANG_VALIDATOR` set so the seven shaders are *really compiled* as part of the run.

### 5.3 Full verification suite (all green)

| Script | Result |
| --- | --- |
| `verify_effect_shaders.py` | **1105 checks, 0 failures** |
| `verify_gl_sampler_contract.py` | 37 / 37 |
| `verify_texture_units.py` | 60 / 60 |
| `skin_look_reference.py` | 49 / 49 |
| `skin_mask_reference.py` | 12 / 12 |
| `verify_retouch_export_parity.py` | 26 / 26 |
| `mask_scale_probe.py` | PASS (8/8 face sizes, mask resolution refuted as a cause) |
| `skin_pipeline_audit.py` (all 4 fixtures) | PASS |

### 5.4 Measured pixel behaviour (audit harness, real photographs)

`toolchain/verify/skin_pipeline_audit.py` re-implements `bake → feather → blurSmall → BLUR_FS →
two-band separation → skinLookGrade → zone gate` line by line and runs it on real portraits.

`front_face` (600×900, 256² mask), uint8 levels:

| | value |
| --- | --- |
| skin mask coverage | 26.8 % of texture |
| face-bbox coverage | 82.6 % of face at w ≥ 0.5 |
| **identity @ intensity 0** | **0.0 / 255 (byte-exact)** |
| smoothing HF energy | 4.60 → 3.44 (**25.2 % reduction**) |
| intensity sweep 0.15 / 0.5 / 0.9 | 0.87 / 2.80 / 4.77 (monotonic) |

Per-preset (mean / peak / % of face changed):

| natural | smooth | soft | fair | warm | golden | rosy | bright | fresh |
|---|---|---|---|---|---|---|---|---|
| 2.37/12/52.9 | 4.30/76/53.5 | 4.01/39/53.5 | 7.17/45/53.5 | 6.89/23/53.4 | 9.74/31.7/53.4 | 5.20/27.3/53.5 | 8.41/30/53.4 | 5.21/27.7/53.6 |

| clear | matte | glow | porcelain | beauty | professional | radiance | tone_correction |
|---|---|---|---|---|---|---|---|
| 5.17/27.3/53.7 | 3.09/21/51.8 | 4.97/22.7/53.0 | 4.24/42.3/52.9 | 4.95/26/53.5 | 4.04/15.7/53.5 | 6.73/26/53.4 | 7.46/24/53.9 |

**Mask confinement (natural):** forehead 4.27, cheek L 4.15, cheek R 3.97, neck/chest 0.00;
protected — eye **0.17**, lip **0.01**, background **0.00**, hair **0.00**.

**Weight bands (smooth):** w<0.25 = 2.66, 0.25–0.5 = 2.96, 0.5–0.75 = 3.13, w≥0.75 = 4.41 —
the effect scales with mask weight instead of clipping at the mask edge (no ring).

Test-matrix fixtures: `front_face`, `side_profile` (17.3 % mask, HF −16.5 %),
`closeup_freckles` (71.7 % mask, HF −27.0 %, all 17 presets ≥ 3.51 mean).

### 5.5 Preview vs export

Preview and export run the **same** `RetouchStage.renderInternal` on the same GL context type;
`PreviewCoveragePolicy.requiresComposition()` returns true for retouch, so the compositor (the
export renderer) is what draws preview. `verify_retouch_export_parity.py` (26/26) checks the
shared-stage contract. **The old divergence was not in the renderer — it was the latch.** With
per-program gating and a blocking export that *throws* rather than silently passing a frame
through, a broken shader can no longer produce "preview and export both silently wrong".

---

## 6. Preview vs exported-video comparison (evidence)

Generated by `toolchain/verify/skin_pipeline_audit.py --save-frames`, in
`/home/user/ms-code/evidence/`:

| File | Contents |
| --- | --- |
| `compare_front_face.png` | original · graded · 8× amplified delta map, for natural / smooth / clear / bright / golden |
| `compare_side_profile.png` | same, side profile |
| `compare_closeup_freckles.png` | same, close-up with freckles |
| `frames/*_mask.png` | the actual baked skin mask (holes at eyes, brows, lips, nostrils) |
| `audit.json`, `audit_log.txt` | every number above |

The delta maps show the change confined to the face oval with **eyes, brows, lips, nostrils and
the background black** — the grade touches skin only, which is the required "skin changes while
eyes/lips stay natural" property. Nearest-neighbour upscaling of the mask shows clean oval
boundaries, not triangle facets (an earlier contact-sheet thumbnail looked faceted; that was
resampling moiré, verified by inspecting the mask at 1:1).

A residual, real and expected effect is a soft highlight along the mask border where hair meets
skin (the 8× amplification makes it obvious; at 1× it is below the visibility threshold). It is
produced by the *existing* 0.35–0.9 smoothstep feather band, not by a new defect.

---

## 7. Mandatory logs now emitted

| Log | Content |
| --- | --- |
| `SKIN_FACE_DETECTED` | face count, per-face bbox (normalized l,t,r,b), approximate count |
| `SKIN_MASK_COVERAGE` | mask % of texture, **mask % of the face bbox**, edge, texture id |
| `SKIN_MASK_EMPTY` (warn) | mask has < 5 % skin inside the detected face |
| `SKIN_PRESET_APPLIED` | master intensity + lookAmount, brightness, exposure, contrast, saturation, warmth, temperature, tint, skin tone, smooth, blemish |
| `SKIN_OUTPUT_BITMAP_VALID` / `SKIN_PROCESSING_COMPLETED` | real in/out diff: mean, peak, changed-px %, sample count |
| `SKIN_PASS_NO_VISIBLE_CHANGE` | named reason (`no_face_geometry` / `mask_or_intensity_zero`) + diff |
| `SKIN_PASS_SKIPPED` | shader not linked, listing broken programs |
| `SKIN_PROGRAMS_FAILED` / `SKIN_PROGRAMS_RECOVERED` | exact broken program names, logged once per distinct failure set |
| `SKIN_PROCESSING_FAILED` | exception + consecutive-failure count |

All are throttled to one line per second per key so playback is never flooded.

---

## 8. What is verified here vs what needs a device

**Verified in this environment:** GLSL compilation of all seven shaders on a conformant
compiler; the regression check fails on the old source and passes on the new one; 1105 static
checks; the mask/grade/parity reference suites; and end-to-end pixel measurements on real
photographs for all 18 presets across the front / side / close-up / low-light fixtures.

**Requires a device or CI with the Android toolchain (not run here):** `./gradlew test`,
`./gradlew connectedAndroidTest` (which includes `SkinRetouchPixelDiffInstrumentedTest`,
`SkinRetouchGpuPixelDiffInstrumentedTest`, `SkinRetouchDeviceScaleInstrumentedTest`,
`FaceMeshRetouchDeviceTest`), and a real MP4 export round-trip. Those tests are the ones that
will now *fail loudly* instead of silently passing, because `SKIN_PROGRAMS_FAILED` names the
broken program and the export path throws.
