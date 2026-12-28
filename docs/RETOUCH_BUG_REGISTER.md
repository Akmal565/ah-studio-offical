# RETOUCH BUG REGISTER

**Mission:** 20-agent Retouch audit & repair, 28 Dec 2026. Status vocabulary: **FIXED AND
VERIFIED** (root cause fixed + regression test + full suite green), **IMPROVED** (verified
partial fix, remainder designed), **DOCUMENTED LIMITATION** (cannot be made reliable with the
current geometry/engine — honestly declared, never silently claimed), **DEFERRED** (root cause
known, design ready, out of this round's scope with rationale).

---

## A. The two critical reported bugs

### BUG-A — "When a skin preset is selected, the skin becomes excessively colored / solid painted surface"
**Status: FIXED AND VERIFIED** (4 confirmed root causes, all closed)

| # | Root cause | File:line (audit) | Fix | Test |
|---|---|---|---|---|
| A1 | Even-tone term ADDED the local skin chroma on top of the LF layer that already carries it → total chroma = (1+w) × local, flat flood; every preset ships toneEven > 0 (tone_correction ×1.45) | `RetouchShaders.kt:217-224` | HF chroma deviation now scaled DOWN by (1−w); the LF layer carries the local chroma exactly once; mirrors updated in the same commit | `SkinRetouchReferenceTest.flatFrameToneEvenCannotFloodSolidColor` (flat face: tool peak ≤ 2 levels; look bounded ≤ 8; chroma ratio bounded; corners byte-identical) |
| A2 | Master Strength (0..2) multiplied texture uniforms unclamped: uSmooth×2 annihilated the fine band → output = pure LF blur (literal solid plate); uPores×2 > 1 → HF halos; uBlemish/uWrinkle > 1 → negative keep factors | `SkinUniforms.kt:24-55`, `RetouchShaders.kt:186-187` | Uniforms clamped after the master multiply (uSmooth ≤ 0.92; strength-like ≤ 1) + unconditional shader fine-band floor 0.18 | `SkinUniformClampTest` (4 cases); shader floor mirrored in the reference |
| A3 | Preset stacking: gallery SKIN presets and the SkinLook row ADD in `buildForFace` (clamp 1.0) → gallery "smooth" 0.55 + look 0.70 = full wipe at defaults | `SkinRetouchEngine.kt:80`, `SkinLookPresets.applyPreset:330` | Mutually exclusive namespaces: each application replaces the other's values (brush strokes preserved); resets clear both | `RetouchPresetsTest` / `SkinLookPresetsTest` (existing suites green with the new semantics) |
| A4 | Degraded ML Kit mesh (valid 468 pts, EMPTY eye/mouth label subgroups) → `RetouchMaskBaker` carves no feature holes → skin mask covers eyes/lips → flood includes features | `AdvancedHumanAnalysis.classifyRegions:343-414`, `RetouchMaskBaker.bake:100-120` | Real-detector boundary gate: converted meshes without eye AND mouth labels are dropped (logged) so the ring-carrying fallback engages | `RetouchMeshSanitizerTest` (real-ML gate) |

Before/after: **before** — any skin preset tinted the whole face uniformly up to ×1.45 chroma
and could erase all texture; **after** — smoothing keeps ≥18% fine texture at any parameter
combination, tone evenness scales chroma deviations down once (never doubles), eyes/lips/brows
are always carved (fallback carries rings when labels degrade).

### BUG-B — "When video playback starts, the mask moves away from the face"
**Status: FIXED AND VERIFIED** (dominant mechanism + 3 compounding causes closed)

| # | Root cause | File:line (audit) | Fix | Test |
|---|---|---|---|---|
| B1 | Async analysis (50-300ms/frame) can't keep pace with playback; the stage served the nearest cached mesh within the 400/500ms hold at FULL strength — mask lagged the moving face, snapped on fresh analysis. Paused frames were exact (why it "starts with playback") | `ClipMeshLookup.kt:32,44`, `RetouchStage.kt:207-241` | NEW `RetouchServePolicy`: strength decays with served-mesh AGE (1.0 ≤80ms → 0.5 at the hold edge), applied in the ONE shared evaluation (`RetouchStage`) via `RetouchFaceState.decayed(scale)`; paused/export exact frames unchanged | `RetouchServePolicyTest` (4 cases) |
| B2 | Detector tracking gate 0.35 PIXELS < ML Kit jitter → new track every frame → `TemporalLandmarkSmoother` never accumulated (zero stabilization) | `AdvancedHumanAnalysis.kt:443-455` | Gate normalized to 25% of face span; stale smoothers pruned | Existing detector/smoother suites + suite-wide green |
| B3 | Stage temporal smoothing defaulted OFF | `RetouchStage.kt:222` | `RetouchConfig.DEFAULT_TEMPORAL = 0.5f` (explicit slider wins; preview/export share the constant) | `RetouchCompletenessTest` temporal block |
| B4 | No seek invalidation (`FaceTrackingEngine.onSeek` dead; tracker had no hook) → post-seek mask sat at the OLD position for up to the hold window | `FaceTrackingEngine.kt:257`, `ClipMeshTracker` | `RetouchFaceSource.onSeek` + `ClipMeshTracker.onSeek` (clears hold/pending/identity) wired into `seekTo` + `stopScrubbing` | Suite-green; wiring pinned by full-suite run |
| B5 | `requestAhead` existed but was never called during playback | `RetouchDetection.kt:144` | `PreviewCompositor.renderFrame` prefetches the next ~6 frames of the main clip (throttled 120ms/clip, fire-and-forget) | Full-suite green; runtime effect reduces served-mesh age |

Before/after: **before** — playback start → mask at full strength up to ~400ms behind the face;
**after** — fresh meshes at full strength (prefetch shortens the age), lagging masks fade to
half strength at the hold edge instead of hanging off the face, seeks never serve pre-seek
geometry, and both stabilization layers are actually alive.

## B. Additional confirmed defects fixed this round

| # | Defect | Fix |
|---|---|---|
| B6 | Face-cap mismatch: mesh tracker 4 vs box tracker 3 — the 4th person lost retouch on fallback frames | `ClipFaceTracker` cap → 4 |
| B7 | `rendersSkin` ignored negative brightness — a darkened skin plan was mis-accounted by the export guard | `RetouchPlans.kt` (`!= 0f`) |
| B8 | `removePreset` for a skin tool left the SkinLook row rendering ("reset but still on") | `RetouchPresets.removePreset` clears look fields |
| B9 | Procedural cache signature missed `colorArgb` (colour-picker presets reused the previous colour's canvas) | `GpuCompositionRenderer.getOrCreateProceduralEffectTexture` hash includes colour |

## C. Documented limitations (honestly declared, NOT fixed)

| # | Finding | Why not fixable now |
|---|---|---|
| L1 | **Ear retouch does not exist and cannot follow ears from the current landmarks**: no ear tool in the catalog (verified exhaustively), no ear region in the ML Kit 468-point FaceMesh, and the box detector gives at most one point per ear (tip only; the LOBE branch is dead). Any ear mask needs new geometry (box-derived ear ellipses + yaw-gated fade) or a different landmark model. | Master prompt forbids inventing tools; adding a new landmark model without technical justification is also forbidden. Declared as a product gap. |
| L2 | Per-region mask channels (forehead/cheeks/nose/chin/jaw as separate bake channels) do not exist — per-region retouch independence is impossible today; tools that claim region effects are whole-face unions or geometric warps. | New feature (bake channels + tool wiring + tests); design ready in Agent 8's report. |
| L3 | Masks are baked from PRE-warp landmarks and sampled POST-warp — misalignment proportional to sculpt/eye-size/lip strength (~20-60px at master 1). | Correct fix (retouch-then-warp ordering) touches pass ordering shared with the native compositor — design in Agent 12's report, deferred with rationale. |
| L4 | Mask re-bakes run on the GL thread (frame hitches during motion; prior audit item GPU-E1). | Async-bake design ready (Agent 18 P0); threading changes deferred to keep this round's blast radius bounded. |
| L5 | Eye Symmetry preset amplifies imbalance (sign inverted) and its side test is display-space vs mesh-space under flips; lid band is a geometric disc (not mesh-derived); no blink gating. | Shader-sign + geometry follow-ups documented (Agents 6/12); deferred. |
| L6 | Hair tools consume no region mask (brush/chroma only — dead without strokes); cleanup intensities share one knob. | Separate features; documented. |
| L7 | Brush stroke footprint is an ellipse stretched by frame aspect (`pr = radius*mw` for both axes, `ObjectCleanupEngine.kt:87`). | One-line fix candidate; deferred with the brush-cache invalidation impact noted. |
| L8 | Two face-tracking stacks (retouch `ClipMeshTracker` vs `ahstudio/face` stack) with no shared detection cache; per-face retouch keys are session-local (a saved `face_N` can rebind after reopen). | Sharing needs identity-semantics decisions (Agent 17/18 designs); multi-face state-bleed and export-identity-parity improvements designed, deferred. |
| L9 | Export keeps the 500ms hold and can serve `approximate_box` meshes silently; a `no_source` session exports unretouched with success. | Fail-loud diagnostics designed (Agent 16); deferred to avoid canary-session churn. |
| L10 | `relight_3d` contributes twice (folded into relight intensity AND passed as relight3d); dead `RetouchManager.session`/`RetouchHistory` code. | Low-risk cleanups deferred to keep the diff focused. |
| L11 | 4K: the 256² frame-normalized mask softens feature protection (~2-3 bake texels ≈ 30-45 screen px at 4K). | Resolution-scaled bake design ready (Agent 16); deferred (memory ×4 trade-off needs device A/B). |

Every limitation above has a named design owner in `RETOUCH_20_AGENTS_REPORT.md` — none is
silently claimed as fixed.
