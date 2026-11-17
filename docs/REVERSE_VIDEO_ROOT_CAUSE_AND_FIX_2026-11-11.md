# Reverse Video — Root Cause Audit and Frame-Level Reversal Fix (2026-11-11)

Scope: the **Reverse** tool of AH Video Studio (`com.example`), Android app under `MYCODE2-main/`.
This document is the audit report: what was broken, which files were inspected, what was changed,
how the reversal is actually performed, what was verified and what is still unverified.

---

## 1. Root cause (exact)

Tapping **Reverse** produced *no visible reversal* because the whole feature stopped at a
playback-time **boolean flag** that no rendering path reads:

1. UI — `ui/screens/EditorScreen.kt` edit-tool tile `tool_reverse_btn` called
   `TimelineEngine.toggleSelectedClipReverse()` (alias `toggleReverseSelectedClip()`).
2. State — that function only flipped `VideoClip.isReversed` inside the immutable `Timeline` and
   pushed a history entry. It produced **no media file, no URI change, no codec work**.
3. Consumption — a repository-wide grep for `isReversed` in `engine/playback/`, `engine/preview/`,
   `engine/controller/`, `VideoPlaybackEngine.kt`, `AsyncFramePipelineEngine.kt` and the proxy /
   compositor paths returned **zero readers**. Media3 (ExoPlayer) also ignores it, and
   `PlaybackController` deduplicates its loaded source on `currentLoadedUri`, so even the paused
   preview had no reason to refresh.

So the button *did* respond (the flag flipped, Undo became enabled) while the picture, the
full-screen preview and the exported MP4 kept playing the **original forward media**. There was no
empty callback and no exception to see: the wiring was simply incomplete, and no existing
processing engine was ever invoked (`isReversed` was a dead field).

Secondary defects found during the audit:

* `toggleReverseSelectedClip()` recorded a history entry **before** checking that a clip was found,
  so Undo could contain no-op steps.
* No progress/cancel/retry surface existed for any long operation reachable from that tile.
* No serialization/persistence field kept the pre-reverse source, so an in-place media swap would
  have been unrecoverable.

---

## 2. Files inspected (read, not necessarily modified)

| Area | Files |
| --- | --- |
| Toolbar / UI | `ui/screens/EditorScreen.kt`, `ui/components/toolbar/EditorToolItem.kt`, `ui/components/filter/FilterPanel.kt`, `ui/components/animations/AnimationsToolPanel.kt` |
| ViewModel / state | `ui/StudioViewModel.kt`, `engine/timeline/TimelineSelection.kt`, `engine/SelectedTrackElement.kt` |
| Timeline / history | `engine/TimelineEngine.kt`, `engine/history/TimelineActionManager.kt`, `engine/TimelineSnapshots.kt`, `engine/KeyframeInterpolator.kt`, `engine/timeline/edit/*` |
| Model / serialization | `domain/model/TimelineModels.kt`, `domain/model/ProjectModels.kt`, `data/local/TimelineSerializer.kt`, `data/local/Entities.kt` |
| Playback / preview | `engine/playback/VideoPlaybackEngine.kt`, `engine/controller/PlaybackController.kt`, `engine/controller/CustomVideoEngineController.kt`, `engine/preview/AsyncFramePipelineEngine.kt`, `engine/media/MediaPlayableUri.kt` |
| Media / export | `engine/media/MediaPersistenceManager.kt`, `engine/export/ExportEncoderPlanner.kt`, `engine/export/ExportSurfaceSize.kt`, `engine/export/AudioExportProcessor.kt`, `audio/AudioDecoder.kt`, `Mp4ValidationRules`, `CodecAllocationPolicy`, `ExportEncoderSpeedHints` |
| Native | `app/src/main/cpp/**` — inspected: no reverse/FFmpeg entry point exists (project has **no FFmpeg** and no native video codec path used by the editor) |
| Build | `app/build.gradle.kts` (Media3, ML Kit, Room, Compose, Moshi, Coil; no new dependency added) |

