# ENHANCE VOICE TOOL AUDIT & REAL IMPLEMENTATION — 2026-11-20

## User report (Roman Urdu)

> "is project main audio enhance tool ha jb us tool per click krty han to wo work ni kr raha,
> isy set krin jo audio ka volum increase kry 1 real bnayn, upgrade krin, implemention complete
> krin, ui integration krin"

Translation: the "Enhance Voice" toolbar tool did nothing when tapped; it must really increase
the clip's volume, be upgraded, completed and integrated with the UI.

## Root cause audit

The tool (`tool_enhancevoice_btn` → `TimelineEngine.enhanceSelectedAudio()`) only flipped two
fields of the legacy `AudioEffectsSettings` chain (`normalizeVolume = true`,
`noiseReductionDb = 12f`) on the selected clip. Whether the user heard anything depended on
which track the clip lives on:

| Clip track | Preview | Export |
|---|---|---|
| Audio track | `AudioEffectsPreviewCache` bakes the DSP to a WAV — worked (after an async bake) | worked |
| **Main video** | **nothing — `VideoClip.audioEffects` was never processed by any preview sink** | worked |
| **Overlay** | **nothing — same gap** | worked |

A video clip is the most common selection, so the tap felt completely dead. Three further
weaknesses made the tool useless even where it did run:

1. `AdvancedAudioProcessor.normalizePcm` is a no-op whenever the clip's peak already reaches
   full scale (`maxPeak >= 31130`), so "normalise" gave **no volume increase at all** on the
   clips that needed it least — and nothing else raised loudness.
2. There was no OFF state: tapping again silently re-wrote the same two values, and overlay
   clips were not handled by the resolver at all.
3. The only feedback was the generic "action succeeded" toast; nothing showed whether a clip
   was enhanced.

## What was implemented

### B1 — Real loudness-boost DSP (`AdvancedAudioProcessor`)

- New persisted field `AudioEffectsSettings.enhanceGainDb` (dB, 0 = off). Moshi-reflective
  persistence: old project JSON without the field parses to the 0 default, so reopening an
  old project is safe.
- Offline stage `applyEnhanceBoost(pcm, gainDb)` (export + preview bake):
  1. the requested boost (capped at +12 dB) is **always** applied — that is the guarantee the
     old `normalizeVolume` could not give;
  2. very quiet clips get up to +6 dB extra lift toward a −15 dBFS RMS target;
  3. a soft-knee limiter (tanh curve, knee at 0.8 × ceiling, asymptote −0.5 dBFS) keeps the
     boosted signal **louder but never distorted**. Verified numerically: a −17 dBFS sine
     gains 2.08× RMS at +6 dB; a near-full-scale sine gains 1.34× RMS at +12 dB with the peak
     pinned at exactly 0.95.
- Streaming stage `VoiceEnhanceStream` (live sinks): running RMS envelope (30 ms attack /
  250 ms release), per-block linear gain ramp (no zipper noise), identical soft limiter
  sample-for-sample. Measured: a 10-block stream lands within 3% of the offline RMS.

### B2 — Preview parity for video/overlay clips (the actual bug)

- `AudioEffectsAudioProcessor` (the Media3 sink processor) now also carries the legacy boost:
  a wrapped `LegacyPush` makes "clear" distinguishable from "nothing pending", the boost runs
  AFTER the Audio Effects tool chain so the limiter sees the final signal, and the raw
  short/float bypass path boosts in place when no tool preset is active.
- `AudioEffectsProcessorRegistry` tracks the boost per clip (`applyLegacy` / `legacyFor`),
  re-pushes it on `register` / `bind` / `bindMainPreview`, and clears it on `bypassAll` —
  a sink created after the tool was used starts in the correct state, and re-binding the
  main preview to another clip drops the previous clip's boost.
- `VideoPlaybackEngine.syncMainVideoEffects` pushes the active clip's boost every sync (also
  when the binding already matches, so a tool toggle reaches the sink without a playhead
  move); `syncOverlayPlayers` refreshes re-used overlay players the same way.
- Audio-track clips keep the WAV-bake path (offline whole-buffer DSP), so their preview is
  exact; the sinks of audio-track players never receive a legacy push, so nothing is
  double-processed.

### B3 — Export parity

- `AudioExportProcessor`: the PCM cache key now includes `enhanceGainDb` (a stale cache would
  otherwise replay a pre-boost mix) and the DSP gate includes the boost, which runs last in
  `processPcmBuffer` — the same place the preview bake applies it.

### B4 — Toolbar tool semantics (`TimelineEngine.enhanceSelectedAudio`)

- Toggle: ON writes the full chain (noise gate 12 dB, rumble cut −3 dB, presence lift +4 dB,
  peak normalisation, **+6 dB loudness boost**); OFF removes exactly the settings the tool
  wrote and preserves Voice Changer settings (`voiceEffect`, `pitchShiftSemitones`).
- Works on audio, main-video AND overlay clips (overlay was previously impossible).
- Coalesced history (`enhancevoice:<clipId>`, 800 ms) so rapid taps do not flood undo.
- New `isEnhanceActiveForSelection()` exposes the state for the UI.
- `AudioMixPlan.isStreamable` automatically treats boost-only tracks as non-streamable
  (whole-buffer measurement), keeping chunked mixing correct.

### B5 — UI integration

- `EditorScreen` toolbar tile: shows the ON state (`isSelected = enhanceVoiceActive`,
  reactive to timeline + selection) and toasts exactly what happened —
  "Voice Enhanced ON — +6 dB louder, noise cleaned, clarity boosted" /
  "Voice enhancement OFF — original volume restored" / "Select a clip first".
- `VolumeToolPanel` (the Volume tab): a new "Enhance Voice (Loudness Boost)" section with a
  switch (`enhance_voice_switch`) and a 1–12 dB boost slider (`enhance_gain_db_slider`),
  persisted through the same `AudioEffectsSettings` field the tool and the engines read.
- The Record panel's Voice Enhance page already wrote the same chain for new recordings and
  is untouched.

### B6 — Tests (`app/src/test/java/com/example/VoiceEnhancePipelineTest.kt`, 13 tests)

Offline boost loudness/no-loudness contracts, limiter ceiling on loud input, silence
invariance, zero/negative gain bypass, end-to-end `processPcmBuffer` behaviour, streaming
vs offline agreement, streaming limiter across blocks, streaming reset, settings flags, and
the engine toggle (video/audio/overlay, OFF preserves voice changer, unknown clip, undo).

## Deliberate non-goals

- No rewrite of the Audio Effects tool chain (`audioEffectTool`) — it has its own field,
  its own chain and stays independent.
- No change to Master Audio (`masterAudioEdit`) or the export mix gain staging.
- Preview of video/overlay clips uses the streaming approximation (block-wise envelope);
  audio-track previews and all exports use the exact offline stage. Both target the same
  −15 dBFS loudness and share the limiter curve, so the difference is inaudible.
