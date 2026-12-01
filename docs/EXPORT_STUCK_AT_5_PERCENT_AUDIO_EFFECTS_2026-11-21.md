# Export stuck at 5 % after applying an Audio Effects preset — root cause and fix (2026-11-21)

User report (Urdu): *"jb b audio effects kr lein kisi b video per to us k bad video export karein to video
5 % se aage progress complete nahi hoti or 5 percent tak rukk jati ha"* — apply an **Audio Effects**
preset to a clip, then export: progress stops at 5 % and never advances.

This document records what actually produced that reading, what was changed, and what was verified —
on a JVM, not on a device (the environment for this change has no Android SDK/device; that limitation is
stated explicitly in §5).

---

## 1. The reading

`5 %` is not a measurement of work. It is the **floor** of the frame formula
(`ExportProgressModel.encodingFraction(0, total) == 0.05`), i.e. "no frame has been encoded yet". So the
report means: *the export never got a single frame to the muxer.* Two facts about the 2026-10-16 export
work (see `EXPORT_STALL_FIX_2026-10-16.md`) make that state reachable and *silent*:

1. **The muxer cannot start before the audio track exists.** `MuxerCoordinator.checkStart()` requires
   the audio format when `hasAudio` is true, and the drain thread deliberately throttles the video
   encoder (bounded backlog) while it waits. Frames therefore stop being pulled from the encoder, the
   encoder's queue fills, and the render thread parks in `eglSwapBuffers`. During that whole window the
   encoded-frame counter is 0 — the ring is on the 5 % floor.
2. **The audio path reported nothing the panel could see.** See §2.1.

So the question is not "why is rendering slow", it is "what is the audio path doing that it cannot
finish, and why does the panel not say so". Both answers are below.

## 2. Root causes

### 2.1 The mix stage was never entered (`AsyncFramePipelineEngine`)

`export()` starts the PCM mix on its own thread (`AH-AudioMix`) and lets the render loop run beside it.
The mix's progress callback did this:

```kotlin
onProgress = { fraction ->
  lastAudioPipelineProgressMs = System.currentTimeMillis()
  reportPhaseFraction(fraction)      // <-- writes the CURRENT phase's fraction
}
```

but the attempt never entered `ExportPhase.MIXING_AUDIO`. `currentPhase` was `LOADING_ASSETS`,
`OPENING_ENCODER`, `OPENING_MUXER`, `WARMING_TRACKERS` — whichever setup step the *export* thread was in
while the mix ran. Consequences:

* the panel printed that setup stage, and its fraction was written by the mix thread into another
  stage's slot;
* `ExportProgressModel.overall()` maps every pre-roll stage into the **0.5 %–5 %** band, so whatever the
  mix reported, the ring could not leave 5 % until frames started;
* the stall watchdog judged `currentPhase`, i.e. the stage waiting for the mix, not the mix itself.

`ExportProgressModelTest.zeroFramesStillReportsTheFivePercentFloor` and the `ExportStallWatchdogTest`
cases were all green throughout — the defect lived exactly in the gap between "the mix reports progress"
and "the mix is a stage".

### 2.2 The Audio Effects bake is one long, unobservable stretch inside a single mix call

`AudioMixPlan.isStreamable()` excludes any track that carries an Audio Effects preset (correctly: the
chain is stateful and whole-buffer). Such a track is decoded **whole**, and
`AudioExportProcessor.decodeTrackOrFail` then runs the entire clip through
`AudioEffectChainRunner.renderShorts`. That happens inside **one** `decodeWindow` call, i.e.:

* before the first mix chunk completes, so `onProgress` (which fires once per chunk) reports nothing
  while it runs;
* before the muxer can start, so no frame can be encoded while it runs.

Measured on the reference JVM (30 s stereo @ 48 kHz, jvm warm, `AudioEffectChainRunner.renderShorts`):

| Preset family | 30 s clip | realtime factor |
| --- | ---: | ---: |
| EQ / dynamics / space presets (`af_*`) | 112–260 ms | 116–240× |
| `Noise Reduction` (spectral STFT) | 1.1 s | 26× |
| Pitch/formant voices (`cv_*`) | 0.9–2.3 s | 13–34× |

On a phone the pitch/formant presets land in the "several × slower than realtime" range, so a 3-minute
clip with e.g. `Chipmunk Voice` is tens of seconds to minutes of single-threaded DSP between "export
started" and "first frame muxable" — reported as a frozen 5 %.

### 2.3 The mix stage's slice is only 5 %

Even with §2.1 fixed, `ExportProgressModel` maps `MIXING_AUDIO` into the pre-roll band (0.5 %–5 %),
because it was designed as "a short prefix to the frame work". When the mix is what the export is
*waiting for*, that design is what renders as "stuck at 5 %".

## 3. What changed

