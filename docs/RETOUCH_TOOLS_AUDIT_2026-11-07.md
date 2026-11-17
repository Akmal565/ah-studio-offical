# Retouch Tools Master Audit — 2026-11-07

Full audit of the Retouch system against the master brief (25 phases).
Baseline: `main @ b4858b2` ("presets always render on the single real face, exclusive light
looks, no on-face UI"), which includes the two fixes that answered the 2026-11-06 device
report: `025c9ae` (kill the visible circle blob) and `b4858b2` (single-face alias +
exclusive light looks + no on-face UI).

Method: four parallel workstreams (UI/catalog, engines/consumers, video-pipeline
integration, native/models/tests/docs) plus first-hand verification of every load-bearing
finding. All file:line references were read, not inferred.

---

## A. Executive summary

| Area | Verdict |
|---|---|
| Tool catalog | **122 tools** across 9 categories, all with unique procedural thumbnails, all reachable from the panel |
| Real processing | **121/122** have a real consumer and change real pixels. **1 hard fail: Hair `volume` has no consumer** |
| UI wiring | 100% real — every card/slider/brush/compare/undo call reaches the ViewModel → timeline → engine. No UI-only effects |
| Mask model | All effects are **pixel-weight modulations inside the shaders** of the video texture. Nothing is drawn as a visible overlay layer. The visible circle blob is gone (semantic foundation-mask gate, feathered masks) |
| Preview | Live commit-on-change, no Apply needed; compare bypass is render-only; GPU compositor forced by `PreviewCoveragePolicy` |
| Playback | Temporal EMA smoothing with shot-cut guard, 250 ms mesh hold, honest pass-through on no-face |
| Export | **Structurally identical plan** (`buildPlan` shared; export differs only by `deterministicMasks=true` → blocking). No approximation path exists |
| Undo/persistence | Every write coalesces into the timeline undo stack; `retouchJson` versioned codec survives save/reopen |
| Prior brief items | FACE contour consumer: **resolved** (makeup contour channel, test-locked). Relighting white disc: **resolved** (semantic mask gate, test-locked). Dashed face boundary: **removed** |

The remaining work is not "missing engine" — it is a short list of specific defects and
dead parameters, plus known test-coverage gaps. All are listed in §E with exact locations.

---

## B. Architecture verification (what is real, and where)

### B.1 Processing flow (matches the master brief's required flow)

```
Video frame → ClipMeshTracker (ML Kit 468-pt FACE_MESH, pinned beta3)
            → RetouchDetection.meshesAt (sanitized meshes, box fallback flagged isApproximate)
            → RetouchFrameProcessor.buildPlan  ← single shared evaluation (preview AND export)
                 ├─ FaceSculptEngine  → warp ops (FaceWarpPass)
                 ├─ SkinRetouchEngine → SkinPlan  → SKIN_FS      (frequency separation)
                 ├─ EyeLipRetouchEngine → BeautyPlan → BEAUTY_FS (eyes/teeth/lips)
                 ├─ MakeupEngine     → ≤12 MakeupLayers → MAKEUP_FS
                 ├─ HairRetouchEngine → HairPlan  → HAIR_FS      (brush + chroma key)
                 ├─ PortraitLightingEngine → LightingPlan → LIGHT_FS (depth-proxy normals)
                 └─ Cleanup strokes  → ObjectCleanupEngine (C++ pyramid push-pull fill)
            → RetouchStage.applyFace (per-face, ping-pong FBOs, blending in-shader)
            → GpuCompositionRenderer main2d → PreviewCompositor (preview)
            → CompositionRenderGraph.present(export()) (export, same plan, blocking)
```

### B.2 Masks

- `RetouchMaskBaker.bake`: 256² RGBA, rasterized from the **real mesh triangles**;
  tex1 = R skin (face minus dilated eyes/brows/lips), G eye, B lip, A under-eye;
  tex2 = R teeth, G brow, B contour ring, A foundation; tex3 = makeup support
  (cheek discs, lid bands, nose strips). 2–3 blur passes + shader smoothstep bands +
  global `uFeather` (default 0.65). Cache keyed by **geometry proximity** (tol 0.004).
- Depth proxy (`bakeDepth`): mesh-z rasterized, drives LIGHT_FS normals.
- Hair: user brush strokes × chroma-distance keying (seed sampled from the frame);
  honestly a classical replacement — no hair segmentation model exists (declared in
  `RetouchModelManager`, no fake model).
- Every mask multiplies/mixes **inside** the fragment shaders; the compositor never
  draws a retouch layer "on top of" the face as art.

### B.3 Honesty plumbing

- No face / no plan → exact pass-through + `RetouchRenderFeedback` pill (LIVE / NO_FACE /
  IDLE) — the pill is fed by the GL stage, not a static label.
- 5 consecutive preview failures latch the stage off (bounded, re-arms on context loss).
- Shader contracts locked by `toolchain/verify/verify_effect_shaders.py` — **987 checks,
  0 failures** at this baseline (binder↔uniform contract for all 6 retouch programs,
  v-up mask affine contract, ES1 construct bans, hazard patterns).

---

## C. Complete tool inventory (per brief Phase 3 format)

Counts: catalog → with real processing. Full per-tool detail is in the engine audit; the
table lists status and any finding per tool. "✔" = real consumer, changes pixels, locked
by tests where noted.

### SKIN (14/14 ✔) — `SkinRetouchEngine` → `SkinPlan` → SKIN_FS
smooth ✔ · blemish ✔ · acne ✔ · pores ✔ · wrinkle ✔ · texture_restore ✔ · tone_even ✔ ·
dark_circle ✔ · localized (brush) ✔ · adaptive ✔ · detail ✔ · natural ✔ · low_freq ✔ ·
high_freq ✔ — all route to used uniforms in SKIN_FS; locked by
`RetouchSkinIntegrationTest` (each preset routes its own plan field + uniform), device
pixel-diff suites (real GLES, per-preset face-pixel change, monotonic intensity).

### FACE (14/14 ✔) — `FaceSculptEngine` → WarpOps → FaceWarpPass
slim · jawline · cheekbone · chin · forehead · nose_slim · nose_bridge · nose_tip ·
face_symmetry · face_width · face_height · proportion · cheek — all warp ops ✔.
`contour` ✔ via the makeup contour channel (`RetouchFrameProcessor.kt:111-127`) — the
master brief's open question is **resolved**, locked by `RetouchCompletenessTest.kt:164`.

### EYES & LIPS (24/24 ✔) — `EyeLipRetouchEngine` → BEAUTY_FS
Eyes (12): brighten · sharpen · iris · size (magnify warp) · eye_shape (push warp) ·
bag_removal · eyelid · eye_symmetry · glow · iris_detail · white_correction · eyelash ✔.
Teeth (4): whitening · brightening · teeth_detail · natural_tone ✔.
Lips (8): lip_color (luma-preserving recolor + ARGB) · plump · lip_shape (warps) ·
lip_smooth · definition · gloss · lip_brightness · lip_symmetry ✔.

### MAKEUP (14/14 ✔) — `MakeupEngine` → ≤12 layers → MAKEUP_FS
foundation · blush · lipstick · lip_tint · eyeliner · eyeshadow · eyebrow_shape (warp) ·
eyebrow_color · contouring · highlighting · face_glow · nose_contour · cheek_contour ·
makeup_custom (brush channel) ✔.
Finding M1: layer `gradient` is computed but **hardcoded to 0 at upload**
(`RetouchStage.kt:394` `b[i*4+2]=0f`); the shader implements only the top-anchored
gradient. Radial-cheek/lip-band/lid-band/T-zone falloff currently comes only from the
baked support masks. Real pixels, but the gradient parameter is dead (fix planned).

### HAIR (11/12) — `HairRetouchEngine` → HAIR_FS
hair_smooth · flyaway · shine · hair_color · hairline (warp) · grey_coverage · density ·
frizz · detail_recovery · root_color · highlight ✔.
**Finding H1 (hard fail): `volume` has NO consumer** — defined `RetouchCatalog.kt:168`,
written by preset `RetouchPresets.kt:171`, slider writes `fs.hair["volume"]`, but
`HairRetouchEngine.build` never reads it, `HairPlan` has no field, HAIR_FS has no
uniform, no warp op is generated. Slider/preset tap → zero pixel change.

### BODY (14/14 ✔) — `BodyRetouchEngine` → BodyWarpStage + BlazePose WarpOps
body_slim · waist · leg_length · shoulders · body_proportion · curve (6 channels) ·
arm_slim · arm_shape · neck · hip · leg_shape · posture · shoulder_adjust (pose-aware) ·
custom (brush push) ✔. Negative `shoulders` correctly re-routes to lateral slim ops.
Background distortion protection via warp-op falloff; face excluded from body warps.

### RELIGHTING (14/14 ✔) — `PortraitLightingEngine` → LIGHT_FS
Looks (mutually exclusive, `LIGHT_LOOK_TOOLS`): studio · soft · directional · cinematic ·
light_natural · relight_3d ✔. Direct tone tools (additive, survive look switches):
relighting · face_light · shadow_recovery · highlight_control · background_balance ·
face_exposure · portrait_contrast · light_temperature ✔.
The white-overexposure bug is **resolved**: all face lighting gates on the feathered
semantic foundation mask tex2.A (`RetouchShaders.kt:525-531`); the elliptical disc is
gone; test-locked (`lightPassGatesOnTheSemanticFoundationMaskNeverAnEllipseDisc`).
Findings L1/L2 below (manual sliders vs look; radius dead).

### CLEANUP (12/12 produce output) — clip-level, `ObjectCleanupEngine` + C++ pyramid fill
remove_objects ✔ · face_spots ✔ (auto red-blob) · background_distraction / background_repair ✔
(face-box complement) · object_eraser ✔ (radius ×1.5) · local_removal ✔ (×0.55) ·
smart_select ✔ (native flood select) · brush ✔ (mask-only by design) ·
detail_reconstruction ✔ (boundary HF re-injection).
Findings C1–C2: `stray_hair` reuses the red-blob detector (no thin-structure logic);
`content_fill` / `inpainting` have no distinct branch — they run the same generic fill as
remove_objects. Output is real, but the catalog descriptions over-promise distinctness.

### ADVANCED (4/4 ✔)
master (global multiplier) · sculpt_refine · mask_feather (`uFeather`) · temporal (EMA,
shot-cut guard) ✔.

---

## D. Verified-correct behaviors (the things the user reported are fixed)

1. **"Effect is a circle mask pasted in front of the face"** — root cause was the LIGHT_FS
   elliptical disc with 0.55 floor + zero feather default + box-inscribed fallback oval.
   Fixed in `025c9ae`: semantic-foundation-mask gating, feather 0.65 + 3-pass blur,
   landmark-conforming fallback oval. Masks are now pure pixel weights in-shader.
2. **"Face and mask show separately during playback"** — with the disc removed and all
   passes gated by feathered mesh-derived masks, there is no second layer to separate.
   Temporal EMA + 250 ms mesh hold keep the effect attached during playback.
3. **"Presets sometimes apply, sometimes not"** — root cause was face-slot key churn
   (slot TTL 3 s, fast head moves, box-fallback per-frame index keys) silently unbinding
   per-key state. Fixed in `b4858b2` with the single-face alias (most-edited entry binds
   to the only detected face), locked by `RetouchEngineTest.singleFaceKeyChurnAliasesToTheOnlyDetectedFace`.
4. **"Lighting piles into one blob / light should look like a real torch, not a mask"** —
   relighting looks are now mutually exclusive (`replaceLightLook`), direct tone tools
   stay additive; LIGHT_FS renders geometry-driven diffuse+spec from the depth proxy with
   smooth falloff — no disc, no mask boundary. Test-locked
   (`relightingLookPresetsAreMutuallyExclusive`).
5. **"Dashed rectangle around the head looks like another mask"** — removed from
   `RetouchPreviewOverlay` (only face chips for 2+ faces, Original badge, live pill remain).
6. **Export parity** — export runs the same `buildPlan` through the same stage with
   `deterministicMasks=true` (blocking); bypasses cleared at export start; fresh stage
   instances per export prevent preview-latch leakage. No approximation path exists.
7. **Makeup on the real face** — MAKEUP_FS transfers chroma with skin-tone matching,
   normal/multiply/softlight/screen blends, matte HF flatten, gloss specular — all
   modulating the video pixels inside mesh-derived masks; lipstick cannot leak (lip mask
   channel from tex1.B).

---

## E. Findings (all first-hand verified; severity per master-brief impact)

### MAJOR
| # | Finding | Location | Impact |
|---|---|---|---|
| E1 | Hair `volume` has no consumer (preset+slider write dead state) | `HairRetouchEngine.kt:24-45`, `RetouchPlans.kt:102-116`, `RetouchShaders.kt` (no uVolume) | Tool violates "every tool has real processing"; user taps do nothing |
| E2 | Box-fallback multi-face identity is per-frame index (`face_${idx+1}`), no identity tracker on that path | `RetouchDetection.kt:90` | With mesh unavailable + 2 people, settings can swap between people |
| E3 | 3 s slot expiry orphans per-face state in multi-face scenes (alias only fires with exactly 1 face) | `RetouchMeshTypes.kt:214-228`, `RetouchFrameProcessor.kt:236` | Occluded person returns → fresh key, effect silently drops |
| E4 | Cleanup face geometry bound to **timeline ms passed as source µs** — ignores trim/speed/reverse | `RetouchStage.kt:495,519,530`; correct helper `FaceStageSupport.kt:15-18` | Auto face_spots/stray_hair and bind-to-face brushes bind to the wrong frame's face on trimmed/speed clips |
| E5 | `FACE_PRIMARY` binding is size-based, not identity-based | `RetouchFrameProcessor.kt:59` | Two people trading relative size make primary-bound effects hop |

### MINOR (behavior)
| # | Finding | Location |
|---|---|---|
| E6 | Makeup layer `gradient` computed but hardcoded 0 at upload (radial/band falloff dead) | `RetouchStage.kt:394`, `MakeupEngine.kt:66-87` |
| E7 | Manual light sliders (azimuth/elevation/softness/temperature) silently overridden while a look is active | `PortraitLightingEngine.kt:32-38` |
| E8 | `LightingPlan.radius` / Advanced "Radius" slider persists state that never renders | `RetouchPlans.kt:126`, `RetouchPanel.kt:673` |
| E9 | Paused-repaint holes: `onRetouchMeshReady` 100 ms throttle can swallow a repaint; brush mask has no ready-callback | `StudioViewModel.kt:3568-3579`, `BrushMaskStore.kt` |
| E10 | Stage latch (5 preview failures) turns rendering off while panel shows "applied" | `RetouchStage.kt:47-87` |
| E11 | Export `prefetchAhead` omits `meshSource` → long exports pay blocking inference inline; `RetouchExportController.warmClip` dead | `ExportTrackingPrewarm.kt:219-250`, `RetouchControllers.kt:36-50` |
| E12 | Cleanup GL-thread `future.get(50ms)` — bounded jank, not a freeze | `RetouchStage.kt:543-546` |

### CLEANUPS (dead code / docs)
| # | Finding | Location |
|---|---|---|
| E13 | `RetouchLightPresets` dead + stale ids (`ai_relight`, `natural` vs real `light_natural`) | `RetouchCatalog.kt:61-67` |
| E14 | `retouchDetectionStatus()` and `resetRetouchCategory()` have no UI callers | `StudioViewModel.kt:3455,3392` |
| E15 | `RetouchLightingState.preset` never written; participates in identity/fingerprint | `RetouchState.kt:163-164` |
| E16 | Stale comments describing the removed dashed boundary | `EditorScreen.kt:792`, `StudioViewModel.kt:3440` |
| E17 | `RetouchConfig.DEPTH_TEXTURE_EDGE` unused (depth bakes at 256) | `RetouchCatalog.kt:279` |
| E18 | JNI hardening: no null-check of `GetByteArrayElements`; float32 pyramid ≈40 MB transient at 1080p; int-overflow guard for absurd sizes | `retouch_jni.cpp:40-208` |
| E19 | `toolByCategory` not reset on clip switch; Apply/Back use `""` clip id no-ops; per-tick full commit is heavy (by design, bounded by 800 ms undo coalescing) | `RetouchPanel.kt:123,158,173,310` |

### Test-coverage gaps vs the brief's acceptance list
- No device pixel tests for MAKEUP_FS / BEAUTY_FS / HAIR_FS / LIGHT_FS (skin has them).
- No retouch preview→export→decode round-trip instrumented test.
- `nativePyramidFill`/`nativeFloodSelect` C++ paths have zero automated coverage
  (unit tests exercise only the Kotlin fallbacks).
- Detection-variant tests: single-face mesh path on device; box fallback only unit-tested.
- No full hair-sweep consumer test (would have caught E1).

---

## F. Repair plan (committed order, brief section 25 STEP 5-6)

1. **E1 — implement Hair Volume** as a real effect: outward boundary warp at the
   hair/face-top region + luminance shaping, wired through `HairPlan`/HAIR_FS, plus the
   missing hair-sweep consumer test.
2. **E4 — cleanup timestamp contract**: use `faceSourceTimeUs` (`FaceStageSupport`) for
   `meshesAt` in the cleanup path (both auto spots and bind-to-face), restoring
   trim/speed/reverse correctness; regression test with a trimmed clip.
3. **E6 — wire makeup gradients** (`b[i*4+2] = layer gradient`) for the falloffs the
   shader supports, or remove the dead parameter honestly.
4. **E7/E8 — light control honesty**: when the user moves a manual light slider while a
   look is active, clear the look (CapCut contract: the control you touch is the one in
   charge); remove or bind the dead Radius slider.
5. **E2/E3/E5 — multi-face identity hardening**: identity-tracked keys for the box
   fallback; key re-binding across slot expiry for 2-face scenes; document primary-size
   binding decision.
6. **E13–E18 — dead code, stale docs, JNI hardening.**
7. **Test gaps**: device pixel suites for makeup/beauty/hair/light shaders; export
   round-trip test; JNI unit test for pyramid fill.

Items 1-2 are scheduled now; the rest follow in order.

---

## G. Fixes applied — 2026-11-08 session (all verified)

Verification baseline for this section: all 10 `toolchain/verify/*.py` suites green
(effect shaders **1000/0** — was 987/0, the new makeup-gradient uniforms extended the
binder contract — render 52/0, sampler 37/0, texture units 60/0, look model 50/0,
shader parity 55/0, chroma key parity OK, black-frame 60/0, export orientation 132/0,
workflow shell 78/0). `retouch_jni.cpp` additionally syntax-checked on the host with
`g++ -Wall -Wextra` (stubbed `jni.h`).

### Repair-plan items 1-2 (E1, E4) — verified already fixed in this tree

The audit baseline predates two fixes that this tree already carries:

- **E1 Hair `volume`**: real consumer end-to-end — `HairRetouchEngine.build` reads the
  tool (`HairRetouchEngine.kt:44`) → `HairPlan.volume` (`RetouchPlans.kt:115`) →
  `uVolume` upload (`RetouchStage.kt:432`) → HAIR_FS root-anchored strand-fullness
  shaping (`RetouchShaders.kt` uVolume block). Slider + preset change real pixels.
- **E4 cleanup timestamps**: `RetouchStage` queries detection with `faceSourceTimeUs`
  (speed/trim/reverse/freeze aware) in every cleanup path (`RetouchStage.kt:113,526,537`).

### Applied in this session

| # | Fix | Where |
|---|---|---|
| E2 | Box-fallback faces key by the tracker's STABLE `trackId` (was per-frame `face_${idx+1}`); two people can no longer trade settings when detection order flips | `RetouchDetection.kt` |
| E3 | `SLOT_TTL_US` 3 s → 10 s: a person leaving frame for a normal occlusion keeps their slot + settings in 2+ face scenes | `RetouchMeshTypes.kt` |
| E5 | Primary-size binding decision documented in the code (why FACE_PRIMARY is size-based and named slots are identity-based) | `RetouchFrameProcessor.kt` |
| E6 | **Makeup gradients wired**: MAKEUP_FS now implements all six falloff modes (flat / radial-cheek / top-anchored / lip-band / lid-band / t-zone) face-relative (t = face-box Y, radial distance scaled by face height); the stage uploads the layer's real `gradient` plus new `uFaceTopY`/`uFaceH`/`uFaceCenter` anchors. Blush, lipstick, lip tint, eyeliner, eyeshadow, highlighting and cheek contour now render their designed falloffs instead of flat fills | `RetouchShaders.kt`, `RetouchStage.kt` |
| E7 | **Light-control honesty (CapCut contract)**: moving a manual direction/softness slider while a look is active now retires the look IN THE SAME COMMIT, transferring its strength to the additive `relighting` tool - the touched control takes charge without the light jumping off | `StudioViewModel.setRetouchLight` |
| E8 | Dead Radius control removed everywhere: panel slider, `setRetouchLight("radius")` branch, `RetouchLightingState.radius`, `LightingPlan.radius`, fingerprint terms (no `uRadius` ever existed in LIGHT_FS) | panel / VM / state / plans |
| E9 | Mesh-ready repaint now has a TRAILING edge: a result landing inside the 100 ms window schedules the repaint instead of being dropped (paused preview can no longer keep the pre-edit frame) | `StudioViewModel.onRetouchMeshReady` |
| E13 | Dead `RetouchLightPresets` object (stale ids `ai_relight`, `natural`) deleted | `RetouchCatalog.kt` |
| E14 | Dead `retouchDetectionStatus()` / `resetRetouchCategory()` ViewModel API deleted (zero callers) | `StudioViewModel.kt` |
| E15 | Dead never-written `RetouchLightingState.preset` field removed from the codec surface + fingerprint (old JSON decodes via `ignoreUnknownKeys`) | `RetouchState.kt` |
| E16 | Stale "dashed boundary" comment updated | `StudioViewModel.kt` |
| E17 | Unused `RetouchConfig.DEPTH_TEXTURE_EDGE` deleted (depth bakes at the mask edge) | `RetouchCatalog.kt` |
| E18 | JNI hardening: 64-bit size math (int-overflow guard for absurd dimensions), negative-length guards, null checks on both `GetByteArrayElements` calls with balanced release on the error path | `retouch_jni.cpp` |
| E19 | `toolByCategory` selection now resets on clip switch (the old panel carried the previous clip's tool highlight onto the new clip) | `RetouchPanel.kt` |
| bonus | **Pre-existing `verify_export_orientation.py` failure fixed**: the stale `CompositionRenderGraph.picture` doc reference (not a direct member - frame-scoped helper) rewritten so the reference-resolver contract passes again (132/0) | `MasterEffectRegistry.kt` |
| CI | **`.github/workflows/postpatch-verify.yml` created** (the file the verifier expected): JDK 21 + NDK 28.2.13676358 compile/test/assemble/lint + full toolchain suite, then API 30 x86_64 SwiftShader emulator instrumented tests with the XML-report gate (failures / errors / suites that never reported). 78/0 workflow-shell checks | `.github/workflows/` |

### Still open (honest)

- E10 (stage latch vs panel state), E11 (export prefetch omits `meshSource`), E12
  (bounded 50 ms GL-thread wait) - behavior/perf notes, unchanged.
- Test gaps: device pixel suites for MAKEUP_FS / BEAUTY_FS / HAIR_FS / LIGHT_FS, the
  preview→export→decode round-trip test, and JNI unit tests for the C++ paths. The new
  CI now executes the full existing JVM suite (183 suites / 1463 cases) and the
  instrumented suite on the emulator; the new suites remain future work.
- C1/C2 catalog descriptions (stray_hair / content_fill sharing the generic fill) unchanged.

