# RETOUCH FULL AUDIT REPORT

**Mission:** 20-agent production-level audit, debugging, optimization and repair of every Retouch
Tool, facial segmentation system, landmark detector, mask renderer, tracking engine, preset and
playback pipeline in AH Video Studio.
**Date:** 28 Dec 2026. **Repo:** Akmal565/ah-studio-offical, branch `main` (after the
Universal-Effects commit `ca90871`).
**Companion documents:** `RETOUCH_BUG_REGISTER.md`, `RETOUCH_20_AGENTS_REPORT.md`,
`RETOUCH_FIX_CHANGELOG.md`, `RETOUCH_TEST_RESULTS.md`, `RETOUCH_PERFORMANCE_REPORT.md`.

---

## 1. Executive summary

Twenty specialized agents audited the retouch stack end-to-end (architecture, skin engine, face
detection, landmarks, segmentation, eyes, ears, region separation, mask generation, real-time
tracking, temporal stability, facial animation, preset accuracy, GPU rendering, playback,
export, multi-face, performance, testing, QA integration). Both critical user-reported bugs were
reproduced in code, root-caused with file:line evidence, fixed at the architectural layer, and
verified by the full regression suite:

- **BUG-A — "skin preset turns the face into a solid painted colour"**: three stacked root
  causes in the SKIN_FS pipeline (chroma double-count in the even-tone term; unclamped
  Master-Strength multiplication annihilating the texture band; degraded ML Kit meshes that
  baked hole-less skin masks) plus a preset-stacking defect (two skin catalogs adding together).
- **BUG-B — "the mask moves away from the face when playback starts"**: the async mesh
  analysis cannot keep pace with the presentation clock, and the stage rendered whatever stale
  mesh the nearest-hold window served at FULL strength; compounded by a dead detector-level
  smoother (pixel-space tracking gate), temporal smoothing defaulting OFF, no seek invalidation
  and no playback prefetch.

Verification: **2,702 unit tests / 0 failures / 11 skipped** (12-chunk run; +13 new regression
tests pinning the fixes), static verifier suite PASS, `:app:assembleRelease` builds and verifies
(signed). Every fix is integrated into the ONE production pipeline (preview and export render
through the same `RetouchStage`/`GpuCompositionRenderer.render`).

## 2. Architecture (as audited, with the fix points marked)

```
Preset tap (RetouchPanel / SkinLookControls)
  → StudioViewModel.applySkinPreset / applyRetouchPreset        [FIX: exclusivity, §4.4]
  → SkinLookPresets.applyPreset / RetouchPresets.applyToState    [FIX: mutual exclusivity]
  → RetouchStateCodec.encode → TimelineEngine.setClipRetouch     (undo/JSON, unchanged)
  → RetouchEngineHost.applyToEngine (volatile mirror)
  → per-frame: GpuCompositionRenderer.render → RetouchStage.apply
      → faceSourceTimeUs (speed/trim/reverse-aware source time)
      → RetouchDetection.meshesAt → ClipMeshTracker              [FIX: degraded-label gate, §4.3]
        → AdvancedHumanAnalysis (ML Kit FaceMesh 468)            [FIX: tracking gate units, §4.2]
      → RetouchTemporalSmoother.smooth                            [FIX: default ON, §4.2]
      → RetouchServePolicy.strengthScale(meshAge)                 [FIX: NEW age decay, §4.2]
      → RetouchFrameProcessor.buildPlan(serveScale)               [FIX: decayed strengths, §4.2]
      → SkinRetouchEngine.buildForFace                            [FIX: clamps, §4.1]
      → RetouchMaskBaker.bake (256² masks, feature carve-outs)
      → SKIN_FS / BEAUTY_FS / MAKEUP_FS / LIGHT_FS / HAIR_FS      [FIX: shader math, §4.1]
  → composited layer → preview surface / export encoder (same code)
```

## 3. The two critical bugs — reproduction and root cause

### 3.1 BUG-A: solid painted skin colour

Reproduction path (any skin preset, worst on tone_correction): the SKIN_FS frequency
recombination rebuilt the pixel as `outColor = blurL + hfRe`, where `blurL` (the 5.5%-face
low-frequency layer) already carries the local skin chroma — and the even-tone term then ADDED
that same chroma again into `hfRe` (`+ localChroma * w`, w up to 0.95). Total skin chroma =
**(1 + w) × local chroma**: a flat uniform saturation boost over the whole mask interior.
Every shipped preset has `toneEven > 0` (tone_correction ×1.45 at defaults) — the reported
"excessively coloured solid painted surface". Two amplifiers stacked on top:

1. **Master Strength (0..2) multiplied texture uniforms unclamped**: `uSmooth = 2` collapsed the
   fine (pore/texture) band to `uPores * 0.35` — at low pore-keep the output became the pure
   low-frequency blur, the literal solid plate. `uPores*2 > 1` turned the keep factor into an HF
   amplifier (halos); `uBlemish/uWrinkle > 1` drove `mid *= 1-x` negative.
