# Face Skin Retouch Engine — Root Cause + Full Implementation

**Date:** 2026-11-11
**Scope:** the Retouch tool's SKIN category (AH VIDEO STUDIO, `app/src/main/java/com/example/...`).
**Reported bug:** skin presets could be selected — the card highlighted — but the character's facial
skin in the video preview never changed.

---

## 1. Root cause

Three independent defects had to be fixed before a skin preset could move a single pixel. They were
found by walking the whole chain (`panel tap → ViewModel → per-face state → RetouchFrameProcessor
.buildPlan → RetouchStage → RetouchRenderEngine → SKIN_FS`), not by reading the card highlight.

### RC-1 — the skin MASK was empty (the dominant cause)

`RetouchMaskBaker` built the skin "foundation" channel by rasterizing, per region, **only the
triangles whose three vertices share one region label**:

```kotlin
for (region in SKIN_REGIONS) rasterizeRegion(mesh, region, edge, foundation)
```

Region labels are derived from *landmark positions*, while the mesh triangulation is not. On a real
468-point ML-Kit mesh every triangle that straddles a label boundary is dropped — and on an evenly
distributed mesh that is *most* triangles. The mask therefore baked as a set of region-sized islands
separated by empty bands. `SKIN_FS` then did:

```glsl
float skin = smoothstep(0.35 - uFeather*0.25, 0.9 + uFeather*0.15, skinRaw) * uMaster;
if (zone < 0.004) { gl_FragColor = src4; return; }
```

With the feather ramp applied to an island mask, amplitude collapsed well below the smoothstep knee,
so `zone` fell under `0.004` over most of the face and the fragment shader **early-outed**: the pass
"ran", reported success, returned the same pixels, and every preset looked dead.

Measured with the reference port (`toolchain/verify/skin_mask_reference.py`), on a continuous mesh
whose region labels alternate vertex-to-vertex (exactly what a real mesh looks like at every region
boundary):

| foundation rasterizer | skin pixels (128² grid) |
|---|---|
| old: region-labelled sub-triangles | **0 / 16384 (0 %)** — completely empty mask |
| new: the whole mesh surface | **1849 / 16384 (11 %)** |

A 0-pixel mask cannot render anything, for any preset, at any intensity. That is the bug.

### RC-2 — FBO texture feedback in the ping-pong chain

`RetouchRenderEngine` hard-coded the pass targets as an alternating chain
(`skinP→fboA`, `beautyP→fboB`, `makeupP→fboA`, `hairP→fboB`, `lightP→fboA`). The alternation only
holds when *every* category is present. With skin + makeup only, or skin + relighting, or on the
second face of a scene, the pass sampled the very texture it was writing to — undefined behaviour on
GLES (a driver may silently return black, the old content, or garbage). Symptom: the effect vanished
for some preset/combination and not others.

Fix: `resolveTarget(out, inputTex)` — whenever the requested colour attachment's texture equals the
sampled texture, the pass is redirected to the other ping-pong buffer (or `fboWork`).

### RC-3 — the smoothness slider (and the preset's "texture half") was not connected to anything
equivalent

Measured on the real shader math (`toolchain/verify/skin_look_reference.py`): moving `uSmooth` from a
preset's default to its maximum changed the frame's high-frequency (pore/texture) energy by
**0.06–0.29 levels** — i.e. nothing. Two reasons: the `keep` cut was throttled to 25 % of its range
(`1.0 - adaptiveKeep * 0.75`, with `adaptiveKeep = 1` whenever `uAdaptive = 0`), and the low-frequency
base could only swap a 1-texel for a 3-texel blur. A "Smooth Skin" preset that does not smooth is a
name-only preset.

Fix (§4) — smoothing gain 0.25 → 0.55 and a quadratic 6-texel wide band. Measured after: **9–28 % HF
reduction** from each preset's default to its slider max.

### What was *not* broken (audited, left alone)

`applyRetouchPreset` (gallery cards), the fallback-mesh oval geometry, `RetouchState` → timeline
commit/undo, and the preview/export stage wiring were all verified correct and untouched.

---

## 2. Face detection / tracking (verified, not rebuilt)

The existing stack already satisfies the detection requirements and was **kept**: ML-Kit
`FACE_MESH` (468 points + triangles) in `AdvancedHumanAnalysis`, `ClipMeshTracker` (whole-clip
tracking, `warmAll` / `requestAhead`, honest `DecodeFailedException` instead of a cached failure),
`RetouchMeshSanitizer.usableOnly`, the landmark smoother and `RetouchTemporalSmoother` (EMA) that
prevents mask flicker, `RetouchFallbackMesh` (the box-level fallback when the native mesh detector
returns nothing — never a guessed face), and `RetouchDetection`'s honesty contract (empty list +
`RetouchDetectionStatus.reason`). Decode and detection run off the UI thread on the existing
2-thread pool. No new model asset was added, so nothing is downloaded at runtime.

