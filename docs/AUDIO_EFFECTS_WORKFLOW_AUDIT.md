# Audio Effects workflow audit — 2026-11-20

Scope: the editor's **Audio Effects** tool, not a replacement for Voice Changer, the legacy clip processors, or Master Audio. Code inspection precedes the proposed changes below. Device behavior is not inferred from a preset tile or a JVM test.

| Area | Finding and root cause | Affected code / recommended fix |
| --- | --- | --- |
| Preset catalogue | The 20 Audio Filters and 20 Character Voice entries build real EQ, dynamics, spectral, pitch, modulation, space and/or limiting stages. No UI-only preset was identified. The tool has one replaceable preset slot per clip; a preset is itself a multi-stage chain. | `AudioEffectPreset`, `AudioEffectChain`, `AudioEffectsPanel`. Preserve all 40; measure PCM rather than tile selection. |
| Selection and imports | The panel resolves explicit audio/main/overlay selection. A video effect does not require extracting a new file. Timeline extraction references the original container and disables video audio to avoid duplication, but omits `audioEffectTool` when constructing the new audio clip and accepts silent sources. A successful metadata read currently treats absent HAS_AUDIO as true. | `AudioEffectsTargetResolver`, `TimelineEngine.extractAudioFromClip`, `MediaMetadataHelper`, audio import UI. Transfer the preset and reject known silent inputs. Audio-track ExoPlayer should disable its video renderer for extracted containers. |
| Wrong clip live | The panel binds the main sink to the selected clip even when the main sink is decoding a different video (including when the selection is an overlay). Closing the panel forcibly unbinds the main sink. The registry only pushes cached values when present and retains values beyond resident players. | `AudioEffectsPreviewController`, `AudioEffectsRenderersFactory`, `VideoPlaybackEngine`, `PlaybackManager`. Bind to actual transport/owned sink; publish from the timeline, not selection; remove stale global custody. |
| Missing/stale audio | No paused audition exists. Audio-track and overlay sink initialization depends on the panel having populated a global registry; restore/undo without the panel can play dry or stale. The default single-clock overlay path returns before allocating overlay audio players; its surface decoder is not an audio renderer. | `AudioEffectsPanel`, `VideoPlaybackEngine.syncAudioTrackPlayers/syncOverlayPlayers`, `SingleClockPreviewCompositor`. Add bounded audio-only audition using existing Media3 DSP; initialize from current clip snapshots; keep overlay audio independent of its video surface. |
| Lifecycle | PlaybackManager initializes its player before its processor field initializer, which can overwrite the first processor reference. Registry cleanup is also incomplete on teardown. Processor reset clears the pending settings and can revert effects on an unchanged clip. | `PlaybackManager`, `AudioEffectsAudioProcessor`, `VideoPlaybackEngine`. Local player ownership and durable requested settings; release audition on transport/lifecycle changes. |
| Parameters / glitches | No slider displays or edits real DSP values; a card receives an unused bypass callback, its OFF badge is unreachable, and Reset removes the effect rather than restoring preset defaults. Every preset rebuild directly switches to a cold DSP graph with native look-ahead; rapid gain changes would repeatedly allocate/reset. Legacy boost allocates per block and force-resets from repeated pushes. | `AudioEffectsPanel`, `AudioEffectsAudioProcessor`, `AudioEffectChain`. Add persisted output trim with smoothed updates and no graph rebuild, visible bypass, reset defaults and removal; reuse PCM scratch; warm and fade across preset changes. |
| Transport / persistence | Clip effect state is a value on `AudioClip`/`VideoClip`, persisted by `TimelineSerializer`/`ProjectRepository`; ordinary clip copies preserve it. Timeline edits use snapshot history. Preview subscriptions treated effect-only edits like general timeline changes (media/visual sync). | `TimelineEngine`, `TimelineSerializer`, `StudioViewModel`, `VideoPlaybackEngine`. Route effect-only changes to existing sinks; verify project JSON and timeline edits on device. |
| Export | The mix collects main/overlay/external descriptors and uses the shared DSP before speed conversion. Its cache key fingerprints only a subset of parameters (omits output gain, actual EQ bands, echo/reverb, etc.), so otherwise-identical clips can reuse the wrong PCM. Video/overlay live Enhance Voice runs after the tool whereas export runs it before. Some non-tool legacy settings are export-only on video. | `AudioExportProcessor`, `AudioMixPlan`, `AdvancedAudioProcessor`, `AudioEffectsAudioProcessor`. Key by complete immutable processing state and match order for supported live processing. |
| Timing / formats / memory | Media3 receives realtime chain latency but offline runner removes it; pitch/spectral/limiter previews can lag and trim-boundary tails diverge. PCM encodings outside float/16-bit were treated as 16-bit. Legacy WAV preview and stateful export use whole-window buffers; multitrack master/normalization and AAC device behavior are not demonstrated by DSP tests. | `AudioEffectsAudioProcessor`, `AudioEffectChainRunner`, `AudioEffectsPreviewCache`, `AudioExportProcessor`, `TimelineAudioMixer`, Master Audio. Validate PCM formats, bound audition, avoid gratuitous PCM copies; measure device output before claiming exact timing/mix parity. |
| Native | No C/C++ Audio Effects implementation was found in the editor processing path. The native renderer and Whisper integration are unrelated to this tool's realtime signal chain. | Keep Kotlin DSP and Media3; do not introduce a second DSP engine. |

