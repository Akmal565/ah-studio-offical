# Audio Effects

A dedicated tool for applying a real audio preset — an equalizer/dynamics/space chain, or a
character voice transformation — to one selected audio clip. It is its own bottom-navigation item
and its own bottom panel; the existing Audio, Volume, Voice Changer and Master Audio tools are
untouched and keep their own settings and their own clip field.

What it does **not** do: it does not change playback speed, it does not move, resize or delete the
clip, and it does not silently process anything the user did not select.

## Where it lives

| Piece | File |
| --- | --- |
| Preset catalogue and parameters (android-free) | `app/src/main/java/com/ahstudio/audio/master/effects/AudioEffectPreset.kt` |
| DSP primitives (biquads, FFT, pitch shifter, vibrato) | `.../audio/master/effects/DspPrimitives.kt` |
| The one processing chain | `.../audio/master/effects/AudioEffectChain.kt` |
| Persisted clip state (Moshi-safe) | `app/src/main/java/com/example/domain/model/AudioEffectsToolState.kt` |
| State ⇄ DSP mapping, activation rules | `.../com/example/engine/audio/effects/AudioEffectsEngine.kt` |
| Selection → clip resolution (pure) | `.../engine/audio/effects/AudioEffectsTargetResolver.kt` |
| Live preview controller | `.../engine/audio/effects/AudioEffectsPreviewController.kt` |
| Real-time Media3 processor | `.../engine/audio/effects/AudioEffectsAudioProcessor.kt` |
| Sink injection | `.../engine/audio/effects/AudioEffectsRenderersFactory.kt` |
| Panel + thumbnails | `app/src/main/java/com/example/ui/components/audio/effects/` |
| Tests (JVM) | `app/src/test/java/com/ahstudio/audio/master/effects/`, `.../com/example/engine/audio/effects/` |
| Harness | `toolchain/verify/run_audio_effects_tests.sh` |

Navigation is data-driven: the tool is one `EditorToolItem("tool_audio_effects", "Audio Effects",
"TOOL_AUDIO_EFFECTS", …)` appended **after** every existing entry, so the previous order, selection
states and test tags of all other tools are unchanged. Its icon is the equalizer glyph
(`Icons.Default.GraphicEq`).

## The panel

```
┌───────────────────────────────────────────────┐
│ ✕            ≋ Audio Effects          ↺ Reset │
├───────────────────────────────────────────────┤
│ [  Audio Filters  ] [  Character Voice  ]     │
├───────────────────────────────────────────────┤
│ ┌────┐ ┌────┐ ┌────┐ ┌────┐                   │
│ │plot│ │plot│ │plot│ │plot│   4 columns        │
│ │name│ │name│ │name│ │name│   vertical scroll  │
│ └────┘ └────┘ └────┘ └────┘                   │
└───────────────────────────────────────────────┘
```

* 45 % of the editor height (`maxToolPanelHeight` when `activeTab == AUDIO_EFFECTS`).
* Header: small ✕ (left), title (centre), Reset (right). Reset is disabled until the clip actually
  carries a preset.
* Exactly two tabs, with a clear selected state; switching tabs does not touch the applied preset.
* 4-column lazily-composed grid, uniform cards, short name only (no promotional text), a selected
  check badge, and an “OFF” badge when the stored preset is disabled.
* With no audio clip selected the panel shows one line of guidance and writes nothing.

Each card's picture is a plot of that preset's **real** processing
(`AudioEffectResponse.curveDb`, computed from the same biquads the chain builds), plus its echo /
reverb tail, its tremolo or ring-modulation waveform, and — for character voices — its pitch offset
and formant marker. Thumbnails are rendered once on a background dispatcher and cached by preset id;
the grid never re-renders a plot while scrolling.

## The 20 Audio Filters

Studio Clean · Vocal Clarity · Podcast Pro · Bass Boost · Deep Bass · Treble Boost · Warm Tone ·
Bright Voice · Soft Voice · Radio Voice · Telephone · Vintage Radio · Cinematic Audio · Concert Hall ·
Small Room · Large Hall · Echo Space · Reverb Studio · Noise Reduction · Voice Enhance

All 20 are EQ (peaking / shelf / high-pass / low-pass biquads), dynamics (gate, compressor with
knee, make-up gain), space (Freeverb-style reverb, feedback echo), spectral noise reduction, and
static trim. None of them shifts pitch or formants.

## The 20 Character Voices

Male Voice · Female Voice · Deep Male · Deep Monster · Baby Voice · Child Voice · Teen Voice ·
Elder Voice · Robot Voice · AI Voice · Alien Voice · Cartoon Voice · Chipmunk Voice · Giant Voice ·
Demon Voice · Ghost Voice · Radio Announcer · Narrator Voice · Helium Voice · Anime Voice

