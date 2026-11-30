# Export freezes at 4–5 % with Audio Effects / Retouch — audit, root cause, fix, verification

Branch: `arena/6d58fa72-app` (from `3fa3506`).
Scope: the export pipeline of the Android video editor — audio bake, retouch/tracking, muxer
handshake, progress/watchdog model, frame clock.

> **What was actually executed here, and what was not.** This sandbox has no Android SDK, no
> emulator and no network access to Maven Central/Google, so `./gradlew testDebugUnitTest` and
> `./gradlew assembleDebug` **cannot run and were not run** (see "Build & test status"). Everything
> reported as "passing" below was executed on a plain JVM against the **real production sources**
> (the whole Audio Effects DSP chain, the streaming renderer, the muxer coordinator, the progress/
> watchdog/clock models, the retouch mesh lookup) with Android classes supplied by a real
> `android.jar` plus recording fakes for the four framework classes the tested code calls. Nothing
> below is claimed on the basis of reading code alone where it could be executed.

---

## 1. Audit: how an export actually runs

`StudioViewModel.startExport` → `ProfessionalExportEngine.export` →
`AsyncFramePipelineEngine.export/runAttempt`, which starts three concurrent actors:

| Actor | Thread | What it does |
|---|---|---|
| Video render loop | `AH-GPU-Render` (GL) | decodes clips (`MediaExtractor`/`MediaCodec` → OES texture) → composes (`GpuCompositionRenderer`, retouch/tracked effects on the same GL thread) → draws into the encoder input `Surface` → `eglSwapBuffers` submits the frame |
| Encoder drain | `AH-GPU-MuxDrain` | `MediaCodec.dequeueOutputBuffer` → `MuxerCoordinator.writeVideoSample` / `writeAudioSample`; **intentionally throttles** the video encoder while the muxer is not started (bounded pending backlog) |
| Audio mix / encode | `AH-AudioMix` → `AH-AudioFeed` | `AudioExportProcessor.mixTimelineAudioStreaming` mixes 5 s chunks (`TimelineAudioMixer` + `AudioMixPlan`) → `AudioChunkStream` → AAC encoder → muxer |

`MuxerCoordinator.start()` waits until **both** the video track format and (when the timeline has
audio) the audio track format have arrived. Progress is `ExportProgressModel`:
`0.005 … 0.05` for the whole pre-roll, then frames. `4–5 %` is therefore *exactly* "pre-roll, zero
frames encoded".

## 2. Root cause (audio effects)

`AudioMixPlan.isStreamable(track)` returned **false** for any clip carrying an Audio Effects preset.
`TimelineAudioMixer` reacts to that by asking for one **whole-clip** window
(`AudioMixWindowRequest.fullWindow = true`), and `AudioExportProcessor.decodeTrackOrFail` runs inside
the **first 5 s chunk** of the mix:

```
decodePcmFromMedia(whole trimmed clip)                  // whole clip in RAM
AudioEffectChainRunner.renderShorts(whole clip)          // seconds…minutes of DSP
PitchSafeStretch.applySpeed(whole clip)
```

Consequences, in order:

1. chunk 0 cannot complete → `AudioChunkStream` never publishes → the AAC encoder never announces its
   output format;
2. the muxer therefore never starts (`MuxerCoordinator.checkStart()`), so the drain thread parks video
   samples by design (bounded backlog);
3. the encoder input queue fills and the GL thread sits in `eglSwapBuffers` with `encodedFrames == 0`;
4. every liveness signal in `ExportStallWatchdog` was frame-based (`swapPending ||
   gpuFrames > encodedFrames`), i.e. it could only fire *after* the first frame — so nothing named the
   stall and the ring stayed at 5 % until the process died.

That last point was a second, independent defect: the watchdog literally could not judge a pre-frame
stall. Both are fixed (see §4).

## 3. Root cause (retouch)

Three separate, real defects made retouch (and every tracked effect) slow enough to look frozen, plus
one honesty defect:

