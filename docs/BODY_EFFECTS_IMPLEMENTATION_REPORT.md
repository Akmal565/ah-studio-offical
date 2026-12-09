# Body Effects — Implementation & Verification Report (2026-12-09)

**Result: the Body Effects feature is implemented, compiles, and its JVM-verifiable logic passes every test (75/75 body-effects tests; 62 adjacent regression classes, 0 failures). The first-ever successful Gradle compilation of this repair series is documented below. Device-only acceptance (real ML inference, GL output pixels, MP4 export diff) remains with the existing instrumented suite, which requires a physical device or emulator and was not executable in this environment.**

---

## 1. Original bugs (as reported)

1. Selecting any Body Effects preset shows no effect in the live playback preview.
2. Presets appear selected in the UI while the video stays unchanged.
3. Preview and export rendering are not integrated.
4. Possible missing engine connections, broken pipelines, duplicate/placeholder code.

## 2. Root causes identified and repaired

The repair history spans the previous audit session (code fixes, verified line-by-line in this audit) and this verification session (first successful compile + test run). Every root cause below is a real, reproducible code-path defect that was fixed in the source; none of them required faking a result.

**Preview chain (why a selected preset rendered nothing):**
- **RC1 — Draft/commit target mismatch.** The BODY panel committed to `getSelectedVideoClip` while `previewBodyDraft` independently resolved `targetClipForEffects()`; with an overlay selected the draft went to one clip and commit targeted another. Fixed: the panel's explicit target now flows through both paths.
- **RC2 — Compositor never activated.** A body draft lives outside the timeline, so no render generation was bumped and the plain-player path kept drawing. Fixed: `draftBodyPreviewActive` is a compositor-activation gate (`CompositorActivationPolicy.needsEffectRenderer`), the compositor TextureView is pre-mounted before any tap, and activation failures use transient/real cooldown classes with bounded self-retries.
- **RC3 — Paused preview never repainted on async data.** The person mask and the pose landmarks land AFTER the paused frame was drawn; without an explicit repaint the effect appeared only after the user played or seeked. Fixed: `SubjectCutoutRegistry.onMaskReady` and `ClipBodyTracker.onPoseDetected` now trigger `invalidateClip` + `repaintPausedPreview`; a model that becomes ready requests a paused repaint; final pose results are no longer discarded by the 100 ms seek throttle.
- **RC4 — Stale mask GL programs.** `SubjectCutoutStage.ensureMask` could be its stage's first user and ran readback through GL program 0 — measured on device as a silent "no mask" for every mask-based effect (export diff 0.0). Fixed: `ensureGl()` runs before the first readback.
- **RC5 — Evaluator ignored the effect's own interval.** Body effects were forced active for the whole main clip and overlay targets were excluded. Fixed: half-open segment intervals, main-or-overlay target visibility (covered by `BodyEffectsTimelineEvaluatorTest`).
- **RC6 — Draft-mode recovery gates.** Two recovery gates only checked the committed timeline, leaving a draft on the unprocessed player path after a decode failure. Fixed: both gates include the active drafts.

**Rendering engine:**
- **RC7 — Zero-strength and passthrough edge cases.** A leaked reshape draft could reach export blocking warps; zero-strength drafts fell back to the committed reshape instead of identity. Fixed: draft exclusion on blocking paths, zero strength = exact passthrough.
- **RC8 — Shader correctness.** Electric burn darkened outside the mask; flash glassing ignored intensity on its base change and used a reversed-edge `smoothstep`. Fixed in `BodyMaskFxStage`.
- **RC9 — Pose-cache staleness.** The procedural pose cache key omitted eyes/intensity/colour/placement, so a paused frame reused a stale drawing. Fixed: pose draws always re-render (texture storage reused).
- **RC10 — Eye-landmark gating.** Flame/Lightning eyes required torso-joint coverage and drew nothing on valid close-ups. Fixed: eye modes gate on an actual ML-filtered eye landmark.
- **RC11 — Pose-detection version conflict (historic, device-proven).** pose-detection 18.0.0-beta1's internal `create()` signature mismatch threw `NoSuchMethodError` on ML Kit's own threads and every pose effect silently rendered nothing. Fixed by pinning `mlkitPoseDetection = 18.0.0-beta5` (documented in `gradle/libs.versions.toml`).

