# Body Effects — Complete Codebase Audit (2026-12-09)

**Audit type:** full static source audit of every Body Effects component, plus the FIRST successful Gradle compilation of this feature's host project (JDK 21, Android SDK 36.1, NDK 28.2.13676358, AGP 9.1.1). Earlier audits in this repository were static-only; this one verifies the source **compiles**.

**Scope checked end-to-end:** panel tap → draft registry → playback-engine activation → GPU compositor → segmentation/pose stages → committed timeline state → export renderer. Every claim below was verified against the actual source at commit `9e1d5a0`, not against documentation.

---

## 1. Architecture map (verified)

| Layer | Files | Status |
| --- | --- | --- |
| Panel UI | `ui/components/effects/EffectsPanels.kt` | Complete. Tap → `beginEffectTapPreview`; None card → `previewBodyNone`; checkmark → `EffectsEngine.commit`; X/close → `cancelBodyDraft`. Honest status chips for "no person", segmentation-unavailable (with retry), and model init failures. |
| Catalog | `engine/effects/master/MasterEffectRegistry.kt`, `BodyEffectKinds.kt` | Complete. 10 active Body presets: 5 mask FX (`BODY_SEGMENTATION_FX`) + 5 pose overlays (`POSE_CANVAS_OVERLAY`). Every preset carries a unique id, a real processor kind, an `EffectType` persistence code, default colour/intensity. No route-only or decorative Body cards remain. |
| Draft bridge | `BodyEffectsDraftRegistry.kt`, `VideoEffectsDraftRegistry.kt` | Complete. Volatile single-slot state, `onDraftChanged` hook, explicit `blocking` contract (drafts never reach export), `suppressesFor` for the None preview. |
| Commit engine | `engine/effects/master/EffectsEngine.kt` | Complete & transactional. Validates first, mutates through `TimelineEngine` (undo-recorded), replaces same-category effects, sweeps legacy body segments, 3-second Body window rule, colour update fix present. |
| Timeline evaluation | `engine/timeline/TimelineEvaluator.kt` | Correct. Clip-based Body effects use their own half-open interval and resolve main OR overlay targets; other categories unchanged. |
| ViewModel | `ui/StudioViewModel.kt` (`previewBodyDraft`, `previewBodyNone`, `cancelBodyDraft`, `ensureBodySource`, `installBodyMaskReadyHook`, `hydrateBodyPoseEffects`, presence probe) | Complete. Sets the draft, flags `draftBodyPreviewActive`, calls `notifyDraftEffectChanged()` (mode refresh + paused repaint) and `invalidateClip`, probes person presence, installs the mask-ready hook, hydrates tracker after process restart. |
| Playback activation | `engine/playback/VideoPlaybackEngine.kt` | Complete. `draftBodyPreviewActive` / `draftVideoEffectActive` are compositor-activation gates; stale-flag self-heal; transient-vs-real failure cooldowns; presentation-verified watchdog; recovery gates include drafts; `repaintPausedPreview` re-evaluates activation when the compositor was not yet active. |
| GPU compositor | `engine/composition/gpu/GpuCompositionRenderer.kt` | Complete. Draft-vs-committed resolution for mask params (`bodyMaskParamsFor`) and pose draws (`buildBodyPoseDraws`), warp exclusion for drafts on blocking paths, pose overlay layer composited in BOTH the native and the Kotlin fallback path, mask stage runs before background removal so cutout composes the final look. |
| Mask FX stage | `gpu/BodyMaskFxStage.kt` | Real implementation. One GLES2 program, 11 shader modes over the REAL mask texture, deterministic `uTime` clock (preview/export parity), GL state save/restore, 3-strike failure latch, zero-strength passthrough. |
| Pose canvas stage | `gpu/BodyPoseCanvasStage.kt` | Real implementation. Draws from `BodyPose` landmarks + timestamp-keyed history; confidence gates (eyes vs core joints); canvas texture re-rendered per frame (no stale cache reuse for pose draws). |
| Segmentation | `gpu/SubjectCutoutStage.kt` + `engine/ai/cutout/SubjectMaskWorker.kt` | Real models only. Bundled offline selfie segmenter (ships in APK) + Play-services subject model fallback; `ensureGl()` before first readback (the "always false" bug is fixed); epoch slots, bucket cache, motion extrapolation, playback-hold cadence, blocking export path, `onMaskReady` repaint hook. |
| Pose tracking | `engine/effects/ClipBodyTracker.kt`, `BodyReshape.kt` (`BodyPoseSource`) | Real ML Kit BlazePose. 15 landmarks incl. eyes/wrists/nose, likelihood gate, timestamp LRU history, EMA smoothing, coasting budgets, off-GL-thread blocking path, export prewarm (`warmAll`/`requestAhead`), failure recording (`TrackingHealth`). |
| Persistence | `domain/model/TimelineModels.kt`, `TimelineSerializer`, `data/repository/ProjectRepository.kt` | Body effects persist as `EffectClip`s (type/intensity/colour/window) and legacy reshape presets as `BodyReshapeCodec` JSON; save/reopen/undo handled through the timeline store. |
| Export | `engine/export/AsyncFramePipelineEngine.kt`, `ExportTrackingPrewarm.kt`, `CompositionRenderGraph.kt` | Shared `GpuCompositionRenderer` with `deterministicMasks = true`; drafts excluded (`blocking`), blocking pose + mask inference, prewarm saturates the tracker before encode, audio path separate (`TimelineAudioMixer`), native-compositor failure falls back to the Kotlin compositor. |
| Thumbnails | `engine/effects/thumbnails/EffectThumbnailPipeline.kt` | Real mini-render: one source frame per (clip, window) through the actual renderer (`deterministicMasks = true`, pinned mask key), background worker + disk cache. |

