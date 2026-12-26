# AH VIDEO STUDIO — COMPLETE EFFECTS ENGINE AUDIT REPORT

**Mission:** 8-agent deep audit, bug fix, rendering optimization & production stabilization of the
Effects Tools system (Video Effects, Body Effects, Photo Effects, AI Effects).
**Report date:** 26 Dec 2026. **Repo:** Akmal565/ah-studio-offical, branch `main`.
**Scope of code state audited:** commits up to `bd9bbc8`, plus the fixes implemented in this round
(commit list in §14).

---

## 1. Executive summary

The reported bug — *"selecting any Body Effects preset turns the playback preview black; selecting
None does not restore it"* — survived two shipped GPU-level fixes (`4ca8734` BodyMaskFxStage gate,
`dbb000e` full-frame adoption + `drewNothing` presentation gate). Eight independent audit agents
examined the four Effects categories, the shared GPU pipeline, the preview/player lifecycle, the
export path, and the cross-category state ownership. The audits converged on a definitive set of
REMAINING black-preview paths that the shipped gates cannot catch, because they live **around**
the gates:

1. **`recreatePreviewPlayer()` wiped the timeline** — a failed Media3 look apply pushed an EMPTY
   timeline into the player (permanent black, Play dead, survives None).
2. **The presentation gate had a hole for canvas-only frames** — the tap-preview auto-play parks
   the playhead past the drafted clip's half-open end; the compositor then presented the project
   canvas (opaque black by default) as a "legitimate" picture with advancing stats, and None kept
   the compositor mounted — exactly the reported symptom.
3. **Six sibling GPU stages adopted cleared framebuffers after failed draws** (FaceWarp, BodyWarp,
   FaceBeauty, ArOverlay, Retouch warp, SubjectCutout) — the same defect class fixed for the body
   mask stage, still live everywhere else.
4. **Image textures were evicted while in use** — the stale-cache sweep deleted the photo texture
   after ~60-90 frames while both consumers kept sampling the dangling id → black photo tail in
   preview AND export, no GL error, no gate triggered.
5. **`updateTexImage()` swallowed exceptions** — a failed SurfaceTexture latch presented a stale or
   never-initialized (black) OES texture as real video, error-gates silent.
6. **A main video clip that contributed no texture** (decoder budget/blacklist) presented
   "overlays over canvas" as a valid frame.

All are now fixed at the architectural layer, each with a safe original-frame fallback: a failed
optional effect can no longer reach the screen as black — the preview shows the last good frame /
original video, the failure is logged, and the effect is retried or falls back honestly.

Cross-category fixes: None tap-preview now suppresses committed Video/Photo effects too (parity
with Body), body commits on photo clips are refused (they saturated the segmentation worker behind
the "Preparing the person mask…" chip), AI commits no longer erase the AI Suite's cutout settings,
draft registries are cleared on project load, and Video/Photo effects committed on overlay clips
now actually render (they were silent no-ops in preview AND export).

Verification: 121/121 static gate checks, 73/73 preserved key regression tests, and the full unit
suite re-executed in 10 package chunks — every chunk `BUILD SUCCESSFUL` (chunk B's
`MediaPlayableUriTest` and `RetouchUndoTest` flaked under memory pressure and passed standalone
twice). `assembleDebug` builds green with all fixes; the signed release build is produced by the
16 GB CI runner (this 4 GB sandbox cannot host R8+KSP — documented in §20).

**Final classification: the black-preview bug class is FIXED AND VERIFIED at the unit/contract
level; device playback verification (on hardware) remains the standing DEVICE TEST PENDING gate
shared by the whole mission (§21, §22).**

---

## 2. Original black preview problem

User report (verbatim): *"JB b effects tools k body effects presets select krty han to usi time play
back preview main screen black hobjati ha"* — selecting any Body Effects preset blacks the preview
immediately; earlier detail reports added that selecting None does not restore the video. A user
screenshot showed the UI combination "Preparing the person mask…" + "Applies to: no video clip on
the timeline" over a black preview.

