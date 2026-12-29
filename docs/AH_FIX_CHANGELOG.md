# AH FIX CHANGELOG — 16-Agent Full Codebase Audit (2026-12-29)

Every file modified by this mission, what changed, and why. Bug IDs refer to
`docs/AH_BUG_REGISTER.md`. 39 production/test files modified, 4 files added.

## Production code

| # | File | Change | Why (bug IDs) |
|---|------|--------|----------------|
| 1 | `app/build.gradle.kts` | + `implementation(libs.androidx.exifinterface)` | AH-14 (shared EXIF support; also replaces zero-dependency workarounds) |
| 2 | `gradle/libs.versions.toml` | + `androidxExifInterface = "1.3.7"` + library entry | AH-14 |
| 3 | **NEW** `engine/media/ExifOrientation.kt` | Single source of truth for image EXIF orientation: `rotationDegrees`, `swapsDimensions`, `toUpright` (rotate + mirror variants, OOM-safe). QA round removed the unused `needsUprightDecode` helper (dead code) | AH-14 |
| 4 | `engine/media/MediaMetadataHelper.kt` | `imageMetadataFromBounds` now reports EXIF-upright dimensions (W/H swapped for 90/270) | AH-14 (canvas auto-aspect) |
| 5 | `engine/preview/PreviewCompositor.kt` | Image decode applies `ExifOrientation.toUpright` | AH-14 (compositor preview upright) |
| 6 | `engine/export/AsyncFramePipelineEngine.kt` | Export image decode applies `ExifOrientation.toUpright` | AH-14 (export upright, preview==export parity) |
| 7 | `engine/composition/gpu/GpuCompositionRenderer.kt` | (a) chroma/background image decode: bounded edge (1920) + EXIF-upright, replacing a full-resolution decode on the GL thread; (b) `isPostProcessShaderEffect` now delegates to `VideoEffectRenderer.hasGpuPostProcessShader`; (c) the 4 GPU matrix/motion call sites pass `excludeGpuShaderEffects = true`; (d) `MAX_IMAGE_EDGE` constant | AH-26, AH-08, AH-09 |
| 8 | `engine/composition/VideoEffectRenderer.kt` | + `hasGpuPostProcessShader()` (single-sourced shader exclusivity set, moved from the GPU renderer); `calculateEffectColorMatrix` + `calculateMotionTransform` gain `excludeGpuShaderEffects` (GPU path skips shader-backed types; canvas/player paths keep them) | AH-08, AH-09 |
| 9 | `engine/text/TextLayerRenderer.kt` | (a) all 7 `substring(0, charCount)` → `take(charCount)`; (b) preset path resets `animScale = 1f` (relative multiplier semantics) | AH-02, AH-13 |
| 10 | `engine/TimelineEngine.kt` | (a) `duplicateClips` accumulates on the working list, inserts at the host's CURRENT start, and stores the duplicate's TRUE offset for the effect-carry map (QA round fix); (b) `pasteClipsAtPlayhead` accumulates + routes overlay clips to the overlay lane; (c) `duplicateSelectedInternal` (Video) ripple-shifts downstream clips; (d) `trimClipLeft` re-packs the main lane; (e) `updateAudioVolumeKeyframe` records coalesced history; (f) `applyEffectToCurrentClip` / `removeEffectFromCurrentClip` strict `targetClipId` matching; (g) `extractAudioFromClip` produces an audible clip | AH-03, AH-04, AH-05, AH-23, AH-22, AH-17, AH-24 |
| 11 | `engine/timeline/TimelineTrackRules.kt` | `shiftTracks` includes `shapeClips` | AH-07 |
| 12 | `ui/StudioViewModel.kt` | (a) `applyTemplate` calls `timelineEngine.clearHistory()`; (b) retouch pill poller parks while the RETOUCH tab is inactive; (c) `onCleared` shuts down the mesh tracker via `RetouchSourceInstaller.shutdown()` | AH-06, AH-27, AH-20 |
| 13 | `com/ahstudio/face/tracking/ClipFaceTracker.kt` | Served-result age tracking (`lastServedAgeUs`), `servedFaceAgeUs` + `onSeek` overrides, `invalidate()` also clears ages | AH-12 |
| 14 | `com/ahstudio/face/deformation/FaceWarpRegistry.kt` | `FaceWarpFaceSource` + default `onSeek(clipId)` / `servedFaceAgeUs(clipId)` | AH-12 |
| 15 | `engine/composition/gpu/FaceWarpStage.kt` | Warp op strengths scaled by `RetouchServePolicy.strengthScale(servedAge)` | AH-12 |
| 16 | `engine/composition/gpu/FaceBeautyStage.kt` | `uSkin`/`uTeeth` scaled by the same serve-decay | AH-12 |
| 17 | `engine/composition/gpu/ArOverlayStage.kt` | One-strike session latch → 250 ms cooldown + retry (pattern port); context-loss resets the cooldown | AH-21 |
| 18a | `engine/ai/MotionTrackingAttach.kt` | `MotionFaceFallbackSource` forwards `onSeek` + `servedFaceAgeUs` to the primary tracker (QA round: the registry installs this wrapper, so the face-stack decay/seek fix was dead code without it) | AH-12 |
| 18 | `engine/retouch/detection/RetouchDetection.kt` | `onSeek` also invalidates the box face source; `RetouchSourceInstaller.shutdown()` added (process-wide mesh tracker teardown) | AH-12, AH-20 |
| 19 | `engine/retouch/mesh/ClipMeshTracker.kt` | `shutdown()` closes the per-clip retriever pools (`frames.close()`) | AH-20 |
| 20 | `com/ahstudio/face/core/FaceTrackingEngine.kt` | `shutdown()` closes the ML Kit detector client | AH-20 |
| 21 | `com/ahstudio/face/detection/MlKitFaceDetector.kt` | Per-client `Mutex` serializes `process()` (ML Kit inference-in-flight race) | AH-19 |
| 22 | `engine/effects/ClipBodyTracker.kt` | `detect()` awaits the detector-pool warm-up | AH-19 |
| 23 | `engine/ai/SmartMediaAnalysis.kt` | `planAutoReframe` awaits the warm-up | AH-19 |
| 24 | `engine/effects/master/EffectsEngine.kt` | BODY commit guard rejects pose presets on overlay targets with an honest error | AH-10 |
| 25 | `engine/captions/CaptionRenderSyncPolicy.kt` | GPU texture cache hash mixes `isItalic`, `isUnderline`, `animDurationMs` | AH-18 |
| 26 | `engine/preview/PreviewCoveragePolicy.kt` | + `hasColourKeyframes` coverage term (keyframed legacy colour forces the compositor) | AH-11 |
| 27 | `engine/playback/VideoPlaybackEngine.kt` | `scrubTo` throttles paused secondary-player syncs to ≥ 60 ms (constant in the existing companion) | AH-16 |
| 28 | `engine/export/AudioExportProcessor.kt` | wrongFormat fallback window returns `originSample = 0` (contract restored) | AH-01 |
| 29 | `engine/export/ExportForegroundService.kt` | Both total-promotion-failure branches: Log.e + `CrashReport.breadcrumb` + clean stop + no rethrow (export continues unanchored; same policy as `start()`) | AH-30 |
| 30 | `engine/audio/effects/AudioEffectsAudioProcessor.kt` | Sub-frame PCM tails dropped gracefully; missing chain built lazily from the delivered format | AH-25 |
| 31 | `data/repository/ProjectRepository.kt` | Crash-recovery serialization moved to `Dispatchers.Default` | AH-15 |
| 32 | `ui/screens/ExportedVideosScreen.kt` | Share intent guarded (`runCatching` + honest toast) | AH-29 |
| 33 | `res/xml/backup_rules.xml` | + exclude `ah_ai_security_config.xml` | AH-28 |
| 34 | `res/xml/data_extraction_rules.xml` | + exclude `ah_ai_security_config.xml` in cloud-backup AND device-transfer | AH-28 |
| 35 | `res/xml/file_paths.xml` | + `<external-files-path name="app_movies_fallback" path="Movies/VideoStudio/">` | AH-29 |