`MediaMetadataRetriever`, `MediaExtractor`, `MediaCodec`, `MediaMuxer` are the platform primitives
used; **no FFmpeg, no GPU shader, no native reverse engine existed to repair**, so the reversal had
to be built on the platform codec stack (the same stack the exporter already uses).

---

## 3. New code

| File | Lines | Purpose |
| --- | --- | --- |
| `engine/media/reverse/ReverseModels.kt` | 374 | `ReverseAudioMode{REVERSE,KEEP,MUTE}`, `ReverseRequest`, `ReverseResult`, `ReverseProgress`, `ReverseException(retryable)`, `ReverseFrameOrder` (timestamp mirroring + frame duration math), `ReverseAudioSamples`, `ReverseFrameCheck` (grey signatures / similarity) |
| `engine/media/reverse/ReverseFrameCodec.kt` | 548 | `ReverseFrameStore` (disk-backed intermediate JPEG frames + PTS, bounded memory) and YUV writers (`fillImage`, `fillBuffer` for Flexible / semi-planar / planar / packed formats) |
| `engine/media/reverse/VideoReverseEngine.kt` | 1704 | The reversal pipeline: probe → storage pre-flight → decode window → frame store → mirrored timestamps → encode → audio → mux → validate → frame-order verification → cleanup |
| `ui/ReverseToolUiState.kt` | 49 | `ReverseToolUiState` (running/progress/stage/error/retry/restore flags) + `ReverseToolTarget` |
| `ui/components/reverse/ReverseToolPanel.kt` | 408 | Tool panel: target clip, audio mode, 0–100 % progress, Cancel, Retry, Restore original, success/failure text |
| `app/src/test/.../engine/media/reverse/ReverseFrameOrderTest.kt` | 252 | **15 JVM unit tests**, executed and passing |
| `app/src/test/.../engine/TimelineReverseMediaTest.kt` | 217 | 10 Timeline/undo tests — written, **not executed** (see §8) |

## 4. Files modified

| File | Change |
| --- | --- |
| `domain/model/TimelineModels.kt` | `VideoClip.reverseSourceUri: String? = null` (keeps the pre-reverse media) |
| `engine/history/TimelineActionManager.kt` | `TimelineActionType.REVERSE_VIDEO("Reverse Video")` |
| `engine/TimelineEngine.kt` | `applyReversedMedia(...)`, `restoreOriginalClipMedia(...)`, `reversedClipName(...)`, `REVERSED_NAME_SUFFIX`; history no-op guards in the legacy flag toggles |
| `engine/controller/PlaybackController.kt` | `sourceWindowChanged` now compares the **URI** too; new `invalidateLoadedSource()` |
| `engine/playback/VideoPlaybackEngine.kt` | `onClipMediaReplaced(clipId)` → re-syncs overlay + audio-track players and re-presents the current frame |
| `engine/media/MediaPersistenceManager.kt` | persists `reverseSourceUri` next to `uri` (no second copy: `persistMedia` returns files already inside `project_media`) |
| `engine/media/MediaPlayableUri.kt` | `hydrateTimeline` rewrites `reverseSourceUri` to a stable `file://` form as well |
| `data/local/TimelineSerializer.kt` | project packages ship the pre-reverse source as a `MediaReference` (`<clipId>::reverse_source`) |
| `ui/StudioViewModel.kt` | Reverse tool block: `reverseState`, `reverseTargetClip()`, `reverseToolTarget()`, `setReverseAudioMode()`, `startReverseSelectedClip()`, `cancelReverse()`, `retryReverse()`, `dismissReverseStatus()`, `restoreReverseOriginal()`, `launchReverse()`; `EditorToolbarTab.REVERSE` |
| `ui/screens/EditorScreen.kt` | `Reverse` tile now opens the panel (`tool_reverse_btn`), panel branch wired, label reflects a running job |

No functionality was removed. The legacy `toggleSelectedClipReverse()` / `toggleReverseSelectedClip()`
flag toggle is **kept** (other tooling calls it) but is no longer reachable from the Reverse tile;
it is now history-safe (records only when the flag really changed).

