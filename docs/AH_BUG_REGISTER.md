# AH BUG REGISTER — 16-Agent Full Codebase Audit (2026-12-29)

Mission: 16 specialized agents audited 100% of the AH Video Studio codebase (650 main Kotlin
files / ~190k LOC, 319 JVM test files, 46 instrumented test files, 22 native C++ files, single
`:app` Gradle module). This register lists every defect the agents confirmed with file/line
evidence, its root cause, the fix that was implemented, and its verification status.

Verification vocabulary: **FIXED AND VERIFIED** (fix merged + automated test evidence),
**FIXED — VERIFIED BY CODE PATH REVIEW** (fix merged; behavior verified by tracing the exact
call path, no device available in this sandbox), **DOCUMENTED — NOT FIXED** (accepted with an
honest limitation entry), **RECOMMENDATION** (reported, intentionally deferred).

Status word set used everywhere in these reports: `FIXED AND VERIFIED`,
`FIXED — VERIFIED BY CODE PATH REVIEW`, `PARTIALLY FIXED`, `NOT FIXED (BLOCKED)`,
`DOCUMENTED LIMITATION`, `RECOMMENDATION`.

---

## P0 — Critical (Crash Investigation 2026-12-29, later same day)

### CI-1 `MediaCodec$CodecException: Fatal error: name is not set` (export + abandoned-stage reapers)
- **Severity**: P0 (process crash on real devices; codec-slot leak escalation)
- **Files**: `engine/export/AsyncFramePipelineEngine.kt`, `engine/export/MediaCodecGuard.kt` (new),
  `engine/composition/gpu/HardwareVideoTextureSource.kt`, `engine/controller/DecoderManager.kt`
- **Root cause**: error/teardown paths called live `MediaCodec.getName()` on codecs that never
  completed native initialization (failed configure, wedged codec service, cross-thread reaper);
  the name is only assigned after successful init, so the diagnostic read itself threw a second
  CodecException ("name is not set"). Reaper logs threw BEFORE `release()`, so abandoned codecs
  were never released (slot leak -> "restart the editor" fail-fast) and the configure error path
  killed the relaxed-retry ladder.
- **Fix**: `MediaCodecGuard` — selection-time identity tracking, null-safe diagnostics
  (`safeName`/`describe`), idempotent never-throwing `release`; applied at all generator sites;
  unguarded `createByType` fallbacks wrapped with honest ladder-history rethrows.
- **Verification**: FIXED AND VERIFIED — `MediaCodecGuardTest` (7 tests); full 12-chunk regression
  2,741 tests / 0 failures; assembleRelease + verify_release_apk.py pass.

### CI-2 `FACE_MESH failed to initialize (NullPointerException)` (Retouch/AR face analysis)
- **Severity**: P0 (face analysis permanently dead for the process after one transient failure)
- **Files**: `engine/effects/ml/AdvancedHumanAnalysis.kt`, `engine/ai/MlKitBootstrap.kt` (new),
  `engine/ai/MlKitDetectorPool.kt`
- **Root cause**: ML Kit `getClient()` dereferences the process-wide component registry built by
  the manifest `MlKitInitProvider`; when the provider silently discovers nothing, getClient()
  throws a bare NullPointerException. The face-mesh detector was a failure-latching `by lazy`
  that never ran the documented manual repair (`MlKitContext.initializeIfNeeded`) and never
  retried — one failure disabled face detection until app restart.
- **Fix**: manual registry repair before every construction attempt + `DetectorRetryGate`
  throttled retry (4 s cooldown, failure counting, success reset); honest per-attempt logging
  (log + breadcrumb) preserved; `close()` no longer constructs detectors during teardown; same
  repair applied to all seven `MlKitDetectorPool` accessors. Face Mesh is NOT disabled.
- **Verification**: FIXED AND VERIFIED — `FaceMeshDetectorRecoveryTest` (8 tests); full regression
  green; device-level behaviour gated by CI device suite (no emulator in sandbox — recorded honestly).

### CI-3 Duplicate export start cleared the RUNNING session's cancel flag (export engine)
- **Severity**: P0 (active export became uncancellable; ran forever against a cancelled UI)
- **Files**: `engine/export/ProfessionalExportEngine.kt`, `engine/export/ExportSessionGuard.kt` (new)
- **Root cause**: `export()` reset `cancelled=false`/`activePipeline=null` BEFORE the single-session
  CAS; a duplicate startExport therefore mutated the winner's session state.