## Tests

| # | File | Change | Why |
|---|------|--------|-----|
| 36 | **NEW** `app/src/test/java/com/example/TimelineAuditFixRegressionTest.kt` | 8 regression tests: multi-select duplicate/paste round trips, overlay paste routing, single-duplicate ripple, shiftTracks shapes, left-trim packing, keyframe-drag undo, template-history isolation | AH-03..AH-07, AH-22, AH-23, AH-06 |
| 37 | **NEW** `app/src/test/java/com/example/engine/text/TextEntranceScaleRegressionTest.kt` | 7 tests: empty-text animation families, reveal still reveals, fade/slide scale identity, zoom multiplier composition, no-entrance identity | AH-02, AH-13 |
| 38 | **NEW** `app/src/test/java/com/example/engine/composition/VideoEffectRendererExclusivityTest.kt` | 5 tests pinning the shader-exclusivity rule both ways | AH-08, AH-09 |
| 39 | `app/src/test/java/com/example/engine/export/ExportForegroundServiceTest.kt` | Contract updated: "stops cleanly and degrades honestly" — asserts clean stop + visible Log.e (ShadowLog) + no process-killing throw, replacing the rethrow assertion | AH-30 |

## Intentionally NOT changed (with reasons)

- **Renderer-level features** (per-overlay pose placement, mesh-cache byte budget, compositor
  instance pooling, audio-only MP4 export, structural re-rate of the audio effect chain): these
  add or rewrite GL/coroutine pipelines that cannot be behaviour-verified on a device in this
  sandbox; implementing them unverifiable would violate the project's "never claim fixed without
  verification" rule. All are recorded in `AH_FINAL_RELEASE_READINESS.md`.