## Changes delivered

- **Source and selection:** both picker panels now use a shared importer that stores real audio in app files, preserves the source type, inspects the audio track and rejects a silent/empty file. Video upload keeps extracted audio in durable storage; if its codec cannot be remuxed into M4A, it can use the copied original container as an audio-only timeline source. Timeline extraction transfers the preset and mute state; the original video audio remains unrouted even if the video is subsequently unmuted.
- **Playing preview:** the panel no longer owns the playback sink. The `PlaybackManager` binds parameters to the video source being loaded; overlay and audio-track players read their own clip snapshot at creation and on edits. Undo/redo and reopened clips do not require reopening the panel. Effect-only snapshots skip normal seek/media/visual hydration. The single-clock overlay path now has an audio-only sink for audible overlays. Secondary players load at the mapped source position, including a trim-relative position when using a baked legacy WAV, and stop at the end of the timeline.
- **Paused preview:** a bounded audio-only Media3 player auditions the selected clip without advancing or starting timeline playback. It reuses the same processor, observes mute/solo, has a startup/lifetime bound, and releases on end, transport changes, selection change, panel close, focus loss, backgrounding or export. A failed or unavailable audition reports a message. Preset and slider changes during the same snippet do not restart it.
- **Controls and DSP:** visible enable/bypass, restore preset defaults, remove and persisted output trim. Trim moves smoothly in sample time without replacing the EQ/dynamics/delay state. Preset switches warm the incoming DSP and crossfade. The PCM sink retains requested settings across renderer resets, avoids a per-block legacy boost allocation, and disallows the float-direct and encoded-passthrough/offload paths that bypass user DSP. Nested parameter bounds prevent unbounded delay-buffer allocations. Signal verification found another defect: Vintage Radio's noise filters reset at every PCM block boundary. Their history now follows the stream, independent of block size.
- **Export:** the decode key retains the complete effect snapshot. Preview and export place realtime-compatible legacy Enhance Voice before the common preset. The PCM16 DSP runner uses one small float block instead of two full-clip float arrays (roughly 8 bytes per input sample no longer allocated for that stage). Stateful decodes receive the export cancellation/deadline callbacks, the tool DSP checks cancellation between blocks, and the PCM cache is cleared even if mixing fails. The output mixer retains its soft knee but no longer jumps from 87.5% level to the rail when a loud multitrack sum crosses full scale.

## Files