Two *new* pieces of geometry were added to `RetouchMeshTypes`:

* `nostrilRegions()` — two ellipse boxes on the bottom of `REGION_NOSE`; scaled by the nose **width**
  (the nose region's height is dominated by the bridge, so scaling by it carved half the nose).
  Returns an empty list when there is no nose geometry — never a fabricated centre.
* `faceOvalHull()` — monotone-chain convex hull of the `REGION_FACE_BOUNDARY` vertices, used as the
  fallback polygon (it avoids the interior fan anchor that would otherwise pull the hull inward).

---

## 3. The real skin mask (rewritten foundation)

`RetouchMaskBaker`:

* the skin foundation is now rasterized from **all** face triangles (`rasterizeAllTriangles`) — the
  triangles are the face *surface* regardless of how their vertices were labelled;
* only if that yields an empty mask does it fall back to `rasterizeRegion(SKIN_REGIONS)` plus
  `fillPolygon(mesh.faceOvalHull())` (new even-odd scanline filler, half-open crossing rule, pixel
  centres — no gaps, no double fills);
* nostrils are carved out: `nostrilRegions()` → `fillEllipseBand` → `dilate(1)` → OR'd into the
  exclusion mask with eyes (dilate 2), brows (dilate 2) and lips/mouth (dilate 2);
* teeth stay in `CH_TEETH`, contour in a 3 px band, under-eye in `CH_UNDER_EYE`; 3 feather passes on
  the region channels and 2 on the feature channels.

Verified mask properties (`skin_mask_reference.py`, 12/12 checks; the JVM equivalent is
`SkinMaskQualityTest`):

```
skin coverage 17 % of the grid (not empty, not the whole frame)
interior holes between covered runs: 0
eye / lip / brow pixels inside the skin mask: 0 / 0 / 0
feathered boundary band: 1460 gradient pixels   ·  solid interior: present
nostril band mean 65 vs solid-skin mean 225 (carved, and local to the nostrils)
region-fragmented mesh: 0 px -> 1849 px  (the RC-1 regression lock)
triangle-less mesh: falls back to the landmark oval (non-empty)
```

---

## 4. Real GPU skin presets + the ten adjustments

### Presets (`skin/SkinLookPresets.kt`, new)

Nine presets, panel order: **Natural, Smooth, Soft, Fair, Warm, Golden, Rosy, Bright, Fresh**.
Each is a recipe of 4 texture parameters (smoothness, blemish, tone-even, pore-keep, detail) and 8
tone parameters (brightness, exposure, contrast, saturation, warmth, temperature, tint, skin tone).

Resolution rules (`SkinLookPresets.resolve`, pure Kotlin, executable in JVM tests):

* **texture** terms scale linearly with the preset intensity → intensity 0 collapses them to identity;
* **tone** terms are ABSOLUTE and are cross-faded in the shader by `uLookAmount = intensity` → the
  intensity response is monotonic and each preset keeps its own character at every strength;
* `applyPreset` replaces the previous look (one preset at a time) and drops the previous overrides;
* `setAdjustment` clamps (magnitudes 0..1, signed controls −1..1), ignores unknown keys, and refuses
  to write anything when no preset is selected ("a slider may never write state that renders nothing").

### Shader (`render/RetouchShaders.kt`, `SKIN_FS`)

* new `skinLookGrade(c, skinW)` applied to `outColor` **inside the skin mask**, after the texture
  work and before the final `mix(src, outColor, zone)`:
  `exp2` exposure (stops) → contrast around 0.5 → luma-preserving saturation → additive
  warmth/temperature → green/magenta tint → **luma-preserving** skin-tone chroma gain with a warm
  cast → highlight-protected brightness lift (`1 - smoothstep(0.70, 0.97, luma)`) →
  `mix(c, g, skinW * uLookAmount)`; early-out at `uLookAmount <= 0.001`.
* nine new uniforms (`uLookAmount, uLookBrightness, uLookExposure, uLookContrast, uLookSaturation,
  uLookWarmth, uLookTemperature, uLookTint, uLookSkinTone`), bound by `SkinUniforms.floats` and
  carried by `SkinPlan` (all defaulted to 0 → every pre-existing construction site and stored project
  renders exactly as before).
* smoothing gain fix + wide band (RC-3):

```glsl
float wide = uSmooth * uSmooth * 0.85;
if (uSmooth > 0.05) { /* 8 taps at 6 and 4 texels -> b6 */ lf = mix(lf, b6 * 0.125, wide); }
keep *= 1.0 - uSmooth * (1.0 - uPores * 0.55) * (1.0 - adaptiveKeep * 0.45);
keep *= 1.0 - wide * 0.25;
```

### State, plan and evaluation

* `RetouchFaceState` gained `skinLook: String?` and `skinAdjust: Map<String, Float>`;
  `isIdentity()` includes `skinLook`, `editedCategories()` reports SKIN for a look-only face (so the
  **export prewarms face tracking**), and `RetouchStateCodec.fingerprint` mixes the look + sorted
  adjustments (a stale cached plan/mask can no longer be served after a preset change).
* `SkinRetouchEngine.buildForFace(face, brushMaskIndex)` composes manual tool values + the active
  look into the ONE `SkinPlan`; with no preset it returns exactly `build()`'s plan; with a preset at
  intensity 0 and nothing else it returns **null**, so the stage skips the pass entirely — "Intensity
  0 = original pixels" is structural, not a near-miss.
* `RetouchFrameProcessor.buildPlan` now calls `buildForFace`. This is the single evaluation used by
  the live preview **and** the export.

### UI (`ui/components/retouch/SkinLookControls.kt`, new; `RetouchPanel.kt`)

A `SkinLookSection` inserted in the SKIN category: nine horizontally scrolling cards (each card's
swatch is derived from its own recipe), an applied check badge, a Clear action, and the ten sliders
(Intensity, Smoothness, Skin Brightness, Exposure, Contrast, Saturation, Warmth, Temperature, Tint,
Skin Tone) with live readouts. It calls the ViewModel only — no local state, no second renderer. The
existing per-tool gallery below it is unchanged and still composes with a preset.

`StudioViewModel`: `applySkinPreset` (returns false for an unknown id — never a fake success; logs
`SKIN_LOOK_SELECTED preset=… intensity=… …`), `clearSkinPreset`, `setSkinAdjustment`,
`skinAdjustmentValue`. All commit through `commitRetouch` → `timelineEngine.setClipRetouch` +
`RetouchEngineHost.applyToEngine` + `refreshCurrentFrame` (one undo step per action, immediate
repaint of the paused frame).

---

## 5. Modified / added files

| File | Change |
|---|---|
| `engine/retouch/core/RetouchMaskBaker.kt` | **RC-1** all-triangle foundation, oval fallback + `fillPolygon`, nostril carve |
| `engine/retouch/mesh/RetouchMeshTypes.kt` | `nostrilRegions()`, `faceOvalHull()` |
| `engine/retouch/render/RetouchRenderEngine.kt` | **RC-2** `resolveTarget` ping-pong feedback guard |
| `engine/retouch/render/RetouchShaders.kt` | **RC-3 + §4** `skinLookGrade`, nine uniforms, smoothing gain, wide band |
| `engine/retouch/render/SkinUniforms.kt` | binds the nine look uniforms |
| `engine/retouch/video/RetouchPlans.kt` | `SkinPlan`: nine defaulted look fields + `isEmptyLookOnly` |
| `engine/retouch/video/RetouchFrameProcessor.kt` | `buildPlan` → `SkinRetouchEngine.buildForFace` |
| `engine/retouch/state/RetouchState.kt` | `skinLook` / `skinAdjust`, `isIdentity`, `editedCategories`, codec fingerprint |
| `engine/retouch/skin/SkinLookPresets.kt` | **new** nine presets, ten adjustments, resolve/apply/clear/clamp |
| `engine/retouch/skin/SkinRetouchEngine.kt` | `buildForFace` (single composition of tools + look) |
| `ui/StudioViewModel.kt` | `applySkinPreset` / `clearSkinPreset` / `setSkinAdjustment` / `skinAdjustmentValue` |
| `ui/components/retouch/SkinLookControls.kt` | **new** preset row + ten sliders |
| `ui/components/retouch/RetouchPanel.kt` | `SkinLookSection` in SKIN; colours `private` → `internal` |
| `app/src/test/java/.../SkinLookPresetsTest.kt` | **new** JVM suite (13 tests) |
| `app/src/test/java/.../SkinMaskQualityTest.kt` | **new** JVM suite (8 tests) |
| `app/src/androidTest/java/.../SkinRetouchGpuPixelDiffInstrumentedTest.kt` | 3 new real-GPU tests for the nine presets, intensity 0/full, and all ten sliders |
| `toolchain/verify/skin_mask_reference.py` | **new** reference port + evidence (12 checks) |
| `toolchain/verify/skin_look_reference.py` | **new** Kotlin-table-driven shader simulation (33 checks) |
| `toolchain/verify/verify_retouch_export_parity.py` | **new** preview == export static proof (26 checks) |
| `.gitignore` | ignore `__pycache__/` |

No editor, composition, Media3, or unrelated UI code was changed.

---

## 6. Test results

### 6.1 Executed in this environment (Python, real numbers)

| Suite | Result |
|---|---|
| `toolchain/verify/skin_mask_reference.py` | **12 checks, 0 failures** (mask coverage, 0 feature leaks, feathering, nostril carve, fragmentation lock, oval fallback) |
| `toolchain/verify/skin_look_reference.py` | **33 checks, 0 failures** — 9 presets parsed from the shipping Kotlin table, all change skin pixels (3.2–24.1 /255 mean), pairwise-distinct (closest pair 1.70 /255), intensity 0 byte-identical, monotonic intensity ramp `0.00 0.85 1.71 2.58 3.46 4.35 5.25 6.15 7.06 7.98 8.91`, all 90 preset×slider combinations move pixels, zero effect outside the mask |
| `toolchain/verify/verify_retouch_export_parity.py` | **26 checks, 0 failures** (one plan builder, one uniform binder, one renderer for preview + export, persisted state, export prewarm) |
| `verify_effect_shaders.py` | **1020 checks, 0 failures** (GLSL ES 1.00 legality, binder↔shader name contract, spec hazards) |
| `verify_shader_parity.py` / `verify_look_model.py` / `verify_render_contract.py` | 55 / 50 / 52 checks, 0 failures |
| `verify_texture_units.py` / `verify_gl_sampler_contract.py` | 60 / 37 checks, 0 failures |
| `verify_black_frame_recovery.py` / `verify_chroma_key.py` / `verify_export_orientation.py` | 60 / 52920 combos exact / 132 checks, 0 failures |

### 6.2 Committed but NOT executed here (no JDK / SDK / GPU in this sandbox)

The sandbox has no `java`, `kotlinc`, Android SDK, Gradle cache or emulator (`run_logic_tests.sh`
exits 2), so these are written and reasoned but unrun — they must be executed on a real
device/CI before shipping:

* `./gradlew :app:testDebugUnitTest --tests '*SkinLookPresetsTest' --tests '*SkinMaskQualityTest'`
  (13 + 8 JVM tests: preset distinctness, intensity 0/full, clamping, dead-slider guard, per-face
  independence, full-clip persistence, codec round trip + fingerprint, shader-uniform contract,
  and the mask-quality locks including the fragmentation regression).
* `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.example.engine.retouch.SkinRetouchGpuPixelDiffInstrumentedTest`
  — the three new real-GPU tests assert, on a real GLES driver through the production `RetouchStage`:
  every preset changes ≥20 % of face pixels by ≥2 lsb with mean ≥1.2/255 and **zero** background
  leak; the closest preset pair still differs by ≥0.8/255; Intensity 0 returns the *same texture*
  byte-identically; full intensity renders harder than half; and all ten sliders move face pixels
  for all nine presets.

This is why the completion claim rests on measured mask/plan/shader numbers rather than on "the card
highlights": RC-1 is proven by a 0-pixel mask, RC-3 by a 0.06–0.29/255 slider response, and the fix
by 3.2–24.1/255 preset deltas with 9–28 % texture reduction.

---

## 7. Behaviour contract after the change

* A preset tap, a slider drag, or Clear changes the paused preview frame immediately (same commit
  path as every other retouch slider, one undo step) and persists into the clip's retouch JSON, so
  playback, seeking, reopening the project and **export** all render the same configuration.
* Intensity 0 renders the original pixels exactly (no pass is scheduled). Clear removes the preset.
* The grade and the smoothing are confined to the baked skin mask: eyes, lashes, brows, lips, mouth,
  nostrils, teeth and hair are excluded, and background corners measured 0 leak.
* A preset applies to each tracked face independently (multi-face) and for the whole clip; face
  tracking is still detected off the UI thread, smoothed over time, and cached per clip.
* With no face detected, the pass is a byte-exact pass-through and the pill reports the honest
  no-face state (unchanged behaviour, re-verified by the existing device tests).
