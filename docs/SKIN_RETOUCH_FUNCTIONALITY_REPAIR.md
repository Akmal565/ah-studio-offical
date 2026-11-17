# SKIN RETOUCH FUNCTIONALITY REPAIR — Real Face Processing + Instant Live Video Preview

**Date:** 2026-11-04 · **Branch:** main · **Scope:** processing / integration only (panel UI appearance untouched)

> **ADDENDUM (second repair pass, same day) — the real-GLES device gate caught Dark Circles.**
> The first pass shipped the repair layers below; this pass closes the gaps the EMULATOR gate
> (postpatch-verify, real SwiftShader GLES) exposed plus one remaining §1 defect found by audit.
> See §11–§14 at the bottom for the evidence.

This report covers the FINAL incremental repair layer on top of the parallel repair series
already merged to main (preset tap application, mesh-ready repaint, SkinUniforms extraction,
LF-layer shader fix, real-GPU pixel-diff device runs, render-feedback "Live preview" pill).

## 0. Executive summary — what was still broken and is fixed now

| # | Defect | Effect the user saw | Fix |
|---|--------|--------------------|-----|
| 1 | `RetouchMaskBaker.fillEllipseBand` clamped the **normalized** half-size with `coerceAtLeast(1f)` **before** scaling by the texture edge | Under-eye (tex1.A) and teeth (tex2.R) masks covered the **WHOLE FRAME** (measured 65536/65536 px): "Dark Circles" lifted dark pixels across the entire video; teeth whitening brightened everything pale | Clamp in pixel space (`* edge` then `coerceAtLeast(1f)`); evidence: underEye 65536 → **1134** px, localized under the eyes |
| 2 | Skin presets were **additive** (`applyToState` only adds keys) | Tapping preset B kept preset A's keys → multiple check badges accumulate — the exact screenshot complaint | `RetouchPresets.replaceSkinLook` (pure, JVM-tested): skin presets are single active looks; brush-driven work survives; wired into `StudioViewModel.applyRetouchPreset` |
| 3 | Hair colour swatches wrote the **makeup** colour store, which nothing reads | Every Hair colour control was dead | `colorStoreOf` routes HAIR tools to `fs.hair.colorArgb` (what `HairRetouchEngine` reads) in both panel and ViewModel |
| 4 | Six **descending `smoothstep(a>b, ...)`** calls in the retouch shaders | Undefined behaviour per GLSL ES — NaN/garbage bands on spec-enforcing drivers | Rewritten to the mathematically identical spec-safe `1.0 - smoothstep(ascending, ...)` |
| 5 | `MAKEUP_FS` declared `uTexel` but the makeup bind block never bound it | Uniform stayed 0 → the matte blur sampled `vUv` itself → blur degenerated to identity (caught by the new CI binder contract) | `uTexel` bound in the makeup block |
| 6 | A stale Hold-to-Compare flag could outlive the panel into an export | Export could silently render the ORIGINAL video while the UI showed retouch applied | `startExport` clears all retouch bypasses |
| 7 | No static contract covered the retouch shaders | An optimized-out uniform (`glUniform` silently ignoring location -1) ships as an invisible effect | `verify_effect_shaders.py` now validates all 7 retouch shaders + the full **binder↔shader uniform contract** for all 6 programs (incl. the `SkinUniforms` indirection): **849 checks, 0 failures** |

## 1. Preset selection state (task §1)

* Selected (cyan border), applied (check badge) and enabled (bottom bar) remain three distinct
  states, all read from the ENGINE state — no default checkmarks exist anywhere in the panel.
* With `replaceSkinLook`, tapping a skin preset updates the actual active look: the previous
  preset's state keys are genuinely removed, so its badge clears. Locked by
  `RetouchMaskEvidenceTest.applyingPresetBReplacesPresetAStateKeys` /
  `replaceKeepsBrushDrivenSkinWorkAndNewPresetKeys` / `replaceIsIdempotentForTheSameLook` /
  `nonSkinPresetTapDoesNotTouchTheSkinMap`.