| Area | Files |
| --- | --- |
| Panels and state publishing | `AudioEffectsPanel.kt`, `AudioToolsContainerPanel.kt`, `DeviceAudioBrowserPanel.kt`, `StudioViewModel.kt`, `TimelineEngine.kt` |
| Import and metadata | `AudioMediaImporter.kt` (new), `AudioEngine.kt`, `MediaMetadataHelper.kt` |
| Preview routing and lifecycle | `VideoPlaybackEngine.kt`, `PlaybackManager.kt`, `PlaybackController.kt`, `CustomVideoEngineController.kt`, `TimelineSyncManager.kt`, `PreviewMixPolicy.kt`, `AudioEffectsPreviewCache.kt`, `AudioEffectsEngine.kt`, `AudioEffectsAudioProcessor.kt`, `AudioEffectsRenderersFactory.kt`, `AudioEffectsAudition.kt` (new), `AudioEffectAuditionWindow.kt` (new); removed `AudioEffectsPreviewController.kt` and the global processor registry |
| DSP and export | `AudioEffectPreset.kt`, `AudioEffectChain.kt`, `LiveAudioEffectChain.kt` (new), `AudioMixMath.kt`, `AudioExportProcessor.kt` |
| Tests and docs | `LiveAudioEffectChainTest.kt`, `AudioEffectsWorkflowLogicTest.kt`, `AudioEffectsWorkflowInstrumentedTest.kt` (new), `AudioMixMathTest.kt`, `PreviewMixPolicyTest.kt`, `run_audio_effects_tests.sh`, `run_audio_logic_tests.sh`, `AUDIO_EFFECTS.md`, this audit |

## Verification performed

| Check | Result |
| --- | --- |
| Baseline `bash toolchain/verify/run_audio_effects_tests.sh` | **59 passed**, 0 failed/skipped. |
| Updated `bash toolchain/verify/run_audio_effects_tests.sh` | **66 passed**, 0 failed/skipped. All 40 presets changed a generated PCM signal at 16 kHz mono, 44.1 kHz stereo, and 48 kHz stereo. After removing the known algorithmic look-ahead in the test, 317-frame live blocks and the offline PCM16 runner matched within **2 PCM units RMS** and kept exact aligned length. The test signal did not hit either PCM rail. Other tests cover fast preset switching, gain ramp continuity and echo history, bypass, cancellation and persisted-parameter mapping. |
| Updated `bash toolchain/verify/run_audio_logic_tests.sh` | **51 passed**, 0 failed/skipped. Includes cache identity, multitrack summing, trimming/source offsets, gain/keyframes, mute/solo, resampling, no duplicate audio routing after extraction, overload continuity, and long mixer window scheduling. Not a device memory benchmark. |
| `git diff --check` | Passed. |
| Android build and instrumentation | **Not run successfully.** With a JVM available, the wrapper failed fetching Gradle 9.3.1 (`SSLHandshakeException`). No Android device/ADB available. Instrumentation is added, not marked passing. It generates real AAC/M4A and MP4 files, checks import and silent-source rejection, feeds decoded PCM to the Media3 processor, exercises history/split/duplicate and Moshi serialization, compares same-source renders with different gains, and decodes exported AAC to assert sample rate, channels, duration, rail hits and segment RMS. |

The JVM fixtures are generated PCM, not a speaker capture or microphone recording. Neither instrumented live UI audition nor final MP4 output has been verified on a device in this session. Run the Android regressions with `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.example.engine.export.AudioEffectsWorkflowInstrumentedTest` on a supported target.

## Remaining device validation and limitations

- Measure tap-to-audible latency, stale hardware buffers, clicks during fast switching, output after repeated seeks, and A/V offset after trim/split/speed changes. Offline rendering compensates fixed look-ahead; Media3 preview is causal and can still lag the picture by that look-ahead plus device buffering. The aligned signal test does not certify raw live timing. Two-second auditions sample selected-clip gain, not the complete timeline mix or continuously changing fades.
- Exercise an actual file picker, main clip and overlays, all controls, undo/redo, save/reopen, multiple tracks and complex projects on physical devices. Capture decoded output and compare RMS/peaks plus A/V timestamps against the intended timeline. Test Opus as well as AAC if using WebM. Confirm headset/focus and editor re-entry behavior on a low-end device.
- There is one replaceable Audio Effects preset per clip. Its DSP stages can coexist with legacy/Master processing; arbitrary stacking of multiple independently editable presets and per-stage controls are not implemented. Master Audio is the existing per-clip offline WAV tool, not a common realtime project master bus. Android platform summing and AAC encoding are not expected to be sample-identical to the export mix's overload curve.
- Non-boost legacy effects on an audio track still use the existing WAV cache. While a cache miss prepares, audition can play the live preset without that not-yet-ready legacy chain and says so. Legacy-only video processing, reverse-flag-only audio and variable speed ramps are not covered by an exact preview/export parity guarantee. Preview rejects unsupported PCM encodings/layouts explicitly; stereo/mono DSP tests do not certify every Android codec or device output configuration.
- Export still retains a full final PCM mix and stateful source windows for legacy/pitch/filter history. Legacy WAVs are still full-window jobs. The block-workspace change reduces temporary DSP memory, but hour-long exports and device CPU, decoder usage, power and underruns have not been measured.