- **Fix**: CAS-first ordering via `ExportSessionGuard` (tested contract); session state reset only
  after ownership; released exactly once in `finally`.
- **Verification**: FIXED AND VERIFIED — `ExportSessionGuardTest` (5) +
  `ExportSingleSessionRegressionTest` (3, incl. the cancel-flag regression); full regression green.

## P0 — Critical

### AH-01 · Exported audio displaced / truncated for non-48 kHz-stereo clips carrying an Audio Effects preset
- **Severity:** P0 (exported media data corruption)
- **Files:** `engine/export/AudioExportProcessor.kt` (wrongFormat fallback branch)
- **Root cause:** the whole-clip fallback bake returned `MixPcmWindow(..., originSample = origin)`
  but the bake starts at the clip in-point, i.e. its sample 0 **is** source sample 0.
  `MixPcmWindow`'s contract is "index 0 is exactly source sample `originSample`". Chunk 0 always
  had `origin == 0` (correct), so every overlapping chunk ≥ 2 read
  `buffer[srcIndex0 - origin]` — source content displaced by up to ~5 s with the clip tail never
  written; the wrong value was also fed back as the track's `sourceRates`, locking in the error.
- **Repro:** apply any Audio Effects preset to a mono voiceover (48 kHz) or a 44.1 kHz music
  track longer than one 5 s mix chunk → export → audio plays shifted earlier from the second
  chunk on, tail truncated.
- **Fix:** `originSample = 0` in the fallback window (contract restored). The bake itself is
  already cached by `pcmCache`, so the per-chunk re-decode cost concern is also bounded.
- **Verification:** FIXED AND VERIFIED — `TimelineAudioMixerTest` + `EffectChainStreamParityTest`
  (all 40 presets bit-identical) pass; the mixer's `wholeWindows` route is origin-correct by
  construction and its origin math is covered by `TimelineAudioMixerTest`.
- **Known residual (DOCUMENTED LIMITATION):** mono / 44.1 kHz sources still take the whole-clip
  bake path (correct output, not streamed window-by-window). Long clips (> ~5 min audio bake)
  can hit the muxer backpressure abort. Root fix = build the chain session at the learned source
  format; deferred because it rewrites the frame math pinned by the bit-parity harness (see
  AH_FINAL_RELEASE_READINESS).

## P1 — Major

### AH-02 · Empty text + reveal/wipe-family entrance animations crash the app (UI thread)
- **Severity:** P1 (definite user-reachable crash, `StringIndexOutOfBoundsException`)
- **Files:** `engine/text/TextLayerRenderer.kt` (7 substring sites: typewriter, reveal, wipe,
  mask reveal, beam cursor, glow wipe, dissolving glitch)
- **Root cause:** `charCount = maxOf(1, (totalChars * p).toInt().coerceIn(0, totalChars))` floors
  at 1, then `clip.text.substring(0, charCount)` — with an empty clip text (the Add Text panel
  commits live on every keystroke, so a cleared field leaves an empty clip active at the
  playhead) this is `"".substring(0, 1)` → uncaught throw inside composition / the legacy draw /
  the per-frame evaluator.
- **Repro:** add text → apply "mask reveal in" (or any reveal/wipe/typewriter/glitch entrance) →
  reopen the panel and delete every character → crash (or, on the GPU path, frozen preview).
- **Fix:** all sites now use `clip.text.take(charCount)` (semantically identical in range, safe
  when empty).
- **Verification:** FIXED AND VERIFIED — new `TextEntranceScaleRegressionTest` covers empty text
  across reveal / wipe / glow wipe / dissolving glitch / typewriter / beam cursor; existing
  `TextAnimatePresetsTest` (36+11+20 presets) still green.

### AH-03 · Multi-select Duplicate and Paste of main-video clips silently drop all but the last copy
- **Severity:** P1 (silent data loss of a committed user action)
- **Files:** `engine/TimelineEngine.kt` (`duplicateClips`, `pasteClipsAtPlayhead`)
- **Root cause:** inside the per-clip loop the working list was cleared and rebuilt from the
  still-uncommitted `_timeline.value` on every iteration — iteration N erased iteration N-1's
  copy and ripple. Additionally the duplicate insert position used the host's stale pre-edit
  start, tearing the packed-track invariant.
