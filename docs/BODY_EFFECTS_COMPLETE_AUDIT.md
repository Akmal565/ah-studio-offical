# Body Effects audit — 2026-12-08

## Status and scope

Static source investigation and targeted fixes, **not a completed device audit**. This environment has neither Java nor an Android SDK/device. The reported universal failure cannot be conclusively attributed to a single cause without device logs and frame-level verification. No claim is made that the acceptance criteria are met. In particular, no GPU, ML, playback, export, performance, or save/reopen test was run here.

## Architecture and relevant sources

- Navigation and panel: `domain/model/EditorToolItem.kt`, `ui/components/effects/EffectsPanels.kt`; `ui/StudioViewModel.kt` owns draft previews, target selection, asynchronous model callbacks and paused-frame repaint.
- Catalog and state: `engine/effects/master/MasterEffectRegistry.kt`, `BodyEffectKinds.kt`, `EffectsEngine.kt`; timeline `EffectClip`, keyframes and `EffectType` in `domain/model/TimelineModels.kt`. The active catalog has five mask modes and five pose overlays. Legacy effect types and rendering code remain for old projects; they were not removed. The panel commits one body preset per target/category; stacking multiple body presets on one clip is not supported by this workflow.
- Frame evaluation and history: `engine/timeline/TimelineEvaluator.kt`, `TimelineFrameState.kt`, `TimelineClipVisibility.kt`, `engine/TimelineEngine.kt`; project storage uses `data/repository/ProjectRepository.kt` and `TimelineSerializer`. `EffectsEngine` uses timeline mutations for commit/remove and replacement; replacements can comprise multiple history steps.
- Preview: `engine/playback/VideoPlaybackEngine.kt`, `engine/preview/PreviewCompositionPolicy.kt`, `PreviewCoveragePolicy.kt`, `PreviewCompositor.kt`. A draft is published outside the timeline and explicitly forces compositor activation; committed effects also require the compositor. Media3's plain player path cannot render these stages. Failed compositor activation may fall back to the player, so it remains important to inspect logs and device failure handling.
- GPU: `engine/composition/gpu/GpuCompositionRenderer.kt`, `BodyMaskFxStage.kt`, `SubjectCutoutStage.kt`, `BodyPoseCanvasStage.kt`, `BodyWarpStage.kt`. The mask stage runs an actual shader on the source texture and segmentation texture, with FBO and GL-state handling. Pose overlays use detected landmarks on a canvas texture. GL failures and unavailable masks pass through unchanged; compilation, uniforms, texture bindings and lifecycle have not been validated on a driver in this environment.
- ML: `engine/effects/ClipBodyTracker.kt`, `BodyReshape.kt`, `engine/ai/MlKitDetectorPool.kt`, `engine/ai/cutout/SubjectMaskWorker.kt`, `SubjectCutout.kt`, `BodyPersonPresenceProbe.kt`. Accurate ML Kit pose detection uses single-image inference, timestamped pose cache and bounded preview coasting. Segmentation uses a bundled selfie model with a Play Services subject-model fallback. Asynchronous mask/pose completion can trigger a paused repaint. Both are real models, not hardcoded coordinates. They do not establish robust multi-person identity tracking; masks and pose can fail on occlusion, fast movement, camera motion and partial bodies. No tracking accuracy has been measured here.
- Export: `engine/export/AsyncFramePipelineEngine.kt`, `ExportTrackingPrewarm.kt` and shared `GpuCompositionRenderer`/timeline evaluation. Export uses blocking tracking/masks and excludes draft registries. This architecture allows shared processing but does not by itself prove pixel parity on a device.
- Existing coverage: `app/src/androidTest/java/com/example/engine/effects/master/BodyEffectsPipelineInstrumentedTest.kt` contains real-person, GPU and export checks; `app/src/test/java/com/example/engine/effects/master/BodyEffectsCommitMatrixTest.kt` covers catalog and commits. Existing tests were not executed in this environment.

## Concrete defects found and changes

1. The BODY panel resolves its commit target using `getSelectedVideoClip`, but `previewBodyDraft` independently used `targetClipForEffects`. In particular an explicit overlay selection could cause the draft to target the overlay while the panel commits/previews playback against the main clip. The panel's explicit target now reaches the body draft renderer. This is a reproducible code-path mismatch, but it is **not proof** of the cause of every reported failure.
2. `TimelineEvaluator` previously made targeted effects active for the full main clip, ignoring the body effect segment's actual interval, and excluded overlay targets. Active registered body effects now use their half-open segment interval and a visible main/overlay target. Other effect categories retain their prior policy.
3. The overlay mask pass only read drafts; committed effects could never reach it. It now resolves committed masks through the same resolver as the main clip and can consume the evaluator's overlay-targeted effect during preview/export. Pose overlays are still main-clip-only; see limitations.
4. Switching from a committed pose preset to a mask draft left the committed pose drawing visible. The draft now suppresses committed pose drawings while active.
5. The procedural pose cache omitted eye landmarks, intensity, colour, placement and other inputs. Pose draws now redraw instead of using that incomplete cache key, while retaining same-size texture storage. This improves correctness but has an unmeasured performance cost.
6. Recommitting the same effect ignored a changed colour when intensity was unchanged. The existing effect clip now updates both fields.
7. The presence probe used a simple timestamp addition instead of the clip's source-time mapping. It now uses `timelineToSourceMs`, including the clip's existing timing rules.
8. The panel previously hid body intensity; a strength slider now updates the actual draft processor without restarting auto-play on every slider tick.