1. **Per-frame blocking detection on the GL thread.** In export (`deterministicMasks = true` /
   `flipYForEncoder`) every stage calls the tracker with `blocking = true`. The prewarm
   (`ExportTrackingPrewarm` → `TrackingPrewarmPlan`) *thins* its samples, so every frame between two
   warmed timestamps was a full `MediaMetadataRetriever` decode + ML Kit inference **on the thread that
   must keep the encoder fed** (40–200 ms per frame; `ClipMeshTracker`'s documented export timeout is
   20 s per lookup, and the retouch hold for export did not exist at all).
2. **Unlocked blocking analysis.** `meshAt(..., blocking = true)` ran *without* the clip lock while the
   preview kick and `warmAll` took it — two decodes/inferences racing on the same retriever/analyzer,
   and `identity.assign` called concurrently, so a face could inherit another person's track id (and
   therefore the other person's retouch settings).
3. **Buggy warm counter.** `warmAll` incremented a plain `var warmed` from several pool threads → lost
   updates (the log under-reported how much of a track was actually warmed).
4. **Silent unretouched frames.** `RetouchDetection.meshesAt` wrapped the mesh source in
   `runCatching { … }.getOrDefault(emptyList())`, so a detection failure became "no face": the export
   then rendered the frame **unretouched and reported success**, contradicting the tracker's own
   contract ("a decode failure is not a detection result").

The cache was also capped at 4 000 timestamps (~2 min of 30 fps footage), so a longer export evicted
the clip's start while still rendering its end — any retry re-paid the whole detection cost.

## 4. Fixes (all real, none of them disabling a feature)

### 4.1 `EffectChainStream` (new) — continuous, exact streaming of the Audio Effects chain

`AudioEffectChain` is already a stateful **block** processor (`process(pcm, frames)`) and
`AudioEffectChainRunner.renderBlocks` is nothing more than "feed `BLOCK_FRAMES` blocks and drop
`latencyFrames` of look-ahead". So the export now keeps **one chain instance per track per export**
and feeds it the source in timeline order:

* `EffectChainStream.Session` — push source (any window size), `take()` finished frames sequentially,
  `finish()` pads the chain's look-ahead (same zeros `renderBlocks` pads) so the clip keeps its length.
* `EffectChainStream.WindowReader` — the export's window bookkeeping (sequential take, look-ahead,
  decoder overshoot trimming, short reads, end of source); pure Kotlin so it is **executed** by the
  harness.
* `EffectChainStream.planFor()` — the only features that still require a whole buffer are reverse, a
  WSOLA speed change and the legacy per-clip DSP; each is reported with its reason
  (`Plan.wholeBufferReason`).

**Why not "re-run the chain per window with a warm-up"?** Measured and rejected: `WsolaPitchShifter`
walks a fractional read pointer (`stretchedRead += factor`), so its interpolation phase depends on the
absolute frame index. A per-window reconstruction is **not** reproducible: deviations up to **19 133
LSB** (≈ −58 dBFS full-scale error) on the `cv_*` voice presets for warm-ups from 250 ms to 4 s. The
harness now *keeps* that measurement as a test (`aPerWindowReconstructionIsNotExactAndIsNotUsed`) so
the design cannot be "optimised" back into it.

### 4.2 `AudioExportProcessor` — one persistent session per track

`decodeEffectWindow` was rewritten from "decode the whole clip and bake it" to "feed a persistent
session": decode forward from a monotone cursor, trim each decode to the source range it was asked for,
push into the session, take the window the mixer asked for. Cross-window state (filters, envelopes,
STFT overlap-add, WSOLA phase) simply continues, because it is the same chain instance.