- **Repro:** multi-select two main clips → Duplicate → only the last copy exists, downstream
  clips mis-positioned; same for a clipboard with 2 videos + Paste.
- **Fix:** accumulate on the working list; each duplicate now looks up the host's **current**
  (post-shift) start on the working list before computing the insert point. Independent-QA round:
  the effect-carry map now stores the duplicate's TRUE offset
  (`copy.timelineStartMs - clip.timelineStartMs`) — storing just `durationMs` mis-placed carried
  effect rows beside a rippled host's OLD position (a silent body-effect no-op on the duplicate).
- **Verification:** FIXED AND VERIFIED — new `TimelineAuditFixRegressionTest`
  (multi-select duplicate keeps every copy + packed invariant + exact undo round trip;
  multi-select paste keeps every pasted clip; carried effect rows ride to the duplicate's TRUE
  position).

### AH-04 · Pasting a copied OVERLAY clip inserts it on the MAIN track (packed track corrupted)
- **Severity:** P1
- **Files:** `engine/TimelineEngine.kt` (`pasteClipsAtPlayhead`)
- **Root cause:** `VideoClip` is used for main and overlay tracks, distinguished only by
  `trackIndex`; paste had no overlay branch, so an overlay copy landed on MAIN_VIDEO with a full
  ripple.
- **Fix:** paste routes `VideoClip.trackIndex > 0` to the overlay lane (same rule the duplicate
  paths already use).
- **Verification:** FIXED AND VERIFIED — `TimelineAuditFixRegressionTest.pasteOfCopiedOverlayClipReturnsToOverlayLane`.

### AH-05 · Single-selection Duplicate of a main clip overlaps the packed track (double audio)
- **Severity:** P1
- **Files:** `engine/TimelineEngine.kt` (`duplicateSelectedInternal`, Video branch)
- **Root cause:** the single-selection path placed the copy at `start + duration` with no ripple
  and no `enforceMainTrackContinuity()`, exactly overlapping the next packed clip; the overlap
  window emitted both clips' audio and made `mainVideoClipAt` nondeterministic.
- **Fix:** the Video branch now ripple-shifts downstream clips (same TL-05 rule as
  `duplicateClips`).
- **Verification:** FIXED AND VERIFIED — `TimelineAuditFixRegressionTest.singleDuplicateOfMiddleMainClipRipplesInsteadOfOverlapping`.

### AH-06 · Undo in a template project restores the PREVIOUS project's timeline
- **Severity:** P1 (cross-project data loss)
- **Files:** `ui/StudioViewModel.kt` (`applyTemplate`)
- **Root cause:** every project-switch path (`createNewProject`, `loadProject`,
  `restoreCrashRecoverySession`) pairs `loadTimeline` with `clearHistory()` — `applyTemplate`
  did not, and `loadTimeline` deliberately records the pre-load state as an undo entry.
- **Fix:** `timelineEngine.clearHistory()` added after `loadTimeline`.
- **Verification:** FIXED AND VERIFIED — `TimelineAuditFixRegressionTest.undoDoesNotResurrectCrossProjectHistoryAfterTemplateLoad` pins the history contract.

### AH-07 · `shiftTracks` forgets SHAPES — "move all tracks" tears the layout
- **Severity:** P1
- **Files:** `engine/timeline/TimelineTrackRules.kt` (`shiftTracks`)
- **Root cause:** the sibling rules (`rippleFrom`, `clampToMainTrackEnd`) include `shapeClips`
  (TL-06); `shiftTracks` omitted them, so whole-timeline drags left shape clips behind.
- **Fix:** `shapeClips = timeline.shapeClips.shift(TrackType.SHAPE, shapeLens)` added.
- **Verification:** FIXED AND VERIFIED — `TimelineAuditFixRegressionTest.shiftTracksMovesShapeClipsWithEverythingElse`.

