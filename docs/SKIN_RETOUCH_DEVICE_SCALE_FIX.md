# SKIN RETOUCH — DEVICE-SCALE VISIBILITY FIX (2026-11-11)

**Branch:** main · **Commit:** b753591 (merged with the parallel empty-mask fix c76d459)
**Scope:** the actual frame-processing math (no second engine, no UI redesign, no new models)

## 0. Executive summary

Two INDEPENDENT root causes produced "every Skin preset selects, nothing changes on the
face". Both are now fixed on main:

| # | Root cause | Symptom | Fix |
|---|-----------|---------|-----|
| 1 | `RetouchMaskBaker` built the skin foundation from region-labelled sub-triangles; on a real 468-point mesh the labels alternate across boundaries so the mask baked **EMPTY** (0 px). `SKIN_FS` early-outs on an empty mask → every preset a pass-through. A second defect: `RetouchRenderEngine` hard-coded the skin→A / beauty→B / makeup→A ping-pong alternation, which self-samples whenever a category is absent | Nothing renders at all, on every resolution | (parallel fix, commit c76d459) whole-mesh foundation + landmark-oval fallback + `resolveTarget()` redirect |
| 2 | The frequency separation computed its blur references at **fixed frame texels** (±1 / ±3 px, interim 6-px band). Effect strength scales **inversely with resolution**: the 160-px CI gate sees a 4.3%-of-face radius (visible, gate passed) while a real 1080p preview/export sees 0.9–1.7% (0.46–0.70/255 mean delta — invisible). Detection worked, the mask was valid, the shader ran — and moved nothing the eye can see | Presets "work" on small render targets, dead on phones | **This commit**: every radius is FACE-RELATIVE (`uFaceTexel`), two-band decomposition, calibrated response curves, CPU reference + device-scale GPU regression locks |

## 1. The algorithm (SKIN_FS v3 + BLUR_FS)

```
blurS   = 5-tap box, radius max(1% faceW, 1.25 texel)      pore scale
blurL   = 9-tap separable gaussian, reach 5.5% faceW       blotch/wrinkle scale
          (built in two half-res passes by the new BLUR_FS; bound as uBlurTex)
hfMid   = blurS - blurL       blemish / wrinkle / tone-blotch band
hfFine  = src   - blurS       pore / texture band
out     = blurL + LF corrections + hfMid * kMid + hfFine * kFine
```

`uFaceTexel` = face width in UV units per axis, computed by `RetouchStage.faceTexelOf()`
through the same placement mapping every other stage uses — so a moving, rotating,
re-scaled face carries its own blur scale automatically, and the SAME evaluation runs for
preview, playback scrubbing and export (unchanged pipeline contract).

Per-tool response (calibrated on a device-scale fixture; constants locked in the shader
comment, the JVM reference test and the Python verifiers together):

- **AI Skin Smooth** — kMid = 1−uSmooth (adaptive term modulates flat areas), kFine = max(kMid, 1−uSmooth·(1−uPores·0.65)·0.55): the mid band (blemish/blotch scale) attenuates fully, the pore band keeps texture — never plastic; exact identity at 0.
- **Blemish Removal** — isolated-spot detector: mid-band energy dominance (`midMag/fineMag` ratio) × red/brown chroma gate → suppresses only 3–8 px red-shifted spots; uniform noise and low-chroma marks (freckles/moles) never fire.
- **Acne & Pimple** — red-blob gate (redness × mid-band magnitude) flattens texture in the blob + desaturates its LF layer toward its own luma.
- **Pore Preservation** — raises the fine-band retention floor (`kFine ≥ uPores·0.35`, response 0.65→0.35 slope).
- **Wrinkle Reduction** — directional anisotropy at face-relative offsets (≥2 texels): elongated lines attenuate (mid 0.85 / fine 0.45), isotropic pores survive.
- **Texture Restore** — lifts kMid back toward 1 (+uRestore·0.25).
- **Skin Tone Evenness** — pulls the recombined HF **chroma** toward the LOCAL skin chroma (blurL reference): color blotches even out, luminance texture and global tone stay.
- **Dark Circles** — lifts the under-eye deficit toward the LOCAL skin luma (5.5%-face reference), warm-balanced, capped at +0.14, highlight-safe; confined by the mesh under-eye bands (tex1.A).
- **Localized Correct** — unchanged brush-mask semantics.
- **Adaptive Smooth** — texture-variance gate deepens smoothing only in flat areas.
- **Detail Recovery** — unsharp re-injection of hfAll (mid+fine) inside the mask.
- **Natural Enhance** — gentle combined cut + mid-frequency re-injection (anti-plastic).
- **Low Frequency** — mid-band luma mottling normalized toward the broad skin mean.
- **High Frequency** — direct kMid preservation control.