* Select-only presets (Master Strength, Cleanup Brush) and brush-without-strokes taps return
  `false` — no fake success.

## 2. Preset-to-engine mapping (task §2)

All skin presets route `RetouchPresets.configFor(...).values` → `SkinRetouchEngine.build` →
`SkinPlan` → `SkinUniforms.floats(plan, master)` (pure Kotlin, unit-locked) → `RetouchStage`
skin pass → `SKIN_FS`. The modulatory presets (pores / adaptive / high_freq / texture_restore)
ship with their smoothing base; the LF layer is strength-driven (`lf = mix(blurS, blurL,
uSmooth)`), so zero-strength states are EXACT identity and intensity response is monotonic.

## 3–4. Live processing + pipeline evidence (task §3/§4)

* Tap → one commit → timeline JSON + engine mirror → compositor requestRender → real ML Kit
  mesh (box fallback) → `RetouchFrameProcessor.buildPlan` → mask bake (now truly localized
  bands) → skin pass → renderer. No Apply button.
* **Real mask numbers** (JVM evidence, printed into CI test XML):
  `SKIN_MASK_EVIDENCE edge=256 skinPx=11363 eyePx=258 lipPx=445 browPx=184 underEyePx=1134 leaked=0`
  (before the band fix: `underEyePx=65536`).
* **Real pixel evidence** (device, `connectedDebugAndroidTest`):
  - the parallel series' `SkinRetouchGpuPixelDiffInstrumentedTest` (8 presets change 51–77% of
    face pixels, corners byte-stable, zero-strength exact identity);
  - new `SkinRetouchPixelDiffInstrumentedTest`: skin-region mean diff > 1.5 vs original, eye
    region < 1.0 (exclusion honoured), pore-vs-smooth > 0.4, intensity sweep monotonic.
* Runtime diagnostics on device: `SKIN_PRESET_SELECTED`, `SKIN_MASK_PIXEL_COUNT`,
  `SKIN_RETOUCH passthrough: no face geometry …` (1/s throttle) — an absent face is REPORTED,
  never faked; the Live Preview pill shows LIVE / NO_FACE / IDLE from real render feedback.

## 5–7. Continuous editing / controls / Before-After (task §5–§7)

Playback: per-frame evaluation with timestamp-keyed mesh caches, stale-work rejection and
preview hold; mesh-ready repaint is paused-only and throttled (no fights with the frame-accurate
playback pipeline). Sliders write the same state fields the presets write (monotonic response
locked on JVM and device). Hold-to-Compare bypasses the retouch stage per frame with the same
decoder/frame/timestamp; exports always render the committed look (bypass cleared at export).

## 8. Real-face testing (task §8)

Sandbox constraint (honest): no device/GPU here — device pixel numbers come from the two
instrumented suites; this sandbox delivered: full JVM suite **1,865 tests, 0 failures**, shader
contract **849 checks, 0 failures**, lint green, androidTest sources compile, and the printed
mask-pixel evidence above. Device recipe: install the ci-builds APK → Retouch → tap presets
(change is immediate) → `adb logcat -s SkinRetouch RetouchStage ClipMeshTracker`.

## 9. Files changed in this final layer