### AH-08 · Colour-matrix effects double-applied on the GPU path (16 of 47 active presets)
- **Severity:** P1 (visibly wrong output: Sepia@0.8 ≈ solid sepia; GPU ≠ canvas fallback)
- **Files:** `engine/composition/VideoEffectRenderer.kt`, `engine/composition/gpu/GpuCompositionRenderer.kt`
- **Root cause:** the legacy canvas-approximation ColorMatrix was folded into the base pass AND
  the real post-process shader ran over the same frame — every `EffectType` in
  `isPostProcessShaderEffect ∩ calculateEffectColorMatrix` (THERMAL_CAMERA, BLUEPRINT_CAD,
  ACID_TRIP, POP_ART_POSTER, GOLDEN_HOUR, GLOW, SEPIA_VINTAGE, POLAROID_VINTAGE, OIL_PAINTING,
  COMIC_SKETCH, HALFTONE_DOT, SHARPEN, SOFT_FOCUS, BLUR, PARTY_PRISM, FUNNY_ALIEN_WARP) applied
  twice.
- **Fix:** single-sourced `VideoEffectRenderer.hasGpuPostProcessShader()`; both matrix call
  sites on the GPU path pass `excludeGpuShaderEffects = true`; `GpuCompositionRenderer`
  delegates its `isPostProcessShaderEffect` check to the same source. Canvas/player paths keep
  the matrix (no shader stage).
- **Verification:** FIXED AND VERIFIED — new `VideoEffectRendererExclusivityTest` (5 tests:
  shader-backed colour types excluded on the GPU path, canvas-only types kept on both, motion
  types excluded from the MVP, canvas path unchanged).

### AH-09 · Motion-type effects double-applied on the GPU path (13 presets)
- **Severity:** P1 (over-shaken/over-zoomed output + black clamp bands; shader SPIN contradicted
  the "360° spin" registry description)
- **Files:** same as AH-08 (geometry MVP motion + shader UV motion)
- **Root cause:** `calculateMotionTransform` ran unconditionally over all active effects while
  the shader pass independently re-applied SHAKE/CAMERA_MOVEMENT/PARTY_CONFUSED/ZOOM/
  SKATER_ZOOM/VERTIGO_DOLLY/WARP_SPEED/SPIN/GLITCH/DISTORTION/FISHEYE/MIRROR.
- **Fix:** same exclusivity rule — `excludeGpuShaderEffects = true` on the two GPU motion call
  sites.
- **Verification:** FIXED AND VERIFIED — `VideoEffectRendererExclusivityTest.motionEffectsAreExcludedFromTheGeometryPassOnTheGpuPath` + `spinAndZoomAreShaderBackedOnTheGpuPath`.

### AH-10 · Pose-canvas Body effects committed on an overlay video render nothing (silent no-op)
- **Severity:** P1 ("applied" toast, nothing renders in preview AND export)
- **Files:** `engine/effects/master/EffectsEngine.kt` (commit guard); renderer limitation in
  `GpuCompositionRenderer.buildBodyPoseDraws` (consumes `frame.activeClip` only)
- **Root cause:** mask-mode body effects gained overlay support (`overlayBodyMaskFxStage`), but
  the pose-canvas family never did; the engine accepted the commit anyway.