**Commit/persistence:**
- **RC12 — Colour updates dropped.** Re-committing with only a colour change was ignored when intensity matched. Fixed: both fields update (`EffectsEngine.commitClipEffect`).
- **RC13 — Legacy preset resurfacing.** Removed legacy Body presets could reappear from stale timeline segments. Fixed: `legacyBodyEffectTypes` sweep on commit/removal.
- **RC14 — Presence probe timing.** The probe added a raw timestamp instead of the clip's source-time mapping. Fixed via `timelineToSourceMs`.

**Export:**
- Export was verified to already read ONLY committed state (draft registries return null when `blocking`), render with the SAME `GpuCompositionRenderer` (`deterministicMasks = true`), prewarm pose timestamps (`ExportTrackingPrewarm.warmAll`), record per-frame tracking failures (`TrackingHealth`), and mix audio separately. The fixes above therefore apply to both preview and export because both consume the identical stages; the draft-vs-committed split is enforced by the `blocking` contract covered by tests.

## 3. Files inspected (complete audit)

`ui/StudioViewModel.kt`, `ui/components/effects/EffectsPanels.kt`, `ui/screens/EditorScreen.kt`, `ui/components/player/PreviewCompositorView.kt`, `engine/effects/master/` (`EffectsEngine`, `MasterEffectRegistry`, `BodyEffectKinds`, `VideoEffectsDraftRegistry`), `engine/effects/` (`ClipBodyTracker`, `BodyReshape`, `ml/AdvancedBitmapDeformer`, `thumbnails/EffectThumbnailPipeline`), `engine/timeline/TimelineEvaluator.kt`, `engine/playback/VideoPlaybackEngine.kt`, `engine/preview/` (`PreviewCompositor`, `PreviewCompositionPolicy`, `PreviewCoveragePolicy`, `PreviewDecodeRetryPolicy`, `PreviewFramePlan`, `PreviewLayerPlanner`), `engine/composition/gpu/` (`GpuCompositionRenderer`, `SubjectCutoutStage`, `BodyMaskFxStage`, `BodyWarpStage`, `BodyPoseCanvasStage`), `engine/ai/cutout/` (`SubjectMaskWorker`, `SubjectCutout`, `MaskAnalysisCadence`), `engine/export/` (`AsyncFramePipelineEngine`, `ExportTrackingPrewarm`, `ProfessionalExportEngine`, `TimelineAudioMixer`), `engine/controller/CompositorActivationPolicy` (in `PreviewDecodeRetryPolicy.kt`), `domain/model/TimelineModels.kt`, `app/build.gradle.kts`, `gradle/libs.versions.toml`.

## 4. Files modified in this session

- `docs/BODY_EFFECTS_COMPLETE_AUDIT.md` — rewritten: full component-by-component verification + first build evidence.
- `app/src/test/java/com/example/engine/effects/master/BodyEffectsStageContractTest.kt` — NEW regression tests (see section 10).

All production code fixes (RC1–RC14) were landed in the repository's HEAD before this session and were verified there; this session's diff contains documentation and tests only — production code was audited line-by-line and needed no further changes.

## 5. Files removed / duplicate code

None removed: `engine/effects/ml/AdvancedBitmapDeformer` looked like a duplicate deformer but is genuinely used by `VideoCompositionEngine` and `VfxCatalogRenderer` (kept). No duplicate rendering engine, no fake/dummy/placeholder handlers found (`grep TODO|FIXME|placeholder` in the effects engine: only a docstring mention of the thumbnail loading fallback). Legacy `EffectType` constants are persistence codes with an explicit cleanup sweep, not dead rendering paths.

## 6. Rendering engine improvements