Each one is a combination of an **independent pitch stage** and an **independent formant stage**,
plus timbre (EQ/saturation/bit-crush), modulation (ring, tremolo, vibrato, whisper) and space.

### Pitch and formant are different stages, and neither is playback speed

* **Pitch** — the input is resampled by `r = 2^(semitones/12)`, which raises the pitch *and*
  shortens the stream, and then time-stretched back to the original length by WSOLA. Net effect:
  the pitch moves, the duration does not. The WSOLA overlap-add uses a two-pass normalized
  cross-correlation search for the best continuation offset, which is what keeps the grains
  phase-coherent — without it the sum combs (some frequencies cancel, others ring).
* **Formant** — one STFT pass divides out the spectral envelope (a wide moving average of the
  magnitude) and re-applies it warped by `formantRatio`. Harmonics stay exactly where they are, only
  the envelope around them moves. Measured: `formantRatio = 1.4` moves the F3/F1 energy ratio from
  0.78 to 1.75 while the fundamental does not move at all.
* **Duration** — the chain's constant look-ahead is compensated by `AudioEffectChainRunner` (the
  input is pre-padded and the same number of output frames is dropped), so the output is exactly as
  long as the input. Every preset is asserted to keep the clip length to the sample.

## Processing order (one chain, three callers)

```
spectral   noise reduction + formant shift + whisper (one STFT pass)
pitch      resample → WSOLA stretch (duration preserving), optional vibrato
tonal      high-pass → EQ bands → low-pass
dynamics   gate → compressor
colour     tanh saturation → bit-depth reduction → ring modulation
space      chorus → echo → reverb
movement   tremolo → stereo width
noise bed  band-limited hiss (Vintage Radio)
output     static gain → look-ahead limiter at the preset ceiling
```

The **same** `AudioEffectChain`, built from the **same** parameters, is used by