- **Deletion batch** (dead functions / dead files / unused deps / node_modules removal / caption
  package move / layering moves): pure-cleanup candidates verified by Agent 15, deliberately
  deferred to a standalone hygiene commit so this mission's diff stays behaviour-focused and
  reviewable. List preserved in `AH_COMPLETE_CODEBASE_AUDIT.md` § Cleanup backlog.
- **UI design**: untouched (hard rule). All fixes are engine/state/data-layer changes; the only
  UI-adjacent edits are the share-error toast and the (already-designed) panel behaviour via
  engine guards.


---

## Crash investigation (2026-12-29, post-audit follow-up)

Missions from the user's crash report; every fix is production code with regression tests.

| # | Crash | Root cause (one line) | Fix |
|---|---|---|---|
| CI-1 | `MediaCodec$CodecException: Fatal error: name is not set` | Live `getName()` on half-initialized codecs inside error/teardown paths; reaper logs threw before `release()` (codec-slot leak) | `MediaCodecGuard` (identity tracking + null-safe diagnostics + idempotent release); applied at all 6 generator sites |
| CI-2 | `FACE_MESH failed to initialize (NullPointerException)` | ML Kit component registry missing (manifest provider silently no-ops) + failure-latching `by lazy` detector | `MlKitBootstrap.ensureInitialized()` repair + `DetectorRetryGate` throttled retry in `AdvancedHumanAnalysis` and `MlKitDetectorPool` |
| CI-3 | Export uncancellable after a duplicate start | Session state reset BEFORE the single-session CAS | CAS-first ordering via `ExportSessionGuard`; contract unit-tested |

New files: `engine/export/MediaCodecGuard.kt`, `engine/export/ExportSessionGuard.kt`,
`engine/ai/MlKitBootstrap.kt`, plus tests `MediaCodecGuardTest`, `FaceMeshDetectorRecoveryTest`,
`ExportSessionGuardTest` (18 tests total). Report: `docs/AH_CRASH_INVESTIGATION.md`.