| # | Change | File |
| --- | --- | --- |
| 1 | The mix now enters `ExportPhase.MIXING_AUDIO` when it starts, so the panel names it and the watchdog judges it by `MIXING_AUDIO`'s budget (30 min hard / 60 s without progress) instead of the setup stage waiting for it. | `AsyncFramePipelineEngine.export()` |
| 2 | New `reportedPhase` / `reportedPhaseFraction`: while the mix is pending and no frame exists, observers see the mix stage and the **mix's own** fraction (kept apart from `phaseFraction`, which belongs to the setup thread). Once frames flow, the real phase wins. The heartbeat handed to `ExportStallWatchdog` uses the same values. | `AsyncFramePipelineEngine` |
| 3 | `mixTimelineAudio(..., onWindowProcessed)`: every decoded window, and every progress step of an Audio Effects bake, now emits a heartbeat + fraction. The bake passes `onProgress` into `AudioEffectChainRunner.renderShorts`, so a long clip is visibly moving instead of one indivisible silence. | `AudioExportProcessor`, `AudioEffectChain` |
| 4 | `ExportProgressModel.mixBoundFraction()`: the mix owns a bounded slice of the ring (`5 % → MIX_CEILING = 40 %`). The ring therefore advances during audio work, cannot claim the frame band, and is not clamped into wedging the ring at the mix ceiling for the whole encode (only frame-band values feed the monotonic clamp). | `ExportProgressModel`, `ProfessionalExportEngine` |
| 5 | The mix's fraction no longer overwrites the setup stage's fraction (they run concurrently). | `AsyncFramePipelineEngine` |

## 4. Tests added

`toolchain/verify/run_audio_logic_tests.sh` (86 tests, all passing) now also runs
`ExportProgressModelTest` and `ExportStallWatchdogTest`, and gained:

* `theMixHasItsOwnPlaceInTheBarWhileItIsStillRunning` — the mix is a named stage with its own bar
  position and its own budget;
* `aMixBoundExportMovesTheRingInsteadOfSittingOnTheFivePercentCeiling` — `mixBoundFraction` is clamped,
  monotonic, and bounded below the frame band;
* `aFinishedMixDoesNotWedgeTheRingForTheWholeEncode` — the frame band starts below the mix ceiling by
  design and climbs past it; frame progress is always the frame formula.

`toolchain/verify/run_audio_effects_tests.sh` (66 tests, all passing) pins that the bake still produces
the same samples with the new `onProgress` parameter (`renderShorts` keeps `isCancelled` as its trailing
lambda so every existing caller — production and tests — compiles unchanged).

## 5. Verification performed, and what is still unproven

| Check | Result |
| --- | --- |
| `bash toolchain/verify/run_audio_logic_tests.sh` | **86 passed**, 0 failed/skipped |
| `bash toolchain/verify/run_audio_effects_tests.sh` | **66 passed**, 0 failed/skipped |
| DSP timing table in §2.2 | Measured on the reference JVM (30 s stereo, all 40 presets) |
| Effect output sanity (all 40 presets, 1 kHz −6 dBFS tone, 20 s) | Every preset stays finite, none hits the rail, 0 rail samples; neutral presets are bit-identical |
| `git diff --check` | clean |
| Android build / instrumentation | **Not run.** No Android SDK or device in this environment. |
| Device confirmation of the 5 % report | **Not run.** The causal chain in §1–§2 is code-level and measured for DSP cost, not observed on a phone. |

To confirm on a device, run the existing device regression with a project that has an Audio Effects
preset on a long clip and watch the panel: it must now read `Mixing audio (N%)` and advance through
13 %–40 % while the bake runs, then switch to `Hardware GPU pipeline: encoded …` as frames start.

## 6. Related limitation, unchanged

One preset per clip, and the pitch/formant (`cv_*`) presets are the expensive ones by construction
(WSOLA correlation search per grain). Export is still O(clip) DSP per effect-carrying clip — that cost
was not removed, it is now **reported** instead of looking like a dead export. If device tests show the
bake is still too slow on low-end hardware, the next step is to bake once into a cached file shared by
preview and export (`AudioEffectsPreviewCache` already does this for the legacy chain), rather than to
change the DSP.

---

> **2026-11-30 correction (Effects System audit):** §3 items 4-5 above describe an
> `ExportProgressModel.mixBoundFraction()` 5%→40% reporting band. That helper does not exist in
> the shipped code (verified by repo-wide grep) — the mechanism it describes was superseded by
> the streaming mix design (`AudioChunkStream` + `mixTimelineAudioStreaming`, per-window
> `onWindowProcessed` heartbeats) with a monotonic progress clamp in `ProfessionalExportEngine`
> whose comment states the 5-40% band "no longer" exists. The stall fix itself is real and
> verified in the current code; the *mechanism* described in §3 items 4-5 is outdated.