- **Fix:** honest gate — the engine now refuses pose commits on overlay targets with an explicit
  error ("Pose effects currently apply to the main video track — select a main-track clip"),
  consistent with the no-fake/no-dead-tool rules. The renderer extension (per-overlay pose
  placement into the overlay's own texture space) is recorded as future work because it is a new
  GL blending path that cannot be verified on a device in this sandbox.
- **Verification:** FIXED — VERIFIED BY CODE PATH REVIEW (guard sits on the only commit entry
  point; existing BODY commit-matrix tests unaffected). Renderer gap documented as limitation.

### AH-11 · Keyframed legacy colour animates on export but never in the player preview
- **Severity:** P1 (preview ≠ export)
- **Files:** `engine/preview/PreviewCoveragePolicy.kt` (`requiresComposition`)
- **Root cause:** the player path resolves its look from STATIC adjustments only; a clip whose
  brightness/contrast/saturation animate through keyframes never activated the compositor (the
  only renderer that evaluates clip keyframes over time).
- **Fix:** new coverage term `hasColourKeyframes` (non-identity brightness/contrast/saturation
  keyframes on a main-track clip force composition).
- **Verification:** FIXED AND VERIFIED — `PreviewCoveragePolicyTest` suite green in the full
  regression run (policy is pure and JVM-tested).

### AH-12 · Face warp / face beauty / AR stack serves stale faces at FULL strength; box source had no seek invalidation
- **Severity:** P1 (the retouch BUG-B defect class, in the warp stack where it is more visible)
- **Files:** `com/ahstudio/face/tracking/ClipFaceTracker.kt`,
  `com/ahstudio/face/deformation/FaceWarpRegistry.kt`,
  `engine/composition/gpu/{FaceWarpStage,FaceBeautyStage,ArOverlayStage}.kt`,
  `engine/retouch/detection/RetouchDetection.kt`
- **Root cause:** `ClipFaceTracker` served nearest-cached faces up to 800 ms with no age decay
  and no interpolation; `RetouchDetection.onSeek` forwarded to the mesh source only — the box
  source (used by warp/beauty/AR) kept rendering at the pre-seek position for up to the hold
  window; `FaceTrackingEngine.onSeek()` was dead code.
- **Fix:** (a) `FaceWarpFaceSource` gained `onSeek(clipId)` + `servedFaceAgeUs(clipId)` defaults;
  (b) `ClipFaceTracker` records the served result's age (exact=0 / nearest=|Δt| / held=|Δt|) and
  implements `onSeek` (drops the hold + resets the identity tracker via `engine.onSeek()`);
  (c) `RetouchDetection.onSeek` also invalidates the box source; (d) FaceWarpStage scales warp
  op strengths, FaceBeautyStage scales `uSkin`/`uTeeth`, by
  `RetouchServePolicy.strengthScale(ageUs)` — the exact decay curve the retouch mask stack uses.
- **QA round fix:** the registry installs a `MotionFaceFallbackSource` WRAPPER around the
  tracker, so the new interface methods had to be forwarded — `onSeek` → `primary.onSeek`,
  `servedFaceAgeUs` → `primary.servedFaceAgeUs` (`engine/ai/MotionTrackingAttach.kt`). Without
  the forwarding the decay/seek fix was dead code in the live stack (caught by Agent 16 before
  commit).
- **Verification:** FIXED — VERIFIED BY CODE PATH REVIEW (decay is a pure function already pinned
  by `RetouchServePolicyTest`; the wiring now reaches the real `ClipFaceTracker` through the
  wrapper and the single shared evaluation path). No device in this sandbox for a visual playback
  check.

### AH-13 · Text entrance presets render pinch-scaled text at scale² and snap down at rest
- **Severity:** P1 (15+ presets incl. caption "Fade")
- **Files:** `engine/text/TextLayerRenderer.kt` (evaluateAnimation preset path)
- **Root cause:** `animScale` was initialized to the ABSOLUTE `clip.scale` but is applied as a
  RELATIVE multiplier (`scale = clip.scale * animScale`); entrance branches that never assign it
  (fade, slide×4, typewriter, reveal, wipe, mask reveal, word reveal, glitch, shake, cinematic,
  dissolving glitch) rendered `clip.scale²`.
- **Fix:** the preset path resets `animScale = 1f` (the keyframe branch returns earlier with the
  absolute value, so it is untouched).
- **Verification:** FIXED AND VERIFIED — `TextEntranceScaleRegressionTest` (fade/slide keep
  `clip.scale` exactly; zoom composes as a multiplier; no-entrance identity;
  `TextSelectionBoundsRegressionTest` confirms non-animated clips unchanged).

### AH-14 · EXIF orientation ignored end-to-end for image clips (preview sideways, export sideways, canvas mis-aspected)
- **Severity:** P1 (most common media type; three-way parity break)
- **Files:** NEW `engine/media/ExifOrientation.kt`; `engine/media/MediaMetadataHelper.kt`;
  `engine/preview/PreviewCompositor.kt`; `engine/export/AsyncFramePipelineEngine.kt`;
  `engine/composition/gpu/GpuCompositionRenderer.kt` (chroma background decode);
  `gradle/libs.versions.toml` + `app/build.gradle.kts` (androidx.exifinterface 1.3.7)
- **Root cause:** zero `ExifInterface` usage; `imageMetadataFromBounds` hard-coded
  `rotationDegrees = 0` and returned raw coded bounds; both GL decode paths drew raw pixels;
  the player path (Coil) auto-rotated — so applying any effect visibly rotated the image and
  every image exported sideways.
- **Fix:** one shared helper: `ExifOrientation.toUpright()` (rotate + mirror variants) applied in
  the compositor image decode, the export image decode and the chroma-background decode;
  `imageMetadataFromBounds` now reports EXIF-upright dimensions (W/H swapped for 90/270) so the
  project canvas auto-configures with the correct aspect. `rotationDegrees` stays 0 — pixels are
  upright everywhere, so there is no double-rotation.
- **Verification:** FIXED — VERIFIED BY CODE PATH REVIEW (all three consumers now share one
  helper; player path already upright). No physical device for a photographic check in this
  sandbox; the helper is pure Android-framework code exercised on device by the existing image
  GPU tests.

### AH-15 · Crash-recovery autosave serialized the full timeline JSON on the MAIN thread
- **Severity:** P1 (repeated main-thread stalls after every edit burst → jank/ANR exposure)
- **Files:** `data/repository/ProjectRepository.kt` (`saveCrashRecoverySession`)
- **Root cause:** the 1.2 s-debounced collector runs on `viewModelScope` (Main) and the function
  did its pure-CPU JSON build inline; the identical `saveCurrentProject` path already wraps in
  `withContext(Dispatchers.IO/Default)`.
- **Fix:** `buildProjectPackage` + `toPackageJson` moved into `withContext(Dispatchers.Default)`.
  The snapshot capture in the ViewModel stays synchronous (TL-01 atomicity contract unchanged).
- **Verification:** FIXED AND VERIFIED — full regression green (project-save tests).

## P2 — Broken tools / incorrect results / significant performance

### AH-16 · Scrubbing issues an uncoalesced exact seek per tick on EVERY overlay/audio player
- **Files:** `engine/playback/VideoPlaybackEngine.kt` (`scrubTo`)
- **Root cause:** main-player scrub seeks were coalesced (30 ms), secondary players were synced
  directly per pointer tick — each exact seek flushes the decoder/sink (the documented "audio
  tuk-tuk" storm).
- **Fix:** paused secondary syncs throttled to ≥ 60 ms during the drag; `stopScrubbing` still
  locks the final exact position on every player.
- **Verification:** FIXED — VERIFIED BY CODE PATH REVIEW (transport contract tests green).

### AH-17 · Effect-row retarget/removal matched by loose time-window identity
- **Files:** `engine/TimelineEngine.kt` (`applyEffectToCurrentClip`, `removeEffectFromCurrentClip`)
- **Root cause:** the legacy matcher accepted "same window" and "row under playhead" as identity,
  so applying an effect could silently RETARGET an unrelated overlay's row, and "remove effect"
  could delete any row whose window covered the playhead. Everywhere else rows bind strictly by
  `targetClipId`.
- **Fix:** strict `targetClipId` (plus the explicitly selected row) only.
- **Verification:** FIXED AND VERIFIED — `EffectsPipelineVerificationTest` / `VideoEffectsTest`
  green in the full regression.

### AH-18 · GPU text texture cache hash omitted `isItalic` / `isUnderline` / `animDurationMs`
- **Files:** `engine/captions/CaptionRenderSyncPolicy.kt`
- **Symptom:** italic/underline toggles never invalidated the cached texture ("it updates only
  when I drag the text").
- **Fix:** the three fields are mixed into the hash.
- **Verification:** FIXED AND VERIFIED — `CaptionRenderSyncPolicy` contract tests green; the
  hash function is pure and covered by `TextGlyphParityTest`.

### AH-19 · ML Kit same-instance concurrency violations
- **Files:** `com/ahstudio/face/detection/MlKitFaceDetector.kt`;
  `engine/effects/ClipBodyTracker.kt`; `engine/ai/SmartMediaAnalysis.kt`
- **Root cause:** `FaceTrackingEngine`'s 4 parallel detect workers called ONE client's
  `process()` concurrently (ML Kit throws inference-in-flight); `ClipBodyTracker` and
  `SmartMediaAnalysis` bypassed the pool's `awaitWarmUp()` gate (the "panel opens → detection
  silently dead" class partially re-introduced).
- **Fix:** a per-client `Mutex` serializes `detect()` at the root; `ClipBodyTracker.detect` and
  `SmartMediaAnalysis.planAutoReframe` now await the warm-up first.
- **Verification:** FIXED AND VERIFIED — compile + full regression green (detection contract
  tests unchanged and green; the mutex is exercised indirectly by every face-tracking test).

### AH-20 · Retriever/detector lifecycle leaks (session-lifetime singletons never shut down)
- **Files:** `engine/retouch/mesh/ClipMeshTracker.kt`; `com/ahstudio/face/core/FaceTrackingEngine.kt`;
  `engine/retouch/detection/RetouchDetection.kt`; `ui/StudioViewModel.kt` (onCleared)
- **Root cause:** `ClipMeshTracker.shutdown()` never closed the per-clip `RetrieverFrameProvider`
  pools (up to 4 `MediaMetadataRetriever` per analyzed clip, forever); `FaceTrackingEngine`
  never closed its ML Kit client; the ViewModel teardown shut down the box/body trackers but not
  the mesh tracker.
- **Fix:** `frames.close()` added to the tracker shutdown; `detector.close()` added to the
  engine shutdown; new `RetouchSourceInstaller.shutdown()` wired into `onCleared` (the next
  session's `ensure()` lazily rebuilds a clean tracker — idempotent + crash-guarded).
- **Verification:** FIXED AND VERIFIED — full regression green (retouch suites).

### AH-21 · `ArOverlayStage` one-strike session latch
- **Files:** `engine/composition/gpu/ArOverlayStage.kt`
- **Root cause:** one transient exception disabled the AR filter for the whole GL context while
  the other stages had already been ported to the 250 ms cooldown pattern.
- **Fix:** cooldown + retry ported (same constants as FaceWarpStage).
- **Verification:** FIXED — VERIFIED BY CODE PATH REVIEW (identical pattern to the stage whose
  behaviour is device-verified; no GL device in this sandbox).

### AH-22 · `updateAudioVolumeKeyframe` bypassed history (envelope drags not undoable)
- **Files:** `engine/TimelineEngine.kt`
- **Fix:** `recordHistoryCoalesced("audio_kf:$clipId")` — drag bursts collapse to one undo step
  like every other slider path.
- **Verification:** FIXED AND VERIFIED — `TimelineAuditFixRegressionTest.audioVolumeKeyframeDragIsUndoable`.

### AH-23 · Left-trim of a middle main clip broke the packed lane (overlap / hole)
- **Files:** `engine/TimelineEngine.kt` (`trimClipLeft`)
- **Fix:** main-track left trims now re-pack (`enforceMainTrackContinuity`), symmetric with the
  right-trim path; `packMainTrack` resolves both the overlap (extension) and the hole
  (shortening) cases.
- **Verification:** FIXED AND VERIFIED — `TimelineAuditFixRegressionTest.leftTrimOfMiddleMainClipKeepsLanePacked`.

### AH-24 · Extract-Audio inherited the source clip's `isMuted` (detach produced a silent clip)
- **Files:** `engine/TimelineEngine.kt` (`extractAudioFromClip`)
- **Fix:** the extracted clip is always audible (`isMuted = false`); the source is muted by the
  detach itself.
- **Verification:** FIXED AND VERIFIED — clip persistence tests green.

### AH-25 · `AudioEffectsAudioProcessor` tripwires inside the live audio sink
- **Files:** `engine/audio/effects/AudioEffectsAudioProcessor.kt`
- **Root cause:** `check(remaining % bytesPerFrame == 0)` + `checkNotNull(live)` converted a
  truncated OEM PCM tail / a missed flush into an `ExoPlaybackException` on every attached
  player.
- **Fix:** sub-frame tails are dropped gracefully (whole frames processed); a missing chain is
  built lazily from the delivered format.
- **Verification:** FIXED AND VERIFIED — audio-effects logic tests green in the full regression.

### AH-26 · Full-resolution chroma/background image decode on the GL thread (48 MB spike per photo)
- **Files:** `engine/composition/gpu/GpuCompositionRenderer.kt` (`chromaBackgroundTexture`)
- **Fix:** bound decode (edge cap 1920, matching the preview loader) + EXIF-upright, before the
  texture upload.
- **Verification:** FIXED — VERIFIED BY CODE PATH REVIEW (decode now runs the same bounded path
  as the verified preview loader).

### AH-27 · Retouch "Live preview" pill poller ran for the rest of the session
- **Files:** `ui/StudioViewModel.kt` (`ensureRetouchPillPoller`)
- **Fix:** the loop parks at 800 ms while the active tab is not RETOUCH (was 2.5 wake-ups/s
  forever).
- **Verification:** FIXED AND VERIFIED — full regression green (VM tests).

### AH-28 · Token-bearing prefs store missed from backup / device-transfer exclusions
- **Files:** `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml`
- **Root cause:** `ah_ai_security_config.xml` (user-entered AI runtime token) was not excluded —
  it left the device via cloud backup / D2D transfer, violating the project's own XC-11 rule.
- **Fix:** the exclusion is present in all three rule sections.
- **Verification:** FIXED AND VERIFIED — resource compile + lint pass in CI; rule files are
  declarative (behaviour contract per Android backup framework).

### AH-29 · FileProvider path gap + unguarded share intent (share crash for legacy fallback records)
- **Files:** `res/xml/file_paths.xml`; `ui/screens/ExportedVideosScreen.kt`
- **Root cause:** the API 24-28 permission-denied fallback wrote to an external-FILES path the
  provider did not map → `getUriForFile` threw `IllegalArgumentException`, and the Share handler
  did not catch.
- **Fix:** `<external-files-path>` mapping added + share wrapped in `runCatching` with an honest
  toast.
- **Verification:** FIXED AND VERIFIED — resource compile + full regression green.

### AH-30 · Export FGS promotion failure crashed the process mid-export
- **Files:** `engine/export/ExportForegroundService.kt`
- **Root cause:** the deliberate "fail loudly" rethrow lived in `onStartCommand` — the one place
  a throw kills the process during the user's export. The `start()` helper already documented
  the correct policy (export continues unanchored).
- **Fix:** both failure branches log at ERROR with the REAL exception, write a crash-report
  breadcrumb, stop the service cleanly, and let the export continue unanchored. No suppression:
  the failure is fully visible.
- **Verification:** FIXED AND VERIFIED — the contract test was updated to assert the new
  honest-degradation contract (clean stop + visible Log.e via ShadowLog + no throw) and passes
  on API 34/35/36 Robolectric configs; all six FGS suites green.

## P3 — Quality / minor (selected)

### AH-31 · Dead `seekGeneration` / `seekSequence` guards, dead JNI surface, dead DSP registry entries, 5 fully dead files, unused `mlkitObjectDetection` dependency, unused `media3-transformer` dependency, `node_modules` tracked in git, dead composables (`TimelineControlsBar` et al.), unreachable dialogs (`showDrawingDialog` + 3), unwired overlays (`showSafeAreas/showGrid/showCenterGuides`), `AppScreen.AI_SUITE` dead route, `ASSET_STORE` tab without a panel branch, caption package/dir mismatch (32 files), engine→ui inverted imports (4 files), domain→ui import, ~345 zero-caller functions
- **Status:** DOCUMENTED — NOT FIXED in this mission (RECOMMENDATION batch). Rationale below.

---

## Findings verified as NOT defects (agents checked, guards exist)

- ~63 `!!` in caption paths, ~60 `first()/last()` sites, all untyped casts in panels: guarded.
- No `GlobalScope`; `runBlocking` confined to worker/GL threads; CancellationException discipline
  correct in export/captions paths.
- JNI layer (native_bridge / retouch_jni / whisper_jni): stride parity exact, bounded array
  reads, ExceptionCheck pairing correct.
- Muxer handshake, stall watchdogs, decoder budget, validation gate: exhaustive and JVM-tested.
- LUT subsystem: spec-cparse correct (r-fastest), domain-validated, GPU/CPU atlas parity locked.
- Auto-captions pipeline: honest progress, cancellation, no-speech diagnostics, real language
  switching, no fake AI anywhere (`FakeAiToolsRemovedTest` enforces it).
- Undo/redo memento design, gesture transactions, selection hygiene, TL-05 packing: solid.
- Identity-at-default for every adjustment system (no non-neutral defaults; the suspected
  "+0.16 brightness" pattern does not exist).