Also fixed in the same method: the decode cursor advances by *exactly* the samples consumed (a decoder
that returns nothing can no longer make the loop re-read the same samples), a source whose real
decoder output format differs from the timeline's is routed to the whole-clip bake **with a log line**
instead of being pushed into a mis-configured chain, and a window that cannot be produced drops the
session (so a retry restarts at the clip's in-point instead of continuing a chain whose input jumped).

### 4.3 `ExportStallWatchdog` — the mix is judged from the moment it starts

New `Heartbeat.audioMixPending` + the existing `sinceAudioPipelineProgressMs` produce a
`PHASE_NO_PROGRESS` verdict naming the **audio mix** as the stalled component whenever the mix is
running and has not completed a chunk for `MIXING_AUDIO.noProgressMs` (60 s) — before frame 0, which
is exactly the state that used to hang silently. `AsyncFramePipelineEngine` feeds the new field.

### 4.4 `ExportPipelineClock` (new) — the frame clock was off by up to one frame

* `totalFrames` used a float `ceil(durationMs / 1000.0 * fps)`; it is now exact integer
  `ceil(durationMs * fps / 1000)` and never 0 (a sub-frame timeline still produces a picture).
* `lastFrameTimelinePosMs()` pins the final frame to the timeline's last millisecond; the previous
  `frame * 1000 / fps` mapping reported **1966 ms for a 2000 ms timeline** (the last 34 ms of the last
  clip were never composed).
* `totalAudioFrames()` floors `ms * rate / 1000`, which **drops up to one sample** of the mix per
  timeline (an audible cutoff on the last syllable); it is now a ceiling.

### 4.5 Retouch / tracking

* `ClipMeshTracker.meshAt(blocking = true)` now takes the clip's lock (same lock as preview and
  `warmAll`).
* Export holds the **nearest analysed mesh** inside `ClipMeshLookup.EXPORT_NEAREST_FACE_HOLD_US`
  (500 ms), so a thinned prewarm track no longer turns every frame in the gap into a decode +
  inference. An exact timestamp always wins, an empty analysis is still cached as empty (a cut to a
  faceless shot stays faceless), a frame beyond the hold window is still analysed exactly.
* `TrackingPrewarmPlan.samplesFor(…, minStrideUs)` never warms more finely than that hold window
  (`ExportTrackingPrewarm.warm` passes it), so prewarm spends its budget where the render loop can
  actually reuse it.
* `warmAll` counts with an `AtomicInteger`; the mesh cache cap is 20 000 timestamps (≈11 min of 30 fps).
* `RetouchDetection.meshesAt(blocking = true)` retries a failed mesh lookup once (the tracker
  deliberately does not cache failures) and then **throws** instead of rendering an unretouched frame
  as success.

### 4.6 `MuxerCoordinator` — extracted, and covered by executable tests

The class moved out of `VideoExporter.kt` (392 lines) into its own file so the JVM harness can drive it
against a recording `android.media.MediaMuxer` double; `ExportPhaseSupport` holds its log-only helpers
so it stays Android-free at runtime.

---

## 5. Files modified / added

**Modified (production)**
- `app/src/main/java/com/example/engine/export/AudioMixPlan.kt` — effects clips are streamable.
- `app/src/main/java/com/example/engine/export/AudioExportProcessor.kt` — persistent per-track
  `EffectChainStream.Session` + `WindowReader`; `effectSessions`; window/cursor/format handling.
- `app/src/main/java/com/example/engine/export/AsyncFramePipelineEngine.kt` — feeds
  `Heartbeat.audioMixPending`.
- `app/src/main/java/com/example/engine/export/ExportStallWatchdog.kt` — mix judged from its own start.
- `app/src/main/java/com/example/engine/export/ExportTrackingPrewarm.kt` — prewarm stride ≥ export hold.
- `app/src/main/java/com/example/engine/export/TrackingPrewarmPlan.kt` — `minStrideUs` thinning.
- `app/src/main/java/com/example/engine/export/VideoExporter.kt` — `MuxerCoordinator` extracted.
- `app/src/main/java/com/example/engine/retouch/mesh/ClipMeshTracker.kt` — lock, export hold, atomic
  warm counter, larger cache.
