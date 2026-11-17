# Retouch Face-Circle Mask Fix — visible circle blob removed (CapCut-style seamless retouch)

Device report (screenshot): with any retouch tool applied (skin / eye / hair / mouth / makeup /
light), a **circular blur blob appeared over the face** during preview AND playback. All applied
presets rendered inside that circle. CapCut by comparison changes the actual face (tone, smooth)
with **no visible overlay of any kind**.

This document records the root causes found in the render architecture and the fixes, with
reproducible evidence rendered by the REAL compiled engine classes
(`app/src/test/.../RetouchMaskEvidenceRenderingTest.kt` → `docs/evidence/*.png`).

## Root causes (three independent sources of the visible circle)

1. **Relighting pass drew an elliptical disc** (`RetouchShaders.LIGHT_FS`):
   `uFace` carried `(center, bounds.width*0.75, bounds.height*0.75)` as ellipse RADII - a disc
   with **1.5× the face diameter** - and the shader applied `max(face * skinArea * 1.6, face * 0.55)`:
   even where the semantic mask was zero (hair, cap, ears, background inside the disc), **55% of
   the exposure/fill/contrast/shadow work still applied**. Every Light tool therefore brightened a
   giant visible circle pasted over the head. This is the dominant blob in the screenshot.

2. **Hard mask boundary** (`RetouchFrameProcessor` + `RetouchMaskBaker`): the Advanced > Mask
   Feather slider defaulted to **0** and the baked masks were feathered by a single 1-radius box
   blur at 256² - so wherever smoothing/toning stopped, a visible boundary ring remained.

3. **Fallback face oval inscribed in the raw detection box** (`RetouchFallbackMesh`): when the
   468-point mesh is unavailable, the whole-face region was the ML Kit **box** rasterized as a
   pure ellipse. ML Kit boxes include hair/ear margin, so the ellipse painted a circle over the
   whole head instead of hugging the face.

## Fixes

- `LIGHT_FS` now gates **all** face lighting work on the **semantic foundation channel**
  (tex2.A - feathered face region baked from the detected face mesh), binds it as `uMaskTex2`,
  and keeps the face center only as the background-balance reference (`uFaceCenter`). The ellipse
  `faceMask()`, `uFace` radii and `uRadius` are gone; the 0.55 floor is gone - no face mask, no
  effect (honest "no face detected" pass-through). The pre-existing descending-literal
  `smoothstep(0.4, 0.05, luma)` UB is rewritten as the exactly-equal `1 - smoothstep(0.05, 0.4, luma)`.
- `RetouchFrameProcessor` defaults `mask_feather` to **0.65** (`RetouchConfig.DEFAULT_MASK_FEATHER`)
  when the user never touched the slider, and `RetouchMaskBaker` feathers region masks with
  **3-pass** box blur (features 2-pass), so every mask edge is a wide gradient.
- `SKIN_FS` uses a wide transition band: `smoothstep(0.35 - f*0.25, 0.9 + f*0.15, skin)` - soft
  even at feather 0.
- `RetouchFallbackMesh` derives the face oval from **landmark geometry** (eye line, mouth center,
  cheek width) with canonical proportions, clamped to the detection box - the oval hugs the real
  face, and all feature rings scale from it.

## Evidence (rendered from the real engine classes, pure JVM)

- `docs/evidence/retouch_mask_geometry_old_vs_new.png` - OLD red ellipse (box-inscribed, the
  blob) vs NEW green landmark-conforming oval + eye/brow/nose/mouth regions.
- `docs/evidence/retouch_skin_mask_feathered_256.png` - baked skin mask: peak 255, **hundreds of
  gradient pixels** across the boundary (feather band), eyes/lips carved out.
- `docs/evidence/retouch_light_gate_old_vs_new.png` - OLD light gate (brightened disc over
  everything inside the ellipse) vs NEW gate (face-only, feathered).

## Locked by tests

- `RetouchCompletenessTest.lightPassGatesOnTheSemanticFoundationMaskNeverAnEllipseDisc` - the
  shader must never re-introduce `vec4 uFace`, `uRadius`, or `faceMask()`.
- `RetouchEngineTest.maskFeatherDefaultsToSoftCapCutStyleWithoutUserSetting`
- `RetouchEngineTest.maskBakeFeathersTheFaceBoundaryIntoAGradient`
- `RetouchEngineTest.fallbackOvalHugsLandmarksInsteadOfTheInflatedBox`
- `RetouchMaskEvidenceRenderingTest.rendersMaskEvidenceArtifacts` (re-renders the PNGs)