**Duplicate / fake / placeholder scan:** no duplicate rendering engine exists. The legacy `engine/effects/ml/AdvancedBitmapDeformer` is NOT dead code — it is used by `VideoCompositionEngine` and `VfxCatalogRenderer`. No TODO/FIXME/placeholder markers exist in the effects engine. Legacy `EffectType` constants survive only as persistence codes with explicit stale-segment cleanup (`MasterEffectRegistry.legacyBodyEffectTypes`).

## 2. Defects already fixed in the source (verified present, compiled)

1. Draft target mismatch (`previewBodyDraft` vs commit target) — panel target is now passed end-to-end.
2. `TimelineEvaluator` ignored the Body segment interval — fixed to half-open intervals with main/overlay targets.
3. Overlay mask pass read drafts only — committed masks now resolve identically.
4. Committed pose drawing visible under a mask draft — draft suppresses committed pose draws.
5. Incomplete pose cache signature — pose canvases now redraw every frame (correctness over cost).
6. Re-commit dropped colour changes — intensity AND colour now update.
7. Presence probe used raw timestamps — now `timelineToSourceMs`.
8. Body strength slider hidden — wired to the live draft processor.
9. Draft-only recovery gates in the playback engine — both gates include drafts; paused repaint re-activates the compositor.
10. Model-ready paused repaint — ViewModel requests a repaint when a model becomes available; final pose results no longer discarded by the seek throttle.
11. None preview semantics — per-clip preview suppression, cancel restores, export ignores suppression.
12. Warp draft leakage into export + zero-strength identity.
13. Eye-effect gating — eye modes require an eye landmark instead of torso coverage.
14. `SubjectCutoutStage.ensureGl()` before first readback (the "probe available but ensureMask always false" bug).
15. Shader edge cases — zero-strength exact passthrough, burn constrained to mask, glassing intensity scaling and reversed `smoothstep` removed.
16. Surface pre-mount — the compositor TextureView is ALWAYS mounted so activation is never surface-less.

## 3. Preview rendering contract (verified)

```
Panel tap
→ StudioViewModel.previewBodyDraft(definition, intensity, colour, clipId)
→ BodyEffectsDraftRegistry.set(draft) / BodyWarpRegistry.updateDraft (reshape)
→ SubjectMaskWorker.ensureProbed + installBodyMaskReadyHook  (mask FX)
→ ensureBodySource → ClipBodyTracker registered as pose source (pose FX)
→ playbackEngine.draftBodyPreviewActive = true
→ notifyDraftEffectChanged() → refreshCompositorMode() + repaintPausedPreview()
→ GPU compositor activates (draft is an activation gate; surface pre-mounted)
→ frame render: bodyMaskParamsFor()/buildBodyPoseDraws() read the draft (blocking=false)
→ BodyMaskFxStage shader pass / BodyPoseCanvasStage canvas pass
→ mask ready async → SubjectCutoutRegistry.onMaskReady → invalidateClip + repaintPausedPreview
→ pose ready → ClipBodyTracker.onPoseDetected → invalidateClip + repaintPausedPreview
```
During playback every frame re-renders and re-reads the draft; seek/pause/preset-switch paths all end in `notifyDraftEffectChanged`/`repaintPausedPreview`, and the render gate re-renders on generation bump.

## 4. Export contract (verified)

Export builds its own `GpuCompositionRenderer` on the encoder EGL surface, renders via `CompositionRenderGraph` with `deterministicMasks = true` (blocking inference), reads ONLY committed state (draft registries return null when `blocking`), prewarms pose timestamps before encode, keys masks by the deterministic 200 ms bucket, and mixes audio through `TimelineAudioMixer`. `ExportTrackingPrewarm` warms `BodyWarpRegistry.poseSource`; failures are recorded per frame via `TrackingHealth` instead of silently passing through.

## 5. Build verification (NEW — previously never done)

Environment used for this audit: Debian sandbox, 2 cores, 4 GB RAM.
- JDK: Temurin 21.0.13.1+2 (the distro JRE lacked `javac`; unit-test compilation requires the full JDK)
- Android SDK: platform `android-36.1`, build-tools 36.0.0, platform-tools, NDK `28.2.13676358`, CMake 3.22.1
- Gradle 9.3.1 wrapper

Commands executed (2026-12-09):
- `./gradlew :app:compileDebugKotlin --no-daemon` → **BUILD SUCCESSFUL** (3m 40s). The whole app module (≈6.5k Kotlin files of source including every Body Effects component) compiles with zero errors. This is the first time the Body Effects repair series has ever been compiled.
- `./gradlew :app:testDebugUnitTest --tests "com.example.engine.effects.master.*" --tests "com.example.engine.timeline.BodyEffectsTimelineEvaluatorTest"` → executed (results in `BODY_EFFECTS_IMPLEMENTATION_REPORT.md`).

Operational notes (sandbox-specific, not committed): the 4 GB machine OOM-killed the default `-Xmx4g` daemon; builds here run with `-Xmx2400m`/`--max-workers=2` and `--no-configuration-cache`.

## 6. Remaining risks (honest, unverified on a device)

- No emulator/device exists in this environment: pixel-level preview/export parity, shader output, ML model load success, mask stability, multi-person, thermal and performance claims remain unverified by execution. The instrumented suite (`BodyEffectsPipelineInstrumentedTest`, real-person GPU/export checks) exists for that purpose and was not run.
- Mask FX show nothing until the first segmentation completes (~100–500 ms); the panel says "Preparing the person mask…" during that window. A genuinely absent person or unavailable model shows explicit status with retry.
- Pose overlays render on the main clip only; overlay-clip pose targeting is a documented limitation.
- One committed Body effect per clip/category by design (replacing commits are intentional).