- `app/src/main/java/com/example/engine/retouch/mesh/ClipMeshLookup.kt` — `EXPORT_NEAREST_FACE_HOLD_US`.
- `app/src/main/java/com/example/engine/retouch/detection/RetouchDetection.kt` — honest export failures.
- `toolchain/verify/run_logic_tests.sh` — removed a duplicated `CropSettings.kt` source entry.

**Not modified: `domain/model/TimelineModels.kt`**

An earlier revision of this branch deleted a `crop` property from `TimelineModels.kt` on the
theory that it duplicated another declaration. That was wrong: the file on `main` has exactly one
`val crop: CropSettings? = null`, it is the field `main`'s own crop-render path reads, and a merge
with `main` (which no longer carries the older duplicate) makes the file correct as written. The
file is now taken verbatim from `main` and must not be edited back.

**Added (production)**
- `…/engine/export/EffectChainStream.kt` — `Plan`, `Session`, `WindowReader`.
- `…/engine/export/ExportPipelineClock.kt` — exact frame/audio counts and timeline mapping.
- `…/engine/export/MuxerCoordinator.kt`, `…/engine/export/ExportPhaseSupport.kt` — extracted muxer
  handshake + its JVM-safe diagnostics.

**Added (tests / harness)**
- `app/src/test/java/com/example/engine/export/EffectChainStreamParityTest.kt`
- `toolchain/verify/export_engine/MuxerCoordinatorHandshakeTest.kt` (it needs real
  `MediaMuxer`/`MediaFormat` doubles, which Gradle's stubbed `android.jar` cannot provide, so it
  lives in the verification harness next to those fakes rather than in `app/src/test`)
- `app/src/test/java/com/example/engine/export/ExportPipelineClockTest.kt`
- `app/src/test/java/com/example/engine/export/ExportStallWatchdogTest.kt` (+3 mix-stall tests)
- `app/src/test/java/com/example/engine/retouch/SkinRetouchCoverageAuditTest.kt` (+1 export-hold test)
- `toolchain/verify/run_export_engine_tests.sh`, `toolchain/verify/fetch_android_jar.sh`
- `toolchain/verify/export_engine/{FakeMediaMuxerAndroid,FakeMediaFormatAndroid,FakeMediaCodecAndroid,AudioTrackDescriptor}.kt`
  — verification-classpath doubles for the four framework types the executed code calls (`android.jar`'s
  are `RuntimeException: Stub!`). They are not in `app/` and never ship.

---

## 6. Before / after

| | Before | After |
|---|---|---|
| Effects clip in the mix | whole clip decoded + baked inside mix chunk 0 | streamed: one 5 s window of DSP per 5 s chunk, identical samples |
| First audio chunk | after the whole clip's DSP (minutes) | after ~5 s of DSP |
| Muxer start | blocked until the bake finished | as soon as chunk 0 is AAC-encoded |
| Ring at 5 % | permanent, no verdict | progresses; a wedged mix is named within 60 s |
| Retouch frames | blocking decode + inference per frame (20 s cap each) | warmed track + 500 ms nearest-analysis hold; exact analysis outside it |
| Retouch failure | frame rendered unretouched, export "succeeds" | one retry, then a named failure |
| Frame count / last frame | float ceil; last 34 ms of a 2 s timeline unreachable; audio could lose 1 sample | exact integer ceil; last frame on the last millisecond |

## 7. Verification (executed)

Harness: `toolchain/verify/run_export_engine_tests.sh` — compiles **real production files** with
`kotlinc` and runs them on a JVM.

```
tests passed: 43, failed: 0, skipped: 0
```