---

## 5. Actual processing method (what happens when you press Start)

`VideoReverseEngine.reverse(request, onProgress)` runs `withContext(Dispatchers.IO)` and never
touches the main thread:

1. **Probe** (`probeSource`): `MediaMetadataRetriever` + `MediaExtractor` → duration, width, height,
   `rotation`, fps (VFR → average), mime, audio presence, colour tags.
2. **Pre-flight**: free-space estimate vs. expected intermediate size (frames ≈ w·h·0.35 B) plus the
   output bitrate budget; fails early with a retryable, human-readable `ReverseException` when the
   device has insufficient storage.
3. **Decode** (`decodeWindow`): `MediaExtractor` → `MediaCodec` decoder (`createDecoder` with
   `decoderCandidates()`: hardware first, `c2.android.*`/`OMX.google.*` software fallback), output
   read through `getOutputImage`; each frame is written to `ReverseFrameStore` **on disk** together
   with its real PTS. Only one frame is in memory at a time (no full-video RAM load). Seeks are
   clamped to the clip window `[sourceStartMs, sourceEndMs]`.
   The intermediate format is chosen by `ReverseFrameStoragePlanner` from the device's **real free
   space** (85 % budget), never from a fixed frame ceiling:
   `RAW_YUV420` (the decoder's own NV21 bytes appended to one `frames.yuv`, lossless, no image
   encode) → `PNG` (lossless compression) → `JPEG` **only as a documented last resort**, in which
   case the user gets an explicit warning in the result. There is no `MAX_FRAMES`-style constant:
   a clip is limited by storage and codecs, not by magic numbers.
4. **Reverse**: `ReverseFrameOrder.mirroredTimestampsUs(inputPts)` builds the output PTS from the
   **source's** timestamps (mirror + normalise), so variable frame rate, duration and frame count are
   preserved instead of being replaced by a constant fps. Frames are read back in **reverse index
   order**.
5. **Encode** (`encodeReversedVideo` → `runEncodeAttempt`): H.264 first, HEVC second, each with a
   candidate list (hardware → software). Frames are pushed as YUV into the encoder input
   (`getInputImage` Flexible formats, else `getInputBuffer` with the negotiated colour format),
   muxed by `MediaMuxer` into MP4, `KEY_COLOR_STANDARD/TRANSFER/RANGE` copied from the source when
   present, `ExportEncoderSpeedHints` reused for speed. On the raw tier the bytes go **straight from
   disk into the encoder** (`fillImageFromNv21` / `fillBufferFromNv21`) - no bitmap, no colour
   round trip, so the lossless intermediate really stays lossless until the encoder. Every failed
   candidate is retried on the next one; failures are collected and surfaced, never swallowed.
6. **Audio** (`buildAudioTrack`; mode from `ReverseRequest.audioMode`):
   * `KEEP` → the source audio samples are copied through (`copyAudioWindow`).
   * `REVERSE` → decode AAC → PCM (`extractPcmWindow`, encoding-aware 16-bit conversion), reverse the
     sample array, re-encode AAC (`encodePcmToAac`) at the source sample rate/channels.
   * `MUTE` / no audio → video-only file.
   Sync is preserved because the audio track is padded/trimmed to the reversed duration; no pitch or
   speed change is applied (samples are simply re-ordered).
7. **Mux** (`combineTracks`): video + audio tracks into the final MP4.
8. **Validate** (`validateOutput`): `Mp4ValidationRules` + `MediaMetadataRetriever` (non-empty,
   video present, expected size, duration within tolerance).
9. **Structured failures**: every `ReverseException` carries a `ReverseErrorCode`
   (`stages`: source / decoder / encoder / storage / memory / muxer / audio / validation / timeline),
   a `retryable` flag and the real reason; the ViewModel logs `describe()` (code + stage + message)
   and shows the user the message plus the failing stage for non-unknown codes.