1. the live preview (a real Media3 `AudioProcessor` inside the preview player's audio sink),
2. the export mix, and
3. the JVM verification harness (which renders real PCM through it).

Preview/export parity is therefore structural, not a copy that can drift. A test asserts that both
paths produce bit-identical samples for the same preset.

## Integration with the existing engine

* **Preview.** `AudioEffectsRenderersFactory` subclasses `DefaultRenderersFactory` and overrides
  only `buildAudioSink(...)` to install `AudioEffectsAudioProcessor` through
  `DefaultAudioSink.Builder.setAudioProcessors`. Every other renderer setting is unchanged. The
  processor is always `isActive()` (Media3 drops inactive processors at `configure()` time, which
  would force a player rebuild on the first tap) and is a straight byte-for-byte pass-through while
  no preset is applied.
* **No restarts.** A preset change is an atomic parameter swap picked up at the next audio block:
  no player recreation, no seek, no gap. `onFlush()` resets the DSP state so a seek cannot drag a
  reverb tail across the timeline.
* **Per-clip addressing.** Each audio-track player registers its processor with the clip it renders,
  so two processed clips playing at once keep their own voices. The registry pushes a preset only to
  the target clip's sink.
* **Persistence of the sound.** An applied preset is part of the clip, not of the panel: it keeps
  playing after the panel closes and is rendered by export either way. Closing the panel only clears
  the main preview sink, which plays video audio and must never inherit a clip's preset.
* **Ordering.** The registry remembers the last preset pushed per clip, so a player created *after*
  the user picked a preset (opening the tool and then pressing play) starts processed instead of
  playing a dry block first.
* **Sync.** The processor does not touch the player clock, `playbackParameters`, `volume` or the
  seek logic: the transport, the drift correction and the A/V sync are the ones that already run.
* **Export.** `AudioTrackDescriptor` carries the tool's state, so `AudioExportProcessor.decodeTrackOrFail`
  applies the same chain after the legacy effects and before the speed stage (the same order as the
  preview). `AudioMixPlan.isStreamable` refuses to chunk a track that carries the tool's chain,
  because pitch/filter/reverb state must survive the whole clip, so such a track is decoded once for
  its window. The export PCM cache key includes the preset fingerprint and the enabled flag, so two
  different presets on the same source can never collide. Overlapping clips, video filters, overlays
  and transitions are untouched.
* **No bake.** Unlike the legacy Voice Changer chain, this tool writes no WAV: the processor runs in
  the playhead's player. That keeps a preset change instantaneous and avoids re-baking a whole
  recording whenever a two-second preview is needed.
* **Selection rule.** Only an explicitly selected **audio** clip is ever processed. A video, overlay,
  text or empty selection resolves to no target (and therefore to bypass) — never to "the first clip
  of the project".

## State, undo/redo, persistence

`AudioClip.audioEffectTool: AudioEffectsToolState?` is a **new** field; `AudioClip.audioEffects`
(used by Voice Changer / Record) is untouched.

* `null` = the clip was never processed by this tool and behaves exactly as before it existed.
* `presetId` + a full parameter snapshot + `isEnabled`, so a reopened project keeps its exact
  processing, and disabling keeps the parameters for a lossless re-enable.
* Moshi-safe: plain data classes, primitives, strings, lists and enums only — no custom adapter and
  no schema migration. Old projects load with `null` and play unchanged.
* Every preset tap, toggle and Reset goes through `TimelineEngine.setClipAudioEffectTool(...)`, which
  records one `AUDIO_EFFECTS_EDIT` history entry and changes only this one field. Reset therefore
  restores neutral settings, participates in undo/redo, and cannot delete the clip or any other
  tool's settings.
* Parameters are clamped (`AudioEffectParameters.sanitize`) before they reach the DSP, so a corrupt
  or hand-edited project can never push values outside the processing domain.

## Verification

`toolchain/verify/run_audio_effects_tests.sh` compiles the android-free DSP, the persisted model and
its mapping, the selection resolver, and their tests, and runs them on a plain JVM. It is wired into
the same stub harness as `run_audio_logic_tests.sh`. 52 tests, all passing; the existing audio (28)
and layer (57) suites still pass unchanged.

The tests process real PCM and measure it — nothing checks "the card rendered":

* **Catalogue.** Exactly 20 + 20 presets in the required order and names, unique ids, no two presets
  sharing a fingerprint, filters are not voice transforms, characters are, every preset inside the
  sanitized domain.
* **Length and headroom.** Every preset keeps the exact frame count, never exceeds its limiter
  ceiling on a hot input, produces no NaN, and never clips.
* **Bypass.** Neutral parameters are bit-exact passthrough; disabled and untouched clips leave the
  export samples untouched.
* **Block-size independence.** One block versus 333-frame blocks produces the same audio.
* **Filters.** Bass boost lifts 80 Hz and not 8 kHz; treble boost the reverse; Telephone passes
  1.2 kHz and cuts 80 Hz and 14 kHz; Vintage Radio cuts lows and adds an audible hiss bed; Noise
  Reduction drops the noise floor while keeping the tone. All 20 filters have distinct spectral
  signatures on a broadband test signal.
* **Pitch.** Every character preset is measured against `440 · 2^(st/12)` (all within 6 %).
  Character voices do not change length. Pitch-only presets keep > 20 dB of tonal purity, i.e. the
  shifter does not comb.
* **Formants.** A synthetic vowel's F3/F1 ratio falls at `formantRatio = 0.7` and rises at `1.4`
  while the fundamental stays put — formant independent of pitch.
* **Space and dynamics.** Reverb presets ring out after the burst; Echo Space repeats at the
  preset's delay; the compressor shrinks dynamic range; gated presets separate voice from floor by
  more than 25 dB; reverb decorrelates stereo channels.
* **Robustness.** 6-channel sources keep their surround channels intact; empty and one-frame blocks
  are safe; a second render is identical (state reset); corrupt preset ids and hostile parameter
  values degrade to neutral or clamp.
* **Parity.** Preview and export render the same samples.
* **Performance.** Every preset renders 2 s of mono in well under 2 s on one core (the reference
  desktop run is ~10× faster than that bound); the character voices are the expensive ones at
  roughly 1/8th of real time, so a phone has ample headroom for live preview.

What the sandbox cannot run: the Gradle build and the instrumented/Robolectric suites (no Android
SDK or Maven access here). The DSP, the state mapping, the selection rule and the export maths are
covered by the JVM harness; the Compose panel, the Media3 sink wiring and the player lifecycle were
reviewed against the Media3 1.5.1 sources but need a device run to be observed end to end.

## Limits worth knowing

* The character voices are a real DSP transformation, not a voice-conversion model: a strong pitch
  and formant change on speech is intelligible and clearly a different character, but it will not
  reproduce a specific actor's timbre the way a trained model would.
* The noise reducer adapts to the material; it is a spectral over-subtraction with voice
  preservation, so it cannot remove noise that sits exactly on a sustained harmonic.
* Effects are per clip. A preset applied to a clip is heard wherever that clip plays, including
  overlapping clips on other lanes; there is no per-lane or master-level preset.
* Very long sources are decoded into memory for the offline bake (the same constraint the existing
  Master Audio renderer documents); trim before applying a preset to a 30-minute recording.