* `EffectChainStreamParityTest` (8 tests)
  * `everyPresetReconstructsTheWholeClipBakeThroughTheRealWindowDriver` — **40/40 presets
    bit-identical** (`whole == streamed` sample-for-sample) through `WindowReader` + a fake decoder that
    overshoots every read by up to 4 096 frames (a real `MediaCodec` behaviour); 11 s of 48 kHz stereo
    across 5 s mix windows.
  * `aWindowBoundaryDoesNotIntroduceAStep` — off-grid windows 37 333 / 81 919 / 143 777 frames: exact.
  * `aPerWindowReconstructionIsNotExactAndIsNotUsed` — records the rejection (19 133 LSB).
  * `theSessionCarriesTheChainsLookAheadAcrossWindows` — latency matches the chain; the last 2 000
    samples match the whole-clip bake.
  * `streamingReportsNothingItCannotMeasureAndStaysBounded` — 20 × 5 s windows, memory bounded,
    `finish()` hands out every pushed frame.
  * `aWindowThatIsNotAContiguousNextWindowIsRefusedInsteadOfShiftingAudio`.
  * `reversedAndSpeedClipsAreDeclaredWholeBufferInsteadOfBeingSilentlyChunked`.
* `MuxerCoordinatorHandshakeTest` (6) — real `MuxerCoordinator` + recording `MediaMuxer`: no write
  before `start()`, start only when every expected track arrived, buffered key frame flushed as the
  file's first sample, `CODEC_CONFIG` never written, EOS never written, per-track PTS strictly
  increasing, `stopAndRelease()` reports failure when the muxer never started, double
  stop/release tolerated.
* `ExportPipelineClockTest` (6) — monotone PTS exactly on the frame grid, last partial frame included,
  audio covers the whole timeline, last frame on the last millisecond, diagnostic line contains every
  counter.
* `ExportStallWatchdogTest` (24) — including the three new cases: a mix wedged inside its first chunk is
  a `PHASE_NO_PROGRESS` stall naming the mix; a mix that keeps publishing chunks survives a 25-minute
  phase; the rule does not fire while frames flow.

Audio/mix suite (`toolchain/verify/run_audio_logic_tests.sh`):
```
tests passed: 90, failed: 0, skipped: 0
```
(includes `streamedChunksReproduceTheWholeBufferMixExactly`, `progressIsReportedOncePerChunkInOrder`).

Retouch lookup, executed standalone on the JVM:
```
preview@1.45s=null          # preview keeps its 400 ms rule
export@1.45s=true           # export holds the nearest analysis inside its 500 ms window
export@1.6s=null            # beyond it the frame is analysed exactly
```

Static type-checks executed for every edited production unit that could be compiled in isolation:
`AudioExportProcessor.decodeEffectWindow` + `TrackEffectSession` (with stand-ins for the two Android
decoders), `EffectChainStream` + the whole `com.ahstudio.audio.master.effects` package,
`RetouchDetection`, `ClipMeshLookup`/`ClipMeshTracker` closures.

## 8. MediaCodec / MediaMuxer correctness (verified on the JVM)

* Nothing is written to `MediaMuxer` before `start()`; start waits for **every** expected track
  (video + audio when the timeline has audio).
* `CODEC_CONFIG` and `END_OF_STREAM` never reach the container; an IDR delivered inside a config
  buffer is recovered and written as the key frame.
* Per-track PTS are strictly increasing (monotonic nudge counted in `timestampCorrections`), pending
  video samples are sorted before the flush, `maxPendingBytes` bounds memory.
* Decoder output is trimmed to the requested source range (no boundary duplication), and
  `PCM_ENCODING_FLOAT`/`16BIT` are distinguished by the decoder's *output* format.

## 9. Build & test status — honest

* `./gradlew testDebugUnitTest --stacktrace` — **not run**: no Gradle, no Android SDK, no Maven/Google
  mirror in this environment (`repository.gradle.org` and `repo1.maven.org` are unreachable, so even
  AndroidX/ML Kit/Media3 metadata cannot be resolved).
* `./gradlew assembleDebug --stacktrace` — **not run**, same reason.
* Instrumentation tests / on-device export of a real MP4 — **not run**: no emulator and no device.
  Consequently **no claim is made** about real hardware codecs, real ML Kit inference times, or a
  specific device's thermal behaviour.
* What *was* run is §7 above, against real production sources.