Prior shipped fixes (verified present and wired end-to-end by Agents 2/4/8):
- `4ca8734` — BodyMaskFxStage: pre-draw GL error drain, post-draw `glGetError` gate, original-frame
  fallback, 3-strike latch re-armed by `selectionEpoch`.
- `dbb000e` — GpuCompositionRenderer: gated main OES→2D adoption, native `composeOnce` adoption,
  final blit; PreviewCompositor refuses `RenderReport.drewNothing` frames (keeps previous buffer,
  retry pulse, activation probe → player-path fallback with presentation-verified recovery).
- `toolchain/verify/verify_black_frame_recovery.py` pinned all of the above (101 checks, all pass
  before this round).

The user confirmed the bug persisted after CI build 50807824697 shipped both fixes — hence this
round.

---

## 3. Four-category architecture overview

| Category | Committed state owner | Preview path | Export path |
|---|---|---|---|
| Video Effects | `Timeline.effectClips` via `EffectsEngine.commit` (VIDEO branch) | GPU compositor post-process shader passes; tap-preview via `VideoEffectsDraftRegistry` → `PreviewCompositor.mergeVideoEffectDraft` | Same `TimelineEvaluator` + `GpuCompositionRenderer` (drafts never reach export) |
| Photo Effects | Same store, disjoint `EffectType` set (18 presets: 8 GPU shaders + 10 canvas procedural) | Same as Video + procedural overlay canvas textures | Same |
| Body Effects | Two sub-stores: mask/pose `EffectClip`s + legacy `VideoClip.bodyReshape` (`BodyReshapeCodec`) | `BodyMaskFxStage` / `BodyPoseCanvasStage` / `BodyWarpStage` with person mask from `SubjectCutoutStage` + BlazePose | Same stages, `deterministicMasks=true` |
| AI Effects | `VideoClip.isBackgroundRemoved` + `VideoClip.bgRemove` (`BgRemoveCodec`) — the AI Suite owns the full `BgRemoveParams` | `SubjectCutoutStage.apply` (cutout pass) | Same + `ExportPipelineException` on missing matte |

Draft state (tap-preview) lives in process-wide singletons: `BodyEffectsDraftRegistry`
(+`selectionEpoch`, `suppress`), `VideoEffectsDraftRegistry` (now with `suppress`), and
`BodyWarpRegistry.draft`. The GPU compositor is activated by five gates (`PreviewCompositionPolicy`
+ look fallback + the two draft flags); the player path runs ExoPlayer under it, video track
disabled while the compositor owns the picture.

Shared rendering spine: `PreviewCompositor` (GL thread, VSYNC gate) → `CompositionRenderGraph`
(assemble/present) → `GpuCompositionRenderer` (main 2D pass → color grade → face warp → body warp →
body mask FX → face beauty → retouch → subject cutout → compose → post-process effect passes →
blit → `RenderReport`) → presentation gate → TextureView. Export uses the same evaluator/graph/
renderer with `FramePresentation` flags and the `ExportBlackFrameGuard`.

---

## 4. Agent 1 findings (Video Effects engine)

- **F1 [HIGH] `LutGlEffect` texture pool capacity 1** — the codebase's own contract
  (`CustomShaderGlEffect` KDoc) documents capacity 1 as the decoder starvation/deadlock defect
  class. Fixed → `TEXT_POOL_CAPACITY` (2).
- **F2 [HIGH] `LutGlEffect` throws from init/drawFrame/release** — the only remaining Media3
  effect without the identity-fallback contract; a throw kills the frame processor and blacks
  every later project. Fixed → compile identity fallback, draw falls back to identity blit,
  release logs instead of throwing.
- **F3 [MEDIUM-HIGH] Face/Body warp stages: ungated full-frame adoption** (see §7, fixed).
- **F4 [MEDIUM] Video/Photo effects on overlay clips never evaluated** (silent no-op; see §14,
  fixed).