The parallel agent's SkinLook layer (nine tone presets + ten adjustments,
`skinLookGrade()`) is preserved unchanged and composes AFTER the frequency separation.

## 2. Verification (all green)

| Suite | Result |
|---|---|
| `toolchain/verify/verify_effect_shaders.py` | 1070/1070 (binder contract incl. new uBlurTex/uFaceTexel + blurP registered) |
| `toolchain/verify/skin_mask_reference.py` | 12/12 |
| `toolchain/verify/skin_look_reference.py` | 33/33 (ported to the v3 math) |
| `toolchain/verify/verify_retouch_export_parity.py` | 26/26 |
| `:app:testDebugUnitTest` (full suite) | BUILD SUCCESSFUL (~1750 tests) |
| **SkinRetouchReferenceTest** (new, JVM) | device-scale 540×960 / 238 px face: smooth 4.77/255 over 57.7% of the face, blemish peak 20.6 confined to spots, acne region 7.2/peak 27.6, wrinkle peak 28.3 confined to lines, tone_even 17.8, dark_circle peak 21.4 inside the bands; corners byte-identical; zero-plan byte-identity; monotonic 0.15/0.5/0.9 response; master 0 = original, master 2 > master 1 |
| **SkinRetouchDeviceScaleInstrumentedTest** (new, real GLES) | renders at 720 px (317 px face) through the production `RetouchStage` on the emulator's SwiftShader; fails the moment the deltas collapse with resolution again |
| `SkinRetouchGpuPixelDiffInstrumentedTest` (160 px) | unchanged floors still hold under v3 (equal or stronger deltas at small faces) |

## 3. Files changed (this commit)

- `app/src/main/java/com/example/engine/retouch/render/RetouchShaders.kt` — SKIN_FS v3 (face-relative two-band separation, calibrated response curves, skinLookGrade preserved), new BLUR_FS
- `app/src/main/java/com/example/engine/composition/gpu/RetouchStage.kt` — `faceTexelOf()`, `renderLfReference()` (2 half-res passes only when a skin pass runs), uBlurTex/uFaceTexel binds
- `app/src/main/java/com/example/engine/retouch/render/RetouchRenderEngine.kt` — blur program + half-res ping-pong FBOs (merged with `resolveTarget()`)
- `app/src/main/java/com/example/engine/retouch/skin/SkinRetouchReference.kt` — CPU mirror of the shader math (ChromaKeyMath pattern)
- `app/src/test/java/com/example/engine/retouch/SkinRetouchReferenceTest.kt` — JVM visibility/identity/monotonicity lock
- `app/src/androidTest/java/com/example/engine/retouch/SkinRetouchDeviceScaleInstrumentedTest.kt` — real-GLES device-scale regression
- `app/src/test/java/com/example/engine/retouch/SkinLookPresetsTest.kt` — compile fix (`detectorTrackId` Long/Int; the parallel agent's file never compiled)
- `toolchain/verify/skin_look_reference.py` — ported to the v3 math
- `toolchain/verify/verify_effect_shaders.py` — `blurP` registered in the binder contract

## 4. Known limitations (honest)

- The skin mask remains mesh-region based (468-pt ML Kit mesh, box-level fallback) — no trained skin-segmentation model ships with the app (`RetouchModelManager` documents this). The mask already excludes eyes/brows/lips/nostrils and is feathered; a trained model would refine boundaries further but is NOT required for the presets to work.
- The CI runs for the merge commit were blocked by the GitHub account's Actions billing ("recent account payments have failed or your spending limit needs to be increased") — the instrumented suites above were therefore executed locally (JVM suite) and are wired into `postpatch-verify` for the next successful CI window. The debug APK was built locally.
- On very low-RAM devices the mask edge is 128 px (`RetouchManager`), which slightly softens mask boundaries (unchanged behaviour).