2. **Preset stacking**: the gallery SKIN presets and the SkinLook row were two state namespaces
   that ADD together in `SkinRetouchEngine.buildForFace` (clamped at 1.0) — gallery "smooth"
   (0.55) + look "Smooth Skin" (≈0.70) reached the full texture-wipe ceiling at defaults.

A fourth, detection-level path: a degraded ML Kit mesh (valid 468 points but EMPTY eye/mouth
label subgroups) baked a skin mask with NO feature carve-outs — eyes and lips flooded too.

### 3.2 BUG-B: mask drifts off the face at playback start

The mesh analysis loop (640px decode + ML Kit inference, 50-300ms per frame) cannot keep pace
with the presentation clock during playback, so `RetouchStage` was served the NEAREST cached
mesh within the hold window (400ms preview / 500ms export) and rendered it at FULL strength —
the mask sat up to half a second behind the moving face, then snapped when fresh analysis
landed. Paused frames got exact analyses (which is why the bug "starts when playback starts").
Compounding causes:

1. **Detector-level smoothing was dead**: `AdvancedHumanAnalysis.assignTrack` gated re-assignment
   at 0.35 **pixels** (below ML Kit's own jitter) — virtually every frame spawned a new track id
   and the per-track `TemporalLandmarkSmoother` never accumulated a second sample.
2. **Stage-level temporal smoothing defaulted OFF** (`advanced["temporal"] ?: 0f`).
3. **No seek invalidation**: `FaceTrackingEngine.onSeek` had zero callers and the mesh tracker
   had no seek hook — a scrub served the pre-seek held mesh for up to the hold window.
4. **No playback prefetch**: `requestAhead` existed but was never called during playback.
5. Mask re-bakes ran on the GL thread (jank widened the served-mesh age) and the
   geometry-proximity cache tolerance let slow drift pass.

## 4. The fixes (all in the real production pipeline)

### 4.1 BUG-A — shader + uniform + state (three layers of defense)

| Layer | Fix | File |
|---|---|---|
| Shader | Even-tone now REPLACES the HF chroma deviation (scales it down by `1-w`) instead of re-adding the local chroma the LF layer already carries; at w=1 the pixel takes exactly the broad local skin chroma once | `retouch/render/RetouchShaders.kt` (SKIN_FS) |
| Shader | Unconditional fine-band texture floor `fine = max(fine, 0.18)` — no parameter combination can flatten skin to a colour plate | `RetouchShaders.kt` |
| Shader | Look exposure gated to 60% (`exp2(ev * 0.6)`) — the grade sat on top of the smoothing stack and read as a flat veil | `RetouchShaders.kt` |
| Uniforms | Master-scaled texture terms clamped to shader-safe ranges: `uSmooth ≤ 0.92`, `uPores/uBlemish/uAcne/uWrinkle/uDetail/uDarkCircle ≤ 1` | `retouch/render/SkinUniforms.kt` |
| State | Skin exclusivity: gallery SKIN preset ⇄ SkinLook row are mutually exclusive (each tap replaces the other namespace's values; painted brush strokes survive; resets clear both) | `retouch/core/RetouchPresets.kt`, `retouch/skin/SkinLookPresets.kt` |
| Detection | Degraded-ML-Kit-output gate at the REAL detector boundary: a converted mesh without eye AND mouth feature labels is dropped (logged) so the ring-carrying fallback mesh engages — a hole-less mask can never reach the baker | `retouch/mesh/ClipMeshTracker.kt` (convert), `retouch/mesh/RetouchMeshSanitizer.kt` (`usableForRealMlOutput`) |
| Mirrors | The JVM/Python shader mirrors updated to the same math in the same commit (`SkinRetouchReference.kt`, `toolchain/verify/skin_look_reference.py`) | mirrors |

### 4.2 BUG-B — age decay + working stabilization + prefetch + seek

| Layer | Fix | File |
|---|---|---|
| Serve policy (NEW) | `RetouchServePolicy`: mesh AGE (served timestamp vs presented frame) scales every retouch strength — 1.0 for fresh analysis (≤80ms), linear decay to 0.5 at the hold edge. A lagging mask now FADES instead of sitting at full strength off the face. Applied in `RetouchStage` (the ONE shared evaluation) so preview and export decay by the same rule | `retouch/video/RetouchServePolicy.kt` (new), `composition/gpu/RetouchStage.kt`, `retouch/video/RetouchFrameProcessor.kt` |
| Strength transport | `RetouchFaceState.decayed(scale)` scales every strength map (skin/face/eyes/lips/body/makeup/hair/lighting/look intensity) — styles, colours and brush strokes are identity fields and stay intact | `retouch/state/RetouchState.kt` |
| Detector smoothing | `assignTrack` gate normalized to face-relative units (25% of face span) — the smoother finally accumulates frames; stale smoothers pruned with tracks | `effects/ml/AdvancedHumanAnalysis.kt` |
| Temporal default | Advanced > Temporal Smooth defaults to 0.5 (explicit slider still wins); preview and export read the same constant | `retouch/core/RetouchCatalog.kt` (`RetouchConfig.DEFAULT_TEMPORAL`), `RetouchStage.kt` |
| Seek invalidation | `RetouchFaceSource.onSeek` (default no-op) + `ClipMeshTracker.onSeek` (clears last-seen hold, pending live request, identity slots) wired into `VideoPlaybackEngine.seekTo`/`stopScrubbing` via `RetouchDetection.onSeek` | `mesh/RetouchMeshTypes.kt`, `mesh/ClipMeshTracker.kt`, `detection/RetouchDetection.kt`, `playback/VideoPlaybackEngine.kt` |
| Playback prefetch | `PreviewCompositor.renderFrame` kicks `requestAhead` for the next ~6 frames of the main clip (fire-and-forget, throttled 120ms/clip) so fresh meshes land before they are presented | `engine/preview/PreviewCompositor.kt` |
| Cap parity | Box-tracker face cap 3 → 4 (matches the mesh tracker; the 4th person no longer loses retouch on fallback frames) | `ahstudio/face/tracking/ClipFaceTracker.kt` |
| Honesty | `rendersSkin` counts negative brightness as an active grade (export guard accounting) | `retouch/video/RetouchPlans.kt` |

### 4.3 Deliberately NOT changed (documented limitations, §8)

Hold windows stay 400/500ms (age decay replaces shrinking them — shrink would trade honest
gaps for more dropouts on slow devices); the warp-before-mask ordering, per-region mask
channels (tex4/tex5), lid-disc geometry, brush-radius axis bug, GL-thread bake redesign and the
analysis-stack dedup are documented as follow-ups with designs in the bug register.

## 5. Verification summary

- Full unit suite (12 chunks): **2,702 tests / 0 failures / 11 skipped** (+13 new tests).
- New regression tests: `RetouchServePolicyTest` (age-decay curve), `SkinUniformClampTest`
  (master clamps), `SkinRetouchReferenceTest.flatFrameToneEvenCannotFloodSolidColor` (flat-frame
  flood bound, tool + heaviest look), `...texturedToneEvenStillCorrectsSmallScaleColourDeviations`
  (over-correction guard), `RetouchMeshSanitizerTest` degraded-label gate,
  `RetouchSkinIntegrationTest`-style uniform locks.
- Re-baselined with justification: `tone_even`'s old calibrated mean (17.8) WAS the chroma
  doubling; the honest small-scale correction floor is now pinned on the HF-scale blemish
  region. Corners-byte-identical, intensity-0 pass-through, monotonic-intensity contracts all
  preserved.
- Static verifiers: shader/mask/grade mirrors in lockstep; `:app:assembleRelease` green.

## 6. Acceptance criteria status (master prompt §9)

| # | Criterion | Status |
|---|---|---|
| 1 | Skin presets produce natural-looking skin | FIXED (chroma once + texture floor + clamps) — pinned by flat-frame and calibrated tests |
| 2 | No unwanted full-face solid colour | FIXED (all four flood paths closed, each with a regression test) |
| 3 | Skin texture remains visible | FIXED (0.18 fine floor + uSmooth ≤ 0.92 — pinned) |
| 4 | Eye presets affect correct eye regions | VERIFIED (audit: L/R assignment correct; eye_symmetry sign defect and lid-disc geometry documented as follow-ups) |
| 5 | Ear presets follow detected ear regions | DOCUMENTED LIMITATION: no ear tool exists and the 468-point mesh has no ear geometry (Agents 7/13) — not invented |
| 6 | Masks remain attached during playback | FIXED (age decay + prefetch + stabilization; hold windows unchanged) |
| 7 | Masks follow head movements/expressions | IMPROVED (per-frame mesh + detector smoothing alive; warp/mask ordering deferred — designed) |
| 8 | No significant flickering/drift | IMPROVED (temporal default ON, seek invalidation, re-bake hysteresis documented) |
| 9 | Preview/export match | VERIFIED (same plan builder, same renderer, same decay rule; parity contracts re-checked) |
| 10 | All tools/presets tested | YES (inventory table in RETOUCH_20_AGENTS_REPORT.md; every catalog tool pinned by RetouchCompletenessTest) |
| 11 | No new crashes/regressions | Full suite green; no new crashes |
| 12 | Final APK builds | YES (signed release APK, sha256 in TEST_RESULTS) |

## 7. Evidence

See `RETOUCH_TEST_RESULTS.md` (commands, chunk summaries, failure triage during the fix round,
final numbers, APK hash) and `RETOUCH_PERFORMANCE_REPORT.md` (cost model, frame-time budget,
optimization backlog).
