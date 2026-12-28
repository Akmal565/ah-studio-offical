# RETOUCH FIX CHANGELOG

**Round:** 20-agent Retouch audit & repair, 28 Dec 2026. Every change below is integrated into
the real production preview and export pipelines (single shared evaluation), with regression
tests. "Before/after" is stated per change.

---

## Production code changes

### 1. `retouch/render/RetouchShaders.kt` — SKIN_FS natural-skin fixes (BUG-A)
- **Even-tone chroma:** BEFORE `hfRe += localChroma * w` (total skin chroma = (1+w) × local →
  uniform flood); AFTER the HF chroma deviation is scaled down by (1−w) — the local chroma is
  carried exactly once by the LF layer. At w=1 the pixel takes exactly the broad local skin
  chroma (blotch chroma removed once, never doubled).
- **Fine-band floor:** AFTER `fine = max(fine, 0.18)` — no parameter combination can flatten
  skin to a colour plate.
- **Look exposure:** BEFORE `exp2(ev)`; AFTER `exp2(ev * 0.6)` (the grade sat on top of the
  smoothing stack and read as a flat veil).

### 2. `retouch/render/SkinUniforms.kt` — Master Strength clamps (BUG-A)
- BEFORE: `uSmooth/uBlemish/uAcne/uPores/uWrinkle/uRestore/uDarkCircle/uDetail = plan * master`
  unclamped (master 0..2 → uSmooth up to 2.0 = texture annihilation).
- AFTER: every strength-like uniform clamped to its shader-safe range post-multiply
  (uSmooth ≤ 0.92; strength-like ≤ 1). uToneEven unchanged (shader clamps w). uAdaptive
  unchanged (shaping, not strength). uLookAmount still master-scaled.

### 3. `retouch/core/RetouchPresets.kt` — skin exclusivity (BUG-A)
- `applyToState`: a gallery SKIN preset now clears the face's `skinLook`/`skinAdjust` (brush
  strokes preserved).
- `removePreset`: resetting a gallery SKIN preset also clears the look row.

### 4. `retouch/skin/SkinLookPresets.kt` — skin exclusivity (BUG-A)
- `applyPreset`: the look row now REPLACES gallery SKIN tool values (keepBrush filter), instead
  of stacking on top of them.

### 5. `effects/ml/AdvancedHumanAnalysis.kt` — working detector smoothing (BUG-B)
- `assignTrack`: BEFORE a raw 0.35-PIXEL gate (new track per frame; smoother dead); AFTER a
  face-relative gate (25% of face span) + stale-smoother pruning.

### 6. `retouch/video/RetouchServePolicy.kt` (NEW) — serve-strength decay (BUG-B)
- Pure policy: `meshAgeUs(sourceTimeUs, meshes)` + `strengthScale(age)` (1.0 ≤ 80ms → 0.5 at
  the 400ms hold edge). The ONE decay rule for preview and export.

### 7. `retouch/state/RetouchState.kt` — strength transport (BUG-B)
- NEW `RetouchFaceState.decayed(scale)`: scales every strength map
  (skin/face/eyes/lips/body/makeup/hair/lighting + explicit look-intensity override); styles,
  colours and brush strokes untouched.

### 8. `composition/gpu/RetouchStage.kt` — wiring (BUG-B)
- Temporal smoothing default: `advanced["temporal"] ?: RetouchConfig.DEFAULT_TEMPORAL (0.5f)`
  (was 0f).
- `buildPlan(...)` now receives `serveScale` computed from the served meshes' age.

### 9. `retouch/video/RetouchFrameProcessor.kt` — decayed plan (BUG-B)
- `buildPlan` gained `serveScale`; the per-face state is `decayed(serveScale)` before engines
  read it. Scale 1 (paused frames, export blocking) = untouched behavior.

### 10. `retouch/core/RetouchCatalog.kt` — `RetouchConfig.DEFAULT_TEMPORAL = 0.5f` (BUG-B)