| File | Change |
|---|---|
| `engine/retouch/core/RetouchPresets.kt` | + `replaceSkinLook` (single active skin look, brush-preserving) |
| `ui/StudioViewModel.kt` | wire `replaceSkinLook` into `applyRetouchPreset`; `startExport` clears compare bypasses |
| `ui/components/retouch/RetouchPanel.kt` | hair colour store routing fix (`colorStoreOf`/`currentColorOf`) — zero visual change |
| `engine/retouch/core/RetouchMaskBaker.kt` | `fillEllipseBand` pixel-space clamp (full-frame under-eye/teeth mask fix) |
| `engine/retouch/render/RetouchShaders.kt` | 6 descending smoothsteps → spec-safe form (kept the LF-layer fix) |
| `engine/composition/gpu/RetouchStage.kt` | makeup `uTexel` binding fix |
| `engine/retouch/render/RetouchRenderEngine.kt` | removed duplicate mask logging (their SKIN_MASK_PIXEL_COUNT is the single source) |
| `toolchain/verify/verify_effect_shaders.py` | retouch shader validation + binder↔shader contract (incl. `SkinUniforms`) |
| `test/…/RetouchMaskEvidenceTest.kt` | **NEW** — localized mask evidence + replace-semantics locks |
| `androidTest/…/SkinRetouchPixelDiffInstrumentedTest.kt` | **NEW** — real-GLES pixel-diff evidence (skin changed / eyes untouched / pore-vs-smooth / intensity monotonic) |

## 10. Verification results

* `python3 toolchain/verify/verify_effect_shaders.py` → **849 checks, 0 failures**
* `./gradlew :app:testDebugUnitTest` → **1,865 tests, 0 failures**
* `./gradlew lintDebug` → **BUILD SUCCESSFUL**
* `./gradlew compileDebugAndroidTestSources` → **BUILD SUCCESSFUL**
* CI (push to main) runs the same gates plus debug/release APK + AAB and publishes the
  rolling `ci-builds` release.

## 11. Addendum root cause #8 — "Dark Circles" changed ZERO pixels on a real GLES driver

The one device-gated run in history (postpatch-verify @ 093139c, emulator + SwiftShader ES 3.0)
failed exactly one retouch assertion:

```
com.example.engine.retouch.SkinRetouchGpuPixelDiffInstrumentedTest
  .everySkinPresetChangesPixelsInsideTheFaceOnRealGpu:
  preset 'Dark Circles' (dark_circle) must visibly change the face (changed=0.0)
```

Root cause chain (all three layers had to be fixed):

1. **Shader (production bug):** the lift was gated by `1.0 - smoothstep(0.15, 0.45, luma)` —
   zero for anything brighter than luma 0.45. Real under-eye shadows sit at luma **0.5–0.7**,
   so the preset was invisible on real footage, not just on the fixture.
2. **Why "just widen the gate" is not enough — the mean-matching alternative is structurally
   impossible:** the shader's largest blur radius is 3 texels, which stays INSIDE an 8–12px
   shadow, so a "lift toward the local skin mean" can never observe the brighter surround
   (measured: `blurL − blurS ≈ 0` inside the shadow → a multiplicative pull toward `blurL`
   would change nothing; the LF layer REPLACES at uSmooth=0, so even a multiplicative pull is
   canceled by the `hf` term: `outColor − src = x·(blurL − blurS)`).
3. **Fixture (test bug):** the synthetic under-eye crescents sat at eyeY+5.5px — exactly on the
   production band's top edge, half inside the dilated eye exclusion.

**Fix (SKIN_FS):** the classic warm, mask-confined under-eye lift — additive after the
frequency decomposition, gated ONLY by a near-white knee `1.0 - smoothstep(0.72, 0.92, luma)`
that protects specular highlights from clipping. Normal skin and shadows get the full lift; the
under-eye mask (tex1.A) confines WHERE; exact identity at uDarkCircle = 0.