## Per-preset signal measurements

A supplemental run of the same generated two/three-tone fixture as `LiveAudioEffectChainTest` collected these values across the three tested formats. RMS columns use PCM16 sample units; peak is normalized full-scale amplitude (1.000 is the rail). The alignment column removes the chain's declared look-ahead before comparison and does not measure device latency. These measurements do not rank presets by quality or establish perceptibility on every source.

| Preset | Minimum RMS difference from original | Maximum aligned live/offline RMS difference | Maximum output peak |
| --- | ---: | ---: | ---: |
| Studio Clean | 2225.9 | 0.000 | 0.557 |
| Vocal Clarity | 4360.0 | 0.000 | 0.466 |
| Podcast Pro | 4646.7 | 0.000 | 0.558 |
| Bass Boost | 1341.8 | 0.000 | 0.558 |
| Deep Bass | 3109.8 | 0.000 | 0.586 |
| Treble Boost | 3360.1 | 0.000 | 0.442 |
| Warm Tone | 5113.2 | 0.000 | 0.841 |
| Bright Voice | 4888.0 | 0.000 | 0.452 |
| Soft Voice | 3730.3 | 0.000 | 0.581 |
| Radio Voice | 6667.2 | 0.000 | 0.592 |
| Telephone | 5976.1 | 0.000 | 0.396 |
| Vintage Radio | 7320.0 | 0.000 | 0.595 |
| Cinematic Audio | 2863.4 | 0.000 | 0.541 |
| Concert Hall | 4672.1 | 0.000 | 0.866 |
| Small Room | 2262.6 | 0.000 | 0.344 |
| Large Hall | 3634.4 | 0.000 | 0.679 |
| Echo Space | 1653.7 | 0.000 | 0.335 |
| Reverb Studio | 3262.7 | 0.000 | 0.460 |
| Noise Reduction | 3718.0 | 0.000 | 0.385 |
| Voice Enhance | 4744.7 | 0.000 | 0.498 |
| Male Voice | 6507.0 | 0.000 | 0.815 |
| Female Voice | 5512.0 | 0.000 | 0.316 |
| Deep Male | 6505.4 | 0.000 | 0.770 |
| Deep Monster | 9313.6 | 0.000 | 0.871 |
| Baby Voice | 5815.7 | 0.000 | 0.434 |
| Child Voice | 5655.9 | 0.000 | 0.472 |
| Teen Voice | 5554.5 | 0.000 | 0.360 |
| Elder Voice | 6282.3 | 0.000 | 0.619 |
| Robot Voice | 5516.9 | 0.000 | 0.408 |
| AI Voice | 4583.9 | 0.000 | 0.187 |
| Alien Voice | 5437.6 | 0.000 | 0.323 |
| Cartoon Voice | 6295.2 | 0.000 | 0.618 |
| Chipmunk Voice | 6118.1 | 0.000 | 0.583 |
| Giant Voice | 9283.3 | 0.000 | 0.855 |
| Demon Voice | 6910.1 | 0.000 | 0.791 |
| Ghost Voice | 5285.9 | 0.000 | 0.346 |
| Radio Announcer | 6640.5 | 0.000 | 0.862 |
| Narrator Voice | 6482.1 | 0.000 | 0.731 |
| Helium Voice | 5495.7 | 0.000 | 0.526 |
| Anime Voice | 6177.7 | 0.000 | 0.631 |