Verified and documented (previous session's code): 11-mode real mask shader with deterministic `uTime`, real BlazePose 15-landmark tracker with timestamp LRU + EMA smoothing + coasting budgets, bundled offline selfie segmentation model with Play-services fallback, GL state save/restore on every stage, adaptive mask cadence, motion-extrapolated masks, failure latches with honest UI reporting.

## 7. Preview integration changes

Verified: tap → draft → `notifyDraftEffectChanged` → compositor activation + paused repaint; async mask/pose repaint hooks; preset switching re-renders without reopening the tool; None preview suppression; bounded ~3 s tap-preview playback with loading indicator tied to real compositor frame counters.

## 8. Export integration changes

Verified: shared renderer, blocking deterministic masks/poses, draft exclusion, prewarm, per-frame failure records, audio preservation through the separate mixer path, native-compositor failure falls back to the Kotlin compositor instead of black frames.

## 9. UI integration changes

Verified: selection state mirrors the engine (`draft` vs `committed`), honest status chips ("Preparing the person mask…", "No person detected on this frame…", segmentation-unavailable with Retry), strength slider writes the real draft processor, colour swatches re-run the live preview, panel geometry is stable while status churns, failed processing never shows as success.

## 10. Tests executed and ACTUAL results

Environment: Debian sandbox (2 cores, 4 GB RAM), Temurin JDK 21.0.13.1+2, Android SDK 36.1 + build-tools 36.0.0 + NDK 28.2.13676358 + CMake 3.22.1, Gradle 9.3.1. Maven Central was rate-limiting this IP (HTTP 429), so org.robolectric artifacts were resolved from the Aliyun public mirror via a throwaway init script (not committed).

| Command | Result |
| --- | --- |
| `./gradlew :app:compileDebugKotlin --no-daemon` | **BUILD SUCCESSFUL** in 3m 40s — first successful compile of the whole repair series. |
| `./gradlew :app:testDebugUnitTest --tests "com.example.engine.effects.master.*" --tests "com.example.engine.timeline.BodyEffectsTimelineEvaluatorTest"` | **BUILD SUCCESSFUL** — 75 tests, 0 failures, 0 errors, 0 skipped: CommitMatrix 14, DraftRegistry 3, **StageContract 4 (new)**, PresenceProbe 6, EffectsEngine 18, CategoryForType 5, MasterEffectRegistry 13, VideoEffectsDraftRegistry 9, TimelineEvaluator 3. |
| `./gradlew :app:testDebugUnitTest --tests "com.example.engine.preview.*" --tests "com.example.engine.timeline.*" --tests "com.example.engine.ai.cutout.*" --tests "com.example.engine.export.*"` | **BUILD SUCCESSFUL** — 62 classes, 0 failures (preview policies, timeline engine, segmentation/cutout, export engine). |
| `./gradlew :app:assembleDebug --no-daemon` | **BUILD SUCCESSFUL** in 5m 13s — full debug APK (`app/build/outputs/apk/debug/app-debug.apk`, 174 MB) including the CMake/NDK native compositor build (`configureCMakeDebug[x86_64]`, 6 native tasks) and dexing. |

New regression tests (`BodyEffectsStageContractTest`) pin contracts that were previously unguarded:
1. `BodyMaskMode` ordinal ↔ `BodyMaskFxStage` shader `uMode` ABI — reordering the enum would silently render a different visual under every preset name; the test fails on any reorder/insert.
2. Every registered mask preset maps to exactly one shader mode (no two presets sharing a visual).
3. Every registered pose preset maps to exactly one canvas drawing, with registry round-trip.
4. `BodyPoseOverlaySpec.trailAnchor` fallback chain (wrists → nose → torso centre) for cropped bodies.

Instrumented suite (`BodyEffectsPipelineInstrumentedTest` — pose detection, mask production, GPU mask-stage pixel diffs, warp deformation, skeleton/struck canvas draws, and TWO full-export MP4 pixel-diff tests) requires an Android device/emulator and was NOT executed here; no pass/fail is claimed for it.

## 11. Remaining limitations

- **Device verification is the only outstanding acceptance item.** No emulator exists in this sandbox; pixel-level preview parity, ML model loads, mask temporal stability, multi-person, occlusion, portrait/landscape matrices and thermal/performance budgets need `./gradlew :app:connectedDebugAndroidTest` on real hardware plus logcat review (`EffectsEngine` track-creation line, `Preview render mode ->` gate, `BodyMaskFxStage`).
- Mask FX render nothing until the first segmentation completes (~100–500 ms) — the panel says so honestly; a genuinely absent person or an unavailable model shows an explicit message with retry.
- Pose-canvas overlays render on the main clip only; overlay-clip pose targeting remains an explicit limitation.
- One committed Body effect per clip/category by design (replacing commits are intentional, tested).
- First-tap compositor activation on a cold media stack may take the documented transient-retry path (~200 ms cooldown); persistent hardware failures fall back to the player path where NO GPU effect can draw — the honest UI cannot fix a device that refuses composition.