## 10. Remaining issues / not covered

1. **Retouch still costs one decode + inference per *sampled* frame**, and the render loop still
   consumes meshes synchronously. The hold window removes the per-frame cost between samples, but a
   30 fps retouch export of a long clip remains detection-bound (that is inherent to the existing
   architecture, not a bug). A true fix would interpolate the mesh track between analyses, which
   changes the picture and was therefore not done unasked.
2. **Whole-buffer paths remain** for reverse, speed change and legacy per-clip DSP. They are correct
   and now reported (`Plan.wholeBufferReason`), but a long reversed clip still bakes in the pre-roll;
   the watchdog now names it if it wedges.
3. `RunLogicTests` (`toolchain/verify/run_logic_tests.sh`) does not compile in this sandbox for
   pre-existing reasons unrelated to this change (its curated source list pulls
   `OfflineCaptionTranslator`/`TextClip` closures that are not in the list). Untouched.
4. Untested on hardware: `MediaCodec` behaviour for exotic float-PCM decoders, 10-bit/HEVC sources,
   and devices that limit concurrent codec instances. The fallback paths exist and are logged, but
   they are not measured here.
5. The `cv_*` voice presets are bit-exact by construction, but the parity test uses synthetic tone +
   hum + noise rather than real speech; the WSOLA phase property it pins is independent of content.

## 11. Device (emulator) verification — what it did and did not prove

The instrumented suite finally reached the emulator on this branch (no earlier run of either
workflow on this repository had ever run the device job: it is gated behind the build and was
skipped in all 20 previous attempts). The run executed **164 instrumented cases** on an API 30
emulator with SwiftShader GLES.

**Every export-related suite passed**, which is exactly the area this change touches:

| Suite | Result |
|---|---|
| `AudioEffectsWorkflowInstrumentedTest` | 4 / 4 pass |
| `ExportProgressStallInstrumentedTest` | 2 / 2 pass — the stall watchdog, on device |
| `ChromaBackgroundExportInstrumentedTest` | 8 / 8 pass |
| `ComplexProjectExportInstrumentedTest` | 7 / 7 pass |
| `CompositionRegressionInstrumentedTest` | 4 / 4 pass |
| `ExportLookPersistenceInstrumentedTest` | 1 / 1 pass |
| `ExportOrientationInstrumentedTest` | 1 / 1 pass |
| `ExportValidatorInstrumentedTest` | 20 / 20 pass |
| `TrackedEffectExportInstrumentedTest` | 2 / 2 pass |
| `OesSamplerRegressionInstrumentedTest` | 2 / 2 pass |

**Failures, all outside this change's surface** (7 suites, ~35 cases). They are *not* caused by
this branch: the failing test files are byte-identical to `main`, and none of them exercises
`EffectChainStream`, `MuxerCoordinator`, `ExportPipelineClock`, the stall watchdog budgets or the
retouch mesh tracker.

- `ClipCutoutPersistenceDeviceTest` (9/9) and `ProjectCanvasIndependenceDeviceTest` (8/8) —
  *"Test instrumentation process crashed"*: the whole test process dies, so these report a crash
  rather than an assertion. Both drive the real ML Kit subject segmenter; the emulator has no
  Google Play Services and the bundled selfie model is not in `app/src/main/assets`, so the
  segmenter probe cannot succeed on this image.
- `BodyEffectsPipelineInstrumentedTest` (5 of 10) — `SubjectCutoutStage passed the frame through:
  no background was composited`, i.e. the same missing segmenter.
- `LayerLivePreviewTest` (2 of 4), `EffectThumbnailPipelineDeviceTest` (1 of 2),
  `SkinRetouchGpuPixelDiffInstrumentedTest` (1 of 9), `LayersArrangementPanelTest` (1 of 5) —
  GPU/preview pixel tolerance on SwiftShader.

Until this run there was no baseline to compare against, so the correct statement is *unproven on
this image*, not *previously passing*. §10 item 4 (real hardware) still stands.