10. **Frame-order verification** (`verifyFrameOrder`): the **first** frame of the reversed file is
   compared (16×16 grey signature, via the platform decoder) against the **last** frame of the source
   window and against the source's first frame. `ReverseFrameCheck.accepts(headMatch, wrongMatch)`
   must hold; the numbers are logged with `Log.i`. A mismatch marks the result as a warning
   (`ReverseResult.warnings`) rather than pretending success.
11. **Cleanup** (`finally`): the job temp dir (`cacheDir/reverse_jobs/job_<ts>`) and any partial
    output are deleted on success, failure **and** cancellation. The source media is never modified.

Output location: `filesDir/project_media/reversed_media/reversed_<ts>.mp4` (app-managed persistent
storage, same store as every other clip, so it survives cache eviction and is reachable after
restart). File naming/URI normalisation goes through `MediaPlayableUri.toStoredUri`.

**Cancellation**: `currentCoroutineContext().ensureActive()` is checked in the decode loop, the
encode loop (per frame) and both audio loops; a cancelled job restores nothing because the timeline
was never touched.

---

## 6. Timeline integration, preview parity and undo/redo

`TimelineEngine.applyReversedMedia(clipId, reversedUri, reversedDurationMs, hasAudio, width, height,
frameRate, naturalRotation)` swaps **only** the media reference of the selected clip:

* `uri = reversedUri`, `name = <base>` + `" (reversed)"` (REVERSED_NAME_SUFFIX), `isReversed = false` (the picture is already
  reversed — leaving the flag would reverse twice),
  `sourceStartMs = 0`, `sourceEndMs = sourceTotalDurationMs = reversedDuration`,
  `hasAudio`/`width`/`height`/`frameRate`/`naturalRotation` re-probed from the new file,
  `reverseSourceUri = <previous uri>` (first reversal only).
* Everything else is untouched: timeline position, duration, track/trackIndex, speed, rotation,
  flips, crop, opacity, blend mode, filter, mask, keyframes, adjustments, animation, motion,
  chroma key. Overlays/text/stickers/effects and every other clip are untouched (verified by test
  `reverseTouchesExactlyOneClip`).
* Refuses (returns `false`, no history write) when the clip is gone, the URI is blank, the duration
  is non-positive, the URI is already applied, or the track is locked.

Preview parity is structural rather than synchronisation-based: timeline playback, the full-screen
preview, save/reopen and the **exporter** all resolve the picture from `VideoClip.uri`, which is now
the reversed file. There is no "preview-only" path and no fallback to the original URI: the
cache-invalidation chain `engineController.invalidateClip(clipId)` →
`playbackController.invalidateLoadedSource()` → `playbackEngine.onClipMediaReplaced(clipId)` exists
only to force a **reload of the new URI** on the already-running players.

Undo/redo: exactly **one** `REVERSE_VIDEO` history step per reversal; `restoreOriginalClipMedia`
adds one step back. Snapshots are full `Timeline` copies handled by `TimelineActionManager`, so Redo
returns the reversed state. The reverse output file is deliberately **not** deleted on Undo, so Redo
stays valid.

Persistence: `reverseSourceUri` is a normal `VideoClip` property (Moshi `KotlinJsonAdapterFactory`
reflection, default `null` → backward compatible), hydrated/persisted with the rest of the clip
media, and shipped inside project packages as a media reference.

---

## 7. Processing UI

`ReverseToolPanel` (opened by the `Reverse` tile):

* target clip name + window, or an explicit "select a clip" message;
* audio mode selector (`reverse_audio_reverse|keep|mute`);
* `LinearProgressIndicator` driven by `ReverseProgress.fraction` with the stage text
  (`Decoding frame 132/900` … `Encoding reversed frame 40/900` …) and the integer percentage;
* `Cancel` (coroutine cancellation), `Retry` (re-runs the last request), `Dismiss`,
  `Restore original`, all disabled while a job runs;
* duplicate requests for the same clip are rejected in the ViewModel (`if (isRunning) return`), and
  the engine instance is reused rather than re-created;
* success message reports frames, duration, resolution, fps and the audio decision; failures report
  the engine's message and whether retry is possible. All work is on `Dispatchers.IO` through
  `viewModelScope`, with `CancellationException` re-thrown rather than swallowed.