No duplicate rendering engine was added or deleted; an obsolete overlay draft-only resolver was removed. No unrelated effect was removed.

## Files changed

- `app/src/main/java/com/example/ui/StudioViewModel.kt`
- `app/src/main/java/com/example/ui/components/effects/EffectsPanels.kt`
- `app/src/main/java/com/example/engine/timeline/TimelineEvaluator.kt`
- `app/src/main/java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt`
- `app/src/main/java/com/example/engine/effects/master/EffectsEngine.kt`
- `app/src/test/java/com/example/engine/effects/master/BodyEffectsCommitMatrixTest.kt`
- New: `app/src/test/java/com/example/engine/timeline/BodyEffectsTimelineEvaluatorTest.kt`
- New: this report.

## Tests and build

New tests cover effect interval boundaries, overlay target visibility, hidden effects and same-preset colour updates. They were added but **not executed**. `./gradlew :app:testDebugUnitTest` and `./gradlew :app:assembleDebug` were each attempted and stopped immediately because `JAVA_HOME` is unset and `java` is missing. Android instrumentation and export checks were not run. `git diff --check` passed for the changes present at the time it was run. There is no measured 720p/1080p/2K/4K performance result.

## Remaining limitations and required verification

- No proof yet that any preset visibly renders immediately, during playback or in export on the affected device. Collect logcat for compositor activation/decoder failures, shader compilation, ML model availability and mask/pose readiness. Run existing instrumentation tests and an actual UI-to-preview-to-export pixel test for every preset.
- Pose-canvas draws currently gather only `frame.activeClip`, not overlay clips; body-preset UI itself selects main video clips. Overlay pose rendering, correct overlay z-order/opacity and transformed coordinates need an explicit end-to-end implementation and device tests. The overlay mask code path has not been device-verified.
- Body preset commits intentionally replace the existing body preset on the target and cover the first three seconds (or shorter clip duration). Selecting None now previews the committed body effect suppressed, but removes it from the project only on confirmation. Multi-body stacking is not implemented.
- UI reset control and the requested complete lifecycle, undo/redo, save/reopen, seek, playback and parity regression matrix are not verified. Export of an uncommitted draft intentionally omits it.
- Async detection and coarse masks can briefly show the original image before detection; failures/no-person cases render passthrough. Temporal consistency, multiple people, occlusion, fast motion, thermal behavior and resolution-specific performance require physical-device testing; no optimization claim is made.
- Repainting every pose draw for correctness may increase CPU/GPU cost; a complete stable cache signature or generation-based invalidation should be profiled before optimizing. Repeated slider ticks on the same preset reuse the current presence probe.
- Tests should be run with the project's required JDK/Android SDK and on representative GLES devices, followed by decoded export-frame comparisons and regression tests of other effects. Fix any failures before shipping.


## Follow-up fixes (2026-12-08)

- Two independent recovery gates in `VideoPlaybackEngine` only checked the committed timeline. A draft-only Body preset could be left on the unprocessed player path after a compositor activation/decode failure, and a paused model-ready repaint could not reactivate it. Both gates now include active body/video drafts and look fallback. Self-retry remains bounded; an actual device failure can still exhaust that budget. This is a concrete disconnected recovery path, not proof it caused every observed failure.
- If the first paused mask frame was requested while segmentation was initializing, model readiness did not itself trigger another frame. The ViewModel now requests a paused repaint when a real model becomes available. Pose callbacks no longer discard a final result due to a 100 ms throttle after a seek. Repeated intensity ticks no longer restart the same presence probe.
- The None card now uses a preview-only per-clip suppression state, including old body reshapes. Cancel restores the committed state; export ignores suppression. Panel-owned auto-play is stopped on None/discard without stopping user-owned playback. Draft registry is cleared with the ViewModel.
- An old reshape draft could leak into blocking/export body warps, and a zero-strength reshape draft fell back to the committed reshape. The warp stage now explicitly excludes drafts on blocking/export and handles zero strength as identity.
- Eye effects were gated by the fraction of eight torso/leg joints detected, even when valid eye landmarks existed in a close-up. The eye modes now require at least one actual eye landmark (already ML-likelihood-filtered), while other pose modes retain the core-joint gate. The tracker also recycles retrieved bitmaps when inference throws.
- `BodyMaskFxStage` now treats zero strength as exact passthrough; electric burn is constrained to the actual mask and scales darkening by intensity; flash glassing scales its base change by intensity and avoids GLSL `smoothstep` with reversed edges. These are source fixes, not driver-verified shader results.

Additional modified sources: `engine/preview/PreviewDecodeRetryPolicy.kt`, `engine/playback/VideoPlaybackEngine.kt`, `engine/composition/gpu/BodyMaskFxStage.kt`, `BodyWarpStage.kt`, `engine/effects/BodyReshape.kt`, `ClipBodyTracker.kt`, `engine/effects/master/BodyEffectKinds.kt`; tests: `PreviewDecodeRetryPolicyTest.kt`, new `BodyEffectsDraftRegistryTest.kt`, and the existing `BodyEffectsPipelineInstrumentedTest.kt` (zero-strength identity check). None of the new JVM or instrumentation tests has run.

This follow-up attempted `./gradlew :app:testDebugUnitTest`, `:app:assembleDebug`, and `:app:connectedDebugAndroidTest`; all stopped before Gradle execution because Java is unavailable. `python3 toolchain/verify/verify_body_warp_segmentation.py` passed its static integration checks; it does not execute Kotlin, GPU shaders, ML inference or export. `git diff --check` passed. No device-level acceptance or performance claims are made.