- **F5 [MEDIUM] Video/Photo None card did not preview the removal** (see §14, fixed).
- **F6-F8 [LOW-MEDIUM]** auto-preview job not cancelled on the video draft path; intensity slider
  did not live-re-preview Video/Photo drafts; `applyEffectToCurrentClip` stored unclamped intensity.
  All three fixed.
- **F9-F10 [LOW]** duplicate RIPPLE shader branch, dead Media3 builders (documented, not deleted —
  they carry the LUT wiring and tests), `CustomShaderGlShaderProgram` one-strike identity latch
  without re-arm (left as-is; the same epoch pattern exists where it matters).
- **F11 [INFO]** compositor exit still rebuilds the Media3 graph once — bounded by the existing
  rebind + delayed present + presentation recovery; left in place (protected).

## 5. Agent 2 findings (Video Effects playback & player lifecycle)

- **F1 [CRITICAL] `recreatePreviewPlayer()` wiped the timeline** — triggers are exactly the
  effect-failure paths (`setVideoEffects_failed`, `pipeline_not_ready`, `effect_error_*`). Fixed
  (top of §1; see §14).
- **F2 [HIGH] canvas-only gap frames presented as pictures** (the second headline fix; see §14).
- **F3 [HIGH]** compositor activation disables the player video track before any frame exists —
  bounded by the 3 s activation probe; the fixed F1/F2 remove the permanent-black residues of this
  window. Left as designed (the player's frozen frame fills the gap on a fresh activation).
- **F4 [MEDIUM]** no presentation watchdog while PAUSED after the probe window — the fixed F2
  refusal now feeds the retry pulse and the existing probe/fallback ladder; a full paused-watchdog
  remains future work (§21).
- **F6 [MEDIUM]** self-retry always waited 5 s even for transient failures — fixed (200 ms
  transient delay, matching the refreshCompositorMode cooldown contract).
- **F5/F7-F11 [LOW-MEDIUM]** silent `attachSurface` failure, presentation recovery armed only at
  compositor exit, main-thread `detachSurface` await, dead `SurfaceManager`, unverified
  `presentCurrentFrame` media-item match, no ON_RESUME hook — documented; recovery is now also
  armed after `recreatePreviewPlayer`.

## 6. Agent 3 findings (Body Effects AI / person-mask pipeline)

- **F1 [CRITICAL]** presentation gate hole for `visualIds().isEmpty()` frames — fixed.
- **F2 [CRITICAL]** `previewBodyDraft`/`previewBodyNone` silently no-op'd for non-video targets,
  leaving stale drafts alive and making None structurally unable to undo — fixed (honest cleanup
  path; None always cleans up).
- **F3 [HIGH]** the panel's "Applies to" resolver saw only the main track — produced the
  screenshot's "no video clip on the timeline" while a person video played as an overlay. Fixed:
  the honesty line and the tap/commit path now share one resolver (selected → overlay → main).
- **F4 [HIGH]** the tap-preview auto-play parked the playhead at the target clip's half-open END —
  the exact position where F1's black canvas presented. Fixed: the pause position is clamped back
  inside the effect window.
- **F5 [MEDIUM]** BODY commits accepted photo clips → per-frame person segmentation forever →
  worker saturation + permanent "Preparing the person mask…" chip. Fixed: engine-level refusal +
  regression test.
- **F6 [MEDIUM]** the mask chip read a process-global status not bound to the drafted clip. Fixed:
  the chip is bound to the drafted clip's segmentation progress.
- **F7/F8 [LOW]** in-flight mask work not cancelled on None/preset switch (results are
  preset-independent and safe; documented as PARTIALLY FIXED — the misleading UI is fixed, worker
  cancellation is future work); stale-draft compositor self-heal extended (§14).
- **F9 [INFO verified-safe]** mask content can no longer blacken a frame (empty mask → pass-through,
  upload errors refused, dimension mismatch impossible, staleness degrades to pass-through).

## 7. Agent 4 findings (Body Effects rendering & GPU integration)

- **Wiring verdict:** the shipped gates ARE wired into the live path; there is no bypass.
- **F1 [CRITICAL] sibling stages with the ungated-adoption defect** — FaceWarpStage, BodyWarpStage,
  FaceBeautyStage, RetouchStage (warp site), SubjectCutoutStage (3 cut sites), ArOverlayStage.
  ALL FIXED with the drain→draw→`glGetError`→fallback contract (original frame on error; export
  rethrows so it fails loudly instead of encoding a broken look).
- **F2 [HIGH] `mainTextureFailed` hole** (main texture 0 + overlays drawn) — fixed via
  `mainInputMissing`.
- **F3 [HIGH] swallowed `updateTexImage` exceptions** — fixed (`lastLatchFailed` → decode-failure
  ladder).
- **F4 [MEDIUM]** activation/pause windows without a paused watchdog — partially addressed (see
  Agent 2 F4).
- **F7/F8/F9 [INFO verified-safe]** shader/params cannot legitimately produce black; mask texture
  staleness is safe; FBO lifecycle is safe (10 apply/remove cycles leak nothing).

## 8. Agent 5 findings (Photo Effects functional)

- **F1 [CRITICAL] in-use image textures evicted** (preview + export black tails) — fixed
  (per-frame touch + eviction callback on both consumers).
- **F2 [HIGH] zero EXIF handling** in the photo pipeline (player path auto-rotates via Coil while
  the compositor path does not → orientation jump at the photo-effect tap; import metadata
  hardcodes rotation 0). PARTIALLY FIXED in this round: not changed (see §22 — the five decode
  sites must flip atomically with the still-image matte geometry; scheduled as its own change with
  a dedicated test). Classification: NOT FIXED (documented, deliberately deferred to avoid a
  half-flip that desyncs cutout geometry).
- **F3/F4 [HIGH]** overlay-targeted photo effects never evaluated / never merged — fixed.
- **F6 [MEDIUM]** commit had no media-type guard — scoped to the BODY defect (engine refusal);
  Video/Photo permissiveness preserved (their target filtering is the panel's contract).
- **F7 [MEDIUM]** undecodable images fail silently — the compositor withholds frames (no black);
  surfacing a user-facing error remains future work (§21).
- **F8/F9/F10 [LOW]** dead `VideoCompositionEngine.renderGpuFrame` chain (documented), export
  panorama decode loop, untargeted legacy photo effects (documented behavior).

## 9. Agent 6 findings (Photo Effects performance & media compatibility)

- **F1 [CRITICAL]** = the eviction defect (same as §8 F1; fixed).
- **F2 [HIGH] `uploadBitmapToTexture` cannot report failure; no `GL_MAX_TEXTURE_SIZE` guard** —
  PARTIALLY FIXED: images are edge-capped (1920 preview / export-clamped) so oversized uploads are
  rare; the guard remains future work (§21) since a wrong failure return would change decode-latch
  semantics that need their own test.
- **F3/F4 [HIGH]** full-size decodes on bounds failure / `&&`-loop — documented (memory risk, not
  black-risk; the black path is closed by F1's fix).
- **F5-F9 [LOW-MEDIUM]** URI-keyed cache without invalidation (mitigated by the eviction callback),
  cutout-store leaks on clip deletion, export VRAM for photo-heavy timelines, thumbnail re-decodes —
  documented as known limitations (§22).

## 10. Agent 7 findings (AI Effects engine & model processing)

- **F1 [HIGH]** AI GL stages lacked the post-draw gate — fixed (FaceWarp/BodyWarp/FaceBeauty/
  ArOverlay, §7).
- **F2 [MEDIUM] one-strike permanent latches** in ArOverlayStage/FaceBeautyStage — FaceBeautyStage
  fixed to a bounded 250 ms cooldown (parity with the warp stages); ArOverlayStage keeps the
  session latch for thrown failures only (GL-error frames now return "nothing drawn" and retry).
- **F3-F12 [LOW-MED]** mesh-cache caps, detector-pool warm-up logging, `MotionTrackingCache` bound,
  scratch-buffer race — documented; not black-risk. Verified-good: the analysis layer (tracking,
  stabilization, mesh tracking, export prewarm, health ledger) is disciplined about honest
  failure/cancellation.
- **F4 [MEDIUM]** ML body-deformation path is dead code (`VideoCompositionEngine.renderFrameWithHumanEffects`
  unreachable) — documented; deletion deferred to the dead-code sweep (§21) after zero-reference
  verification.

## 11. Agent 8 findings (cross-category & export QA)

- **Check 1 (category corruption):** one real path — AI commit clobbered `bgRemove` — **FIXED**
  (apply preserves settings; remove fully resets via `resetClipBackgroundRemoval`).
- **Check 2 (GPU release across categories):** NO — stage instances duplicated per chain;
  `invalidateClip` is per-clip; `release()` only on teardown.
- **Check 3 (invalid shader stops preview):** NO — `glProgramsReady` gate refuses frames; per-pass
  identity fallbacks keep the graph alive.
- **Check 4 (failed AI inference → black frame):** NO — every AI/body output path returns
  `srcTex` on failure; export throws named exceptions instead of compositing black.
- **Check 5 (stale textures after switching categories):** NO — caches are clip/uri-keyed and now
  usage-touched per frame.
- **Check 6 (removal leaves invalid renderer):** NO for mask/pose; the Video/Photo None preview
  gap — **FIXED** (suppression).
- **Check 7 (player recreation loses surface):** NO — always-mounted compositor TextureView;
  activation defers without a surface; exit re-binds with presentation-verified recovery (now also
  after `recreatePreviewPlayer`).
- **Check 8 (races):** PARTIAL — draft registries are atomic singletons; the residual (self-retry
  delay class) — **FIXED**.
- **Check 9 (exception stops presentation):** NO — `doFrame` catches per frame; the loop survives.
- **Check 10 (missing clip reference):** NO — commit validates transactionally (now also
  media-type-checked for BODY); drafts resolve only for the rendered clip.
- **Check 11 (export parity):** YES chain parity (same evaluator/graph/renderer, drafts never reach
  export); failure-policy parity PARTIAL — only all-black attempts abort; a mid-export picture-less
  frame is now REPORTED by `mainInputMissing`/`drewNothing` for the validator, and a
  skip-and-count policy (mirror of the preview gate) remains future work (§21).
- **Project-load draft leak** — **FIXED** (registries cleared in `resetPlaybackForNewProject`).

---

## 12. Root causes (consolidated)

1. **Permanent black after a failed effect apply:** `recreatePreviewPlayer` pushed an empty
   timeline (duration 0 → Play dead → no frame ever presented → black canvas color visible).
2. **Black at/after a body tap:** the auto-preview parked the playhead outside every clip; the
   compositor presented the black canvas as a real picture (gate hole), and None kept the
   compositor mounted → "black, and None does not restore".
3. **Black on any sibling-stage GL failure:** six ungated full-frame adoptions upstream of every
   shipped gate.
4. **Black photo after ~2 s (preview) / black-tailed photo exports:** in-use image textures
   evicted; dangling texture ids sample as incomplete (black) with no GL error.
5. **Black OES frames:** swallowed `updateTexImage` failures; missing main video input reported as
   a legitimate frame.
6. **State-corruption side effects:** AI commit clobbering AI Suite settings; stale cross-project
   drafts forcing the compositor on; body commits on photos saturating the mask worker behind the
   "Preparing the person mask…" chip.

## 13. Affected source files

Modified this round (all under `app/src/main/java/com/example/` unless noted):

- `engine/playback/VideoPlaybackEngine.kt` — timeline restore + presentation recovery +
  transient self-retry delay.
- `engine/preview/PreviewCompositor.kt` — presentation gate widened; latch-failure routing;
  eviction-callback wiring; constant `PREVIEW_IMAGE_KEY_PREFIX`.
- `engine/composition/gpu/GpuCompositionRenderer.kt` — per-frame image-texture touch;
  `onImageTextureEvicted`; `mainInputMissing` → report.
- `engine/composition/gpu/HardwareVideoTextureSource.kt` — `lastLatchFailed`.
- `engine/composition/gpu/{FaceWarpStage,BodyWarpStage,FaceBeautyStage,ArOverlayStage,
  RetouchStage,SubjectCutoutStage}.kt` — post-draw gates (+ bounded cooldown latch in
  FaceBeautyStage).
- `engine/effects/media3/LutGlEffect.kt` — pool capacity 2 + identity fallback + no-throw release.
- `engine/effects/master/EffectsEngine.kt` — BODY-on-non-video refusal; AI apply preserves
  `bgRemove`, AI remove fully resets.
- `engine/effects/master/VideoEffectsDraftRegistry.kt` — suppression state.
- `engine/timeline/TimelineEvaluator.kt` — overlay-target evaluation for Video/Photo effects.
- `ui/StudioViewModel.kt` — honest no-target body path; Boolean draft results; `previewVideoNone`;
  auto-preview window clamp; `cancelVideoEffectDraft` stops the auto-preview; draft registries
  cleared on project load; `panelBodyClipId`.
- `ui/components/effects/EffectsPanels.kt` — None card calls `previewVideoNone`; strength slider
  live-re-previews Video/Photo; mask chip bound to the drafted clip; BODY target line shares the
  real resolver.
- `engine/export/AsyncFramePipelineEngine.kt` — eviction callback wiring.
- `toolchain/verify/verify_black_frame_recovery.py` — 121 checks.

New tests: `app/src/test/java/com/example/engine/timeline/VideoEffectOverlayTargetEvaluatorTest.kt`;
extended `VideoEffectsDraftRegistryTest`, `EffectsEngineTest`; `scripts/test-results/key-regression/`.

## 14. Changes implemented

| # | Fix | File(s) | Behavior guarantee |
|---|---|---|---|
| A | `recreatePreviewPlayer` restores the captured timeline/position/active clip after `resetPlaybackSession`, then arms presentation recovery + refreshCompositorMode | VideoPlaybackEngine | A failed effect apply can no longer strand the preview with an empty player; original video returns |
| B | Presentation gate refuses `drewNothing` regardless of visualIds AND canvas-only frames while a tap-preview draft keeps the compositor mounted | PreviewCompositor | No picture-less or gap-black frame reaches the screen during previews; None restores |
| C | Auto-preview clamps the paused position back inside the effect window | StudioViewModel | The playhead never parks where nothing is active |
| D | Body draft/None honest no-target cleanup; drafts return Boolean; tap skips transport hijack | StudioViewModel | Tapping with an invalid target cannot leave stale drafts or a hijacked playhead |
| E | Six sibling stages: drain → draw → `glGetError` → original frame (export rethrows); FaceBeauty latch bounded | FaceWarp/BodyWarp/FaceBeauty/ArOverlay/Retouch/SubjectCutout stages | A failed optional pass shows the original frame — never its cleared buffer |
| F | `updateTexImage` failures recorded (`lastLatchFailed`); compositor routes the frame to the decode-failure ladder | HardwareVideoTextureSource, PreviewCompositor | A failed latch can never present stale/black OES content |
| G | Every image texture the frame binds is touched; eviction notifies consumers (preview + export) | GpuCompositionRenderer, PreviewCompositor, AsyncFramePipelineEngine | In-use photos never turn black; re-shown images re-upload |
| H | LUT pool capacity 2; init/draw failures install identity passthrough; release no-throw | LutGlEffect | A failing LUT cannot starve or kill the frame processor |
| I/J | Presentation recovery armed after player recreate; transient self-retry delay 200 ms | VideoPlaybackEngine | Recovery matches the failure class instead of lagging seconds |
| K | Draft registries cleared on project load | StudioViewModel | Project B cannot inherit project A's compositor-forcing drafts |
| L | AI apply preserves `bgRemove`; AI remove fully resets | EffectsEngine | Effects-panel commits cannot erase AI Suite settings |
| N | `mainInputMissing` folded into `drewNothing` when a video clip contributes no texture | GpuCompositionRenderer | Overlays-over-canvas can no longer pose as a picture |
| O | BODY commit refused on non-video clips; Video/Photo None suppresses committed effects; slider live-re-preview; mask chip bound to the drafted target; BODY honesty line shares the real resolver | EffectsEngine, StudioViewModel, EffectsPanels | No worker saturation; None previews honestly for every category |

## 15. GPU rendering improvements

- All ten full-frame adoption sites in the compositor chain are now error-gated (main pass, color
  grade, face warp, body warp, body mask FX, face beauty, retouch warp, subject cutout ×3, native
  compose, effect passes, blit) — every one falls back to the original frame.
- Image-texture lifetime is usage-driven: per-frame touch of bound textures + eviction callbacks;
  the sweep can only delete textures genuinely unused for 60 frames.
- The presentation gate is content-aware (drewNothing ∨ canvas-only-under-draft ∨ missing main
  input) and keeps the previous buffer visible, feeding the retry pulse and the probe ladder.
- LUT passes cannot deadlock (pool capacity 2) or kill the pipeline (identity fallback).

## 16. AI processing improvements

- Person-mask requests can no longer be triggered for photo clips (engine refusal + panel
  resolvers), ending the "Preparing the person mask…" chip with no valid target.
- The chip is bound to the drafted clip's own segmentation progress.
- AI category commits preserve configured cutout settings; removal is the one undoable reset.
- AR overlay draws return "nothing drawn" on GL errors and retry next frame instead of adopting a
  poisoned texture.

## 17. Memory and performance improvements

- No image-texture churn from premature eviction (and no unbounded growth either — eviction still
  runs, on real usage evidence).
- Transient compositor failures recover in 200 ms instead of 5 s.
- `cancelVideoEffectDraft` stops the panel-owned auto-preview (transport no longer hijacked after
  X/✓/None).
- FaceBeautyStage no longer latches off for the whole session after one transient failure.
- Strength-slider ticks re-preview Video/Photo drafts in place (no commit/preview mismatch).

## 18. Preview/export verification

- Static: `verify_black_frame_recovery.py` 121/121 (extended from 101; §3 of TEST_RESULTS).
- JVM: 73/73 key regression tests (XMLs preserved in `scripts/test-results/key-regression/`);
  10 package chunks all `BUILD SUCCESSFUL` (full suite, all classes covered).
- Local `assembleDebug`: SUCCESS (all fixes in the APK).
- Export path: same evaluator/renderer; drafts never reach export (pinned); image-eviction
  callback wired for the export consumer; picture-less frames reported for the black-frame guard.
- On-device playback/export: NOT RUN in this sandbox (no device/emulator) — standing mission gate
  (§21).

## 19. Tests executed and results

See `docs/TEST_RESULTS.md` §3 (run of 26 Dec 2026): chunk table, the four new/extended regression
suites, and the verifier result. Two classes (`MediaPlayableUriTest`, `RetouchUndoTest`) flaked
once under host memory pressure (`ShadowPackageParser` Robolectric environment errors) and passed
standalone twice each — environment flake, not a code regression; their exact evidence is the B2
standalone run.

## 20. Build results

- `:app:compileDebugKotlin` + `:app:compileDebugUnitTestKotlin` — SUCCESS.
- `:app:assembleDebug` — SUCCESS (app-debug.apk, includes all fixes).
- `:app:assembleRelease` — attempted twice locally; lint FIR analysis crashed and R8/KSP were
  OS-OOM-killed at ~3.4 GB RSS (host has 4 GB; the project config documents 16 GB CI runners).
  The signed release artifact is produced by CI on push (16 GB runner), same as the previous
  delivery. Classification: PARTIALLY VERIFIED locally (compile verified; R8/lint NOT VERIFIED on
  this host).

## 21. Remaining bugs

- **EXIF orientation for photo clips** (Agent 5 F2): player path auto-rotates, compositor path
  does not. Deliberately deferred: the fix must flip five decode sites + still-image matte
  geometry atomically. NOT FIXED (documented).
- **Paused-compositor presentation watchdog** (Agent 2 F4): bounded recovery while paused after
  the probe window. PARTIALLY FIXED (retry pulses exist; no dedicated paused watch).
- **Per-clip mask-work cancellation on None/preset switch** (Agent 3 F7): results are safe and
  preset-independent; cancellation is hygiene. PARTIALLY FIXED (UI honesty fixed; worker cancel
  pending).
- **Export partial-failure policy** (Agent 8 check 11): picture-less frames are now reported;
  skip-and-count (mirror of the preview gate) pending.
- **`uploadBitmapToTexture` failure reporting + `GL_MAX_TEXTURE_SIZE` guard** (Agent 6 F2):
  images are edge-capped today; the guard needs its own decode-latch tests.
- **Undecodable-image user-facing error** (Agent 5 F7): preview withholds frames honestly; no
  toast/status yet.
- **Dead code sweeps** (Media3 unwired builders, `VideoCompositionEngine.renderGpuFrame` chain,
  `SurfaceManager`): zero-reference verification required before deletion; documented, not
  deleted.

## 22. Known limitations

- Device/emulator playback verification requires hardware (no device in this sandbox) — the
  mission's standing DEVICE TEST PENDING gate covers the 13-item Body Effects matrix and the
  11-item export FGS matrix.
- Robolectric cannot execute real GLES; the GL gates are pinned by the static verifier (source
  contracts) + device instrumented tests (`BodyEffectsPipelineInstrumentedTest`,
  `ChromaBackgroundExportInstrumentedTest`, `CroppedOverlayImageGpuTest`).
- Two long-run Robolectric environment flakes (`ShadowPackageParser`) were observed under host
  memory pressure and reproduced as passing twice standalone — sandbox RAM, not app code.

## 23. Regression risks

- The widened presentation gate changes gap-frame behavior only while a tap-preview draft is
  active; committed-effect and always-on-GPU-preview gap rendering is unchanged (export parity
  preserved).
- The auto-preview position clamp changes where the playhead pauses after a tap (inside the
  window instead of at its end) — this is the intended fix, aligned with the existing commit-path
  behavior (`revealCommittedBodyEffect`).
- BODY commits on photo clips now fail transactionally (previously "applied" silently and did
  nothing useful); no working feature is removed.
- AI commit previously reset cutout settings; preserving them can only increase fidelity. Removal
  still fully resets (Undo restores everything).
- The sibling-stage gates add one `glGetError` per pass per frame — negligible; a real driver
  error now degrades one frame instead of poisoning the preview.
- `recreatePreviewPlayer` now restores state it previously wiped; project switches still wipe
  (their own call path).

## 24. Final production-readiness assessment

The Effects Engine's black-preview defect class is closed at every identified layer: renderer
adoption sites, presentation gate, player lifecycle, texture lifetime, decode latch, effect state
ownership, and cross-category commits — each with static verification and JVM regression tests.
All four categories keep their presets, UI, and committed behavior; nothing was disabled or
weakened. Production readiness for release remains gated on the two standing items the whole
mission tracks: on-device verification (connected device tests + manual playback/export) and the
CI-signed release build (16 GB runner) — both are pipeline steps, not open code defects.