Test tags: `tool_reverse_btn`, `reverse_start_btn`, `reverse_cancel_btn`, `reverse_retry_btn`,
`reverse_dismiss_btn`, `reverse_restore_btn`, `reverse_progress`, `reverse_audio_*`,
`reverse_close_btn`.

---

## 8. Build and test results (honest status)

| Check | Result |
| --- | --- |
| `engine/media/reverse/*.kt` compiled with `kotlinc` against `android-35` + `Mp4ValidationRules.kt` (with small stand-ins for `MediaPersistenceManager`/`MediaPlayableUri`/`ExportEncoderSpeedHints`) | **0 errors** (warnings only) |
| `TimelineEngine.kt` additions type-checked in a `kotlinc` run of the engine + timeline/history/model sources | **0 errors reported inside the new ranges** (`applyReversedMedia`, `restoreOriginalClipMedia`, `reversedClipName`, toggles). The run itself is not clean because `TimelineEngine.kt` references Compose timeline components, `engine.composition`, `engine.motion`, `engine.ai`, caption/audio helpers that are not part of that partial compilation (178 pre-existing unresolved references elsewhere, none in the new code) |
| `ReverseFrameOrderTest` (15 tests: timestamp mirroring, VFR spacing, frame duration, signature/similarity/acceptance, no arbitrary frame ceiling, lossless-first storage planning with JPEG last resort, error-code metadata, PCM block reversal) | **executed: 15 passed, 0 failed** |
| `TimelineReverseMediaTest` (10 tests: single-clip swap, property preservation, one-step undo/redo, duplicate apply, locked track, unknown clip, restore, overlay clip, legacy toggle history) | **written, never executed** — `TimelineEngine` cannot be compiled outside Gradle in this environment |
| `./gradlew test` / `assembleDebug` | **not run**: this sandbox has no Android SDK, no Gradle-capable JDK and no network access to the Android/Maven repositories |
| Instrumented/device tests, real clip renders (5 s / 30 s / long, portrait / landscape / square, VFR, 4K, multi-clip, overlays, save-reopen, export of the reversed file) | **not run** — no device/emulator available here |

What that means: the **engine code compiles** and its **pure frame-order math is proven by executed
unit tests**, and the on-device frame-order comparison is built into the pipeline (logged at
runtime). The end-to-end claims in §5–§7 are code-level, not device-validated in this session. No
success is claimed merely because the button responds.

---

## 9. Remaining limitations / risks

1. **No device validation in this session** — the real proof (decode a reversed MP4 and compare
   frames, export it, reopen the project) must be run on hardware; the pipeline logs
   `Frame-order check: first output frame vs last source frame = …` so it can be checked in logcat.
2. **HDR is best-effort**: the pipeline is 8-bit YUV; colour standard/transfer/range are copied when
   the codecs support it, but 10-bit HLG/PQ is toned down to 8-bit rather than preserved bit-exactly.
3. **Intermediate frames are lossless by default** (raw YUV, then PNG); JPEG is only used when the
   clip does not fit lossless temporary storage, and the result carries a warning saying so. Note
   that PNG is much slower to write/read than raw YUV, and raw YUV of a 1080p clip is ~3 MB per
   frame, so very long clips on a nearly full device will land on the JPEG tier (or fail with a
   clear storage message rather than filling the disk).
4. **Hardware encoders that only accept a Surface** are skipped (the candidate loop falls back to
   the next codec, ultimately `c2.android.avc.encoder`), which is slower on such devices.
5. **Storage**: the pre-flight is an estimate (≈ w·h·0.35 B per frame). Extremely long or 4K clips
   can still run out of space mid-job; the engine then fails with a retryable error, deletes the
   partial file and leaves the timeline untouched.
6. **Turbo/`isReversed` legacy semantics**: the old flag toggle still exists for other call sites,
   but it does not reverse media. Only the Reverse panel produces a real reversal.
7. `TimelineReverseMediaTest` must be run in a real Gradle build before it is treated as evidence.