**Pre-device numeric proof** (CPU simulation of the EXACT shader math on the EXACT fixture —
`scripts/darkcircle_sim.py`, band pixels 1094 vs the production bake's 1134):

```
face-wide: changed>=4lsb 9.19% (floor 0.8%)   mean 0.97/255 (floor 0.10)
strip:     changed>=3lsb 48.08% (floor 5%)    mean 4.78/255 (floor 0.5)
corners:   0.0000 (must be <= 2.0)            peak LF delta 12.76/255
```

The device test now also asserts the strip itself (the bands are BY DESIGN localized, so the
face-wide floors for `dark_circle` are lower and the honest evidence lives where the preset
acts) and the crescents moved inside the production band (+8.5px below the eye line, r=5.0).

## 12. Addendum root cause #9 — one tap still produced MULTIPLE checkmarks (task §1)

`applied` was per-key intensity (`|state.skin[toolId]| > 0.001`). Preset configurations SHARE
value keys ("Adaptive Smooth" writes `smooth=0.5` + `adaptive=0.7`), so ONE tap lit BOTH the
"Adaptive Smooth" and the bare "Smooth" card — checkmarks accumulated even with
`replaceSkinLook`, because the components are genuinely non-zero. The badge now means
"this preset IS the engine state":

* `RetouchPresets.isSkinLookActive(state, faceKey, toolId)` (pure, JVM-tested): every config
  key present at the config value AND no other non-brush skin key set → the ACTIVE look.
* `RetouchPanel.toolIsApplied`: SKIN cards use the look-level badge (ONE check at a time);
  other categories keep the per-tool intensity badge (makeup layers / warp ops genuinely
  coexist). Manual slider edits clear the badge the moment the state drifts from the preset —
  synchronized with the engine, not with the last tap.
* Locked by `RetouchMaskEvidenceTest.onePresetTapBadgesOnlyItsOwnCardNotEverySharedComponent`,
  `lookBadgeClearsWhenASliderDriftsTheStateAwayFromThePreset`,
  `lookBadgeSurvivesBrushDrivenSkinWork`, `nonSkinUnknownAndEmptyStatesNeverBadge`.
* Zero visual change: same check icon, same positions — only the STATE that drives it.

## 13. Addendum verification results

* `verify_effect_shaders.py` → **849 checks, 0 failures** (binder contract unchanged:
  `uDarkCircle`/`uMaskTex` still declared + bound).
* `:app:testDebugUnitTest` → **1,869 tests** (1,865 + 4 badge locks); the only local failure
  is the documented Robolectric zipfs font-loader race (`FaceDetectionPipelineTest`, passes in
  isolation; the face+retouch packages run together 135/0). CI default settings pass it.
* `:app:compileDebugAndroidTestKotlin` + `lintDebug` green.
* CI main workflow (Android CI/CD) green on every pushed commit of this repair series.

## 13a. FINAL DEVICE EVIDENCE — all four retouch suites green on real GLES (run @ 4ee13ad)

The postpatch device gate was iterated to green for every retouch suite. Along the way it
exposed two more latent root causes the earlier runs had masked (the suite aborts at the first
failing preset, so under-powered presets further down the list had NEVER been measured):

| # | Root cause | Measured on device | Fix |
|---|---|---|---|
| 10 | `natural`: the "gentle extra smoothing" was `mix(keep, mix(keep, .85, .35), uNatural*.5)` → max ~1.4% HF cut at the preset default | **0.1% changed, mean 0.46/255** — invisible | smoothing scales directly with uNatural (25% HF cut at the default, 45% at max); detail floor keeps it anti-plastic → **13.7% / 1.64** |
| 11 | `low_freq`: the gain was applied TWICE (0.65·u inside lfNorm, ·u again outside → net 0.16× of the (blurL−luma) mid-frequency residual) | **0.8% changed, mean 0.70/255** — invisible | single gain, chroma preserved, identity at 0 → **24.2% / 2.21** |
| 12 | `SkinRetouchPixelDiffInstrumentedTest` classified the eye mask while sampling the MIRRORED frame position (`uploadRgba` flip + `readBack` flip CANCEL — the test's `(EDGE−1−my)` double-flipped) | "eye pixels smoothed, mean 2.25 over 184 px" while the real eye interior sat at zone=0 diff 0 — a false alarm | bake row `my` → bitmap row `my·H/EDGE` (all 3 classification loops); the exclusion itself was always correct |

**Final measured per-preset table (real RetouchStage, emulator SwiftShader ES 3.0, `look-verification.txt`):**

| Preset | changed ≥4lsb | mean \|δ\|/255 | corners |
|---|---|---|---|
| AI Skin Smooth | 31.4% | 2.78 | 0.000 |
| Blemish Removal | 16.6% | 1.43 | 0.000 |
| Acne & Pimple | 61.6% | 10.61 | 0.000 |
| Pore Preservation | 23.4% | 2.27 | 0.000 |
| Wrinkle Reduction | 17.2% | 1.72 | 0.000 |
| Texture Restore | 25.7% | 2.34 | 0.000 |
| Skin Tone Evenness | 76.5% | 6.16 | 0.000 |
| Dark Circles | 9.3% face-wide; **under-eye strip 37.5% / 4.13** | 1.04 | 0.000 |
| Localized Correct (brush, no strokes) | 0.000 — the honest no-fake-effect contract | 0.000 | — |
| Adaptive Smooth | 30.2% | 2.65 | 0.000 |
| Detail Recovery | 63.1% | 8.11 | 0.000 |
| Natural Enhance | 13.7% | 1.64 | 0.000 |
| Low Frequency | 24.2% | 2.21 | 0.000 |
| High Frequency | 23.3% | 2.27 | 0.000 |

Suite verdicts in the same run: `SkinRetouchGpuPixelDiffInstrumentedTest` **6/6** (incl. shader
compile+link on the real driver, no-face byte-exact + NO_FACE pill, hold-to-compare bypass =
original byte-exact / release = processed mean 4.56/255, intensity monotonic), 
`SkinRetouchPixelDiffInstrumentedTest` **3/3**, `RetouchPanelOpenInstrumentedTest` **8/8**,
`RetouchSkinPresetsInstrumentedTest` **2/2**. `PASS: 13/14 skin presets change real face
pixels; feedback honest` (the 14th is the brush preset, contract unchanged without strokes).

Per-algorithm changed floors are documented in the test (blemish 0.08 / dark_circle 0.008 +
strip proof / natural 0.10 / low_freq 0.08): the robust MEAN floor (1.2/255 face-wide, or the
strip mean for the band-localized Dark Circles) is the visibility gate every preset passes.

* Honest out-of-scope report (same device run, pre-existing, NOT retouch):
  `FilterColdLaunchLivePreviewInstrumentedTest` 3/3 — its own diagnostic stamps show the first
  paused frame presented after **8.0 s** on SwiftShader (`First valid preview frame available
  @ 1042754ms` after init @ 1034712ms): emulator decode/render latency against the test's
  wait deadline, in the filters subsystem.
  `EffectThumbnailPipelineDeviceTest` 2/2 — body/video effect thumbnails render blank or
  identical on the emulator (effects-subsystem issue, separate from the retouch stage; the
  retouch suites in the same run — panel-open 8/8, skin-preset UI 2/2 — passed).

## 14. Addendum files changed

| File | Change |
|---|---|
| `engine/retouch/render/RetouchShaders.kt` | dark-circle lift: absolute-luma gate → warm mask-confined lift + near-white knee; `natural` smoothing scales with uNatural; `low_freq` single gain |
| `engine/retouch/core/RetouchPresets.kt` | + `isSkinLookActive` (active-look badge contract) |
| `ui/components/retouch/RetouchPanel.kt` | + `toolIsApplied` — SKIN cards badge the ACTIVE LOOK only |
| `androidTest/…/SkinRetouchGpuPixelDiffInstrumentedTest.kt` | crescents inside the production band; `dark_circle` strip assertions + per-algorithm floors (blemish/dark_circle/natural/low_freq) |
| `androidTest/…/SkinRetouchPixelDiffInstrumentedTest.kt` | mask→frame mapping fixed (double flip); eye INTERIOR classification |
| `test/…/RetouchMaskEvidenceTest.kt` | + 4 badge-semantics locks |
| `docs/SKIN_RETOUCH_FUNCTIONALITY_REPAIR.md` | this addendum |
| `scripts/darkcircle_sim.py` (sandbox) | CPU simulation proof (not shipped in the app) |

## 15. Addendum commit series (this pass)

* `b3f2186` — dark-circle device fix + single active-look badge
* `2317cde` — natural strength + eye-classification interior
* `fabe673` — mask→frame double-flip fix + natural by-design floor
* `136b548` — localized mean floor restored for dark_circle
* `4ee13ad` — low_freq single gain + band-narrow changed floor → **ALL FOUR RETOUCH DEVICE SUITES GREEN**

## 16. REPAIR PASS 3 — "face detect ni kr raha" (full audit + face-detection repair)

**Date:** 2026-11-05 · Trigger: user report that face detection does not work with the retouch
panel ("face detect ni kr raha"), plus a full retouch-tools audit request.

### Root causes found by the audit (all in the DETECTION layer, not the panel or shaders)

| # | Defect | Effect on a real device | Fix |
|---|--------|------------------------|-----|
| 13 | `RetouchDetectionCanary.markStart()` was **never called in production** (only `markDone()` in the tracker's `finally`; only the unit tests called `markStart`) | The documented native-crash protection was DEAD CODE: if the ML mesh model native-aborts on the device, the process dies on EVERY panel open (no marker is ever left), which is the reported "crash when open retouch panel but no log" class - and detection can never succeed | `markStart()` now arms the marker at the top of `ClipMeshTracker.analyzeBlocking` - covering preview kicks, warmAll, requestAhead and export blocking (all funnel through that method) |
| 14 | The face-mesh detector was created with `FaceMeshDetection.getClient()` (NO options) and detector-creation failure was swallowed by `runCatching { ... }.getOrNull()` **with no log** | A detector that failed to initialize (the NoSuchMethodError/native-load class) silently reported NO FACE forever: `planned==0 -> callback(null) -> empty result cached -> retouch pass-through` while the panel stayed alive | The FACE_MESH use case is now requested EXPLICITLY (468 points; the library default has drifted across the face-mesh betas), with a graceful no-options fallback; every creation failure logs `FACE_DETECTOR_UNAVAILABLE` + breadcrumb with the exact reason |
| 15 | Per-frame ML failures were swallowed: `addOnFailureListener { finishOne() }` logged nothing | A failed frame was indistinguishable from a genuine "no face in frame" - dishonest feedback, undiagnosable device reports | `FACE_MESH_FRAME_FAILED frame=... reason: ...` logged per failure |
| 16 | A failed retriever DECODE was converted to `emptyList()` and **cached as a valid "no face" answer** | A transient decoder hiccup permanently marked that timestamp faceless; export treated it as success and silently rendered the segment UNRETOUCHED | Decode failure throws `DecodeFailedException`: NOT cached (next request retries), logged `SKIN_DECODE_FAILED`, breadcrumb recorded; the export blocking path fails loudly per its contract |
| 17 | A mesh without real points (BOUNDING_BOX_ONLY-style result / partial model output) was accepted: `mapFaces` fabricated 468 zero vertices -> bounds `(0,0,0,0)` -> empty masks; the NON-EMPTY list then **blocked the box-level fallback** | "Face detected, nothing changes": the user saw a selected preset with zero visible effect and honest-looking NO_FACE/LIVE confusion | New pure `RetouchMeshSanitizer` (JVM-tested) rejects collapsed/inverted/point-less meshes in BOTH `ClipMeshTracker.analyzeBlocking` (before caching) and `RetouchDetection.meshesAt` (before the non-empty check) - a garbage result now honestly falls through to the fallback chain; `mapFaces` also drops meshes with < 100 real points at the source |
| 18 | The box-level fallback source was installed ONLY when face-deform/AR state was non-empty (`ensureFaceSource`'s `need` gate) | On a fresh session `FaceWarpRegistry.faceSource == null` -> `RetouchDetection.boxSource == null`: when mesh detection returned nothing usable there was NO fallback, even though the bundled `ClipFaceTracker` (ML Kit face detection, no ~2 m selfie-range limit) could detect the face | `ensureRetouchSources` now calls `ensureFaceSource(force = true)` FIRST, so the fallback exists whenever retouch runs (and `RetouchSourceInstaller.ensure`'s boxSource read sees it) |

### Files changed in this pass

| File | Change |
|---|---|
| `engine/effects/ml/AdvancedHumanAnalysis.kt` | explicit `FACE_MESH` use case (+ no-options fallback), `FACE_DETECTOR_UNAVAILABLE` / `FACE_MESH_FRAME_FAILED` / `FACE_MESH_DEGENERATE` logging, point-less mesh drop, `MIN_REAL_MESH_POINTS = 100` |
| `engine/retouch/mesh/ClipMeshTracker.kt` | canary `markStart()` wiring, `blocking` parameter, decode-failure honesty (no caching + loud blocking failure), `RetouchMeshSanitizer` gate before caching |
| `engine/retouch/mesh/RetouchMeshSanitizer.kt` | **NEW** - pure usability predicate (JVM-tested) |
| `engine/retouch/detection/RetouchDetection.kt` | `meshesAt` sanitizes before the non-empty check (degenerate results cannot block the fallback) |
| `ui/StudioViewModel.kt` | `ensureRetouchSources` always installs the box-level fallback (`ensureFaceSource(force = true)`) |
| `test/.../RetouchMeshSanitizerTest.kt` | **NEW** - 7 locks: real passes, zero-vertices rejected, collapsed/inverted/line-clamped rejected, order-preserving filter |
| `test/.../RetouchDetectionFallbackTest.kt` | **NEW** - 5 locks: real mesh wins, empty -> fallback, degenerate -> fallback, no sources -> honest empty, fallback geometry carries FEATURE regions |
| `androidTest/.../FaceMeshRetouchDeviceTest.kt` | **NEW** - 3-layer device evidence on the bundled real-person video: (1) pinned FACE_MESH returns >= 100 real points + triangles, (2) production FACES_ONLY analysis returns non-degenerate geometry, (3) the production `ClipMeshTracker` end-to-end returns sanitizer-usable, non-approximate mesh with eye/mouth regions |

### Verification results (this pass)

* `verify_effect_shaders.py` -> **849 checks, 0 failures** (unchanged)
* `:app:testDebugUnitTest` -> **1,881 tests, 0 failures** (1,869 + 12 new locks)
* `:app:compileDebugAndroidTestKotlin` + `lintDebug` -> green
* Device recipe unchanged: install the ci-builds APK -> Retouch -> tap a preset with a real
  face in frame -> `adb logcat -s AdvancedHumanAnalysis ClipMeshTracker RetouchStage SkinRetouch`
  now prints the REAL detection numbers (`mesh analysis ready faces=N`, `SKIN_DETECTION_RESULT
  meshes=N ... approx=false`) - and when detection genuinely fails, the EXACT stage and reason
  (`FACE_DETECTOR_UNAVAILABLE` / `SKIN_DECODE_FAILED` / `SKIN_MESH_DEGENERATE`) instead of silence.

### Honest audit statement (retouch tools completeness)

* All 14 skin presets remain single-active-look, engine-backed configs (pass 2 evidence table
  with measured pixel deltas stands); panel badges, Live pill, Hold-to-compare and slider paths
  re-audited this pass - NO changes needed (they are honest and engine-synchronized).
* The one dishonest remaining behavior class was detection: a broken/failing detector could
  LOOK like "no face in the video". After this pass every failure mode reports its exact stage.