### 11. `retouch/mesh/ClipMeshTracker.kt` — degraded-label gate + seek (BUG-A/BUG-B)
- `convert` drops real meshes without eye AND mouth feature labels (logged) so the ring-carrying
  fallback engages — a hole-less mask can never reach the baker.
- NEW `override fun onSeek(clipId)`: clears the last-seen hold, the pending live request and the
  clip's identity slots.

### 12. `retouch/mesh/RetouchMeshTypes.kt` — `RetouchFaceSource.onSeek(clipId)` (default no-op)

### 13. `retouch/mesh/RetouchMeshSanitizer.kt` — `hasFeatureLabels` + `usableForRealMlOutput`
(geometry gate unchanged; the feature gate applies ONLY to real detector output — synthetic
mask-geometry fixtures unaffected; this placement was corrected during the round after
`RetouchMaskSpaceTest` proved the sanitizer-level gate wrong for boundary-ring fixtures).

### 14. `retouch/detection/RetouchDetection.kt` — `onSeek` passthrough (BUG-B)

### 15. `playback/VideoPlaybackEngine.kt` — seek wiring (BUG-B)
- `seekTo` and `stopScrubbing` call `RetouchDetection.onSeek(clipAt(target))` — a scrub never
  renders the pre-seek held mesh.

### 16. `preview/PreviewCompositor.kt` — playback prefetch (BUG-B)
- `renderFrame` kicks `RetouchDetection.requestAhead` for the next ~6 frames of the main clip
  (fire-and-forget, throttled 120ms/clip) so fresh meshes land before presentation.

### 17. `ahstudio/face/tracking/ClipFaceTracker.kt` — face cap 3 → 4 (parity with the mesh tracker)

### 18. `retouch/video/RetouchPlans.kt` — `rendersSkin` counts negative brightness (export-guard honesty)

### 19. `composition/gpu/GpuCompositionRenderer.kt` — procedural texture cache hash includes `colorArgb`
(colour-picker presets reused the previous colour's canvas for one cache generation).

### 20. `scripts/setup_toolchain.sh` (NEW, sandbox-only) — JDK+SDK restore helper; `scripts/run_test_chunk.sh` toolchain paths updated.

## Test changes

- NEW `retouch/video/RetouchServePolicyTest.kt` — 4 tests: fresh=1.0, monotonic decay,
  hold-edge=0.5, age semantics.
- NEW `retouch/render/SkinUniformClampTest.kt` — 4 tests: master-2 annihilation impossible,
  master-1 exact, strength ≤ 1, lookAmount scales.
- `SkinRetouchReferenceTest.kt` — NEW `flatFrameToneEvenCannotFloodSolidColor` (flat face:
  gallery tool peak ≤ 2 levels; the heaviest even-tone look bounded ≤ 8; chroma ratio bounded;
  corners byte-identical) and `texturedToneEvenStillCorrectsSmallScaleColourDeviations`
  (over-correction guard on the HF-scale blemish chroma); `everySkinPresetIsVisiblyMeasurableAtDeviceScale`
  tone_even floors re-baselined with justification (the old 17.8 WAS the flood);
  tone_even's region assertion retargeted to the honest correction target.
- `RetouchMeshSanitizerTest.kt` — fixture labels + NEW real-ML gate test.
- `RetouchDetectionFallbackTest.kt` — real-mesh fixture carries feature labels.
- `skin/SkinRetouchReference.kt` (test mirror) — toneEven replace-math, exposure gate, fine
  floor, uSmooth uniform clamp mirrored.
- `toolchain/verify/skin_look_reference.py` (python mirror) — same two math updates.

## Behavior changes (intentional, user-visible)

1. Skin presets no longer flood colour; smoothing always keeps ≥18% fine texture.
2. Master Strength >1 no longer pushes texture terms past their shader-safe ranges.
3. Tapping a skin look replaces gallery skin values (and vice versa) — no stacking.
4. During playback, a mask served from the hold window renders at decayed strength (fades
   instead of hanging off the face); paused/scrubbed/export frames unchanged.
5. Temporal smoothing is ON at 0.5 by default (Advanced slider still overrides).
6. Seeks never render pre-seek geometry; playback prefetches ahead.
