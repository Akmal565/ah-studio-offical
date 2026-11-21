# Audio Effects

Apply one preset to the **selected** imported/audio-track clip, main video clip, or video overlay with audio. The original source file is not modified. Audio can be processed directly in its video container; extracting a timeline clip's audio into a lane transfers its preset and disables the video lane's copy of the sound.

## Using the panel

- Choose **Audio Filters** or **Character Voice** and tap a preset. All 40 existing presets use real DSP. A preset replaces this tool's previous preset; legacy Voice Changer, Enhance Voice and Master Audio retain their separate controls and formats.
- While the timeline is playing, the relevant clip's sink picks up the edit without a transport restart. If the playhead is outside that clip, normal playback does not play another clip's audio just because it was selected.
- While paused, the tool auditions up to two seconds of the selected source without moving the playhead. It starts at the current source position when inside the clip, otherwise at the selected clip's in-point. It honors mute/solo. Further changes in the same audition refresh its processor rather than opening another player. Play, seek, scrub, selection change, closing the tool, backgrounding and export end the audition.
- **Output** shows the preset's persisted output trim and adjusts it before its limiter (−24 to +24 dB). **Enabled** bypasses processing without discarding the saved controls. **Reset** restores that preset's defaults. **Remove** clears this tool's processing from the clip. A slider gesture groups its changes into one undo step.

## Implementation

- **Storage:** `AudioClip.audioEffectTool` and `VideoClip.audioEffectTool` hold the full parameter snapshot and enable flag. The regular Moshi timeline serializer and snapshot history own persistence and undo/redo; there is no sidecar audio file for this tool.
- **Routing:** `AudioEffectsTargetResolver` controls what the panel edits. In playback the actual media being loaded owns its sink. `PlaybackManager` owns the main sink; `VideoPlaybackEngine` owns the clip-bound overlay and audio-track sinks. Effect-only edits publish new settings without resetting the render clock. The overlay's audio-only sink works independently of the compositor's picture decoder.
- **Preview DSP:** `AudioEffectsRenderersFactory` keeps Media3 on the decoded PCM path. `AudioEffectsAudioProcessor` passes requested state to `LiveAudioEffectChain`, which uses the existing `AudioEffectChain`. Output gain ramps in sample time; preset switches warm the incoming chain and crossfade rather than immediately exposing a cold graph. Matching state survives sink resets; a seek clears old DSP history.
- **Export:** `AudioExportProcessor` applies the same enabled parameters to decoded clip PCM before pitch-preserving speed conversion. An effect-carrying clip is decoded whole (the chain is stateful), so the export reports that work as its own stage: `Mixing audio (N%)` advances through the bake's own progress instead of pinning the ring at the 5 % pre-roll ceiling — see [export stuck at 5 %](EXPORT_STUCK_AT_5_PERCENT_AUDIO_EFFECTS_2026-11-21.md). The export runner uses a small float workspace and compensates fixed DSP look-ahead. The cache checks the entire effect snapshot rather than just the preset ID or a few controls. The existing timeline mixer performs fades, gain, resampling, summing and overload protection before AAC or Opus encoding.

Live playback is causal and retains platform buffers and preset look-ahead. It is not a bit-for-bit copy of the final mixed, encoded video. See the [workflow audit](AUDIO_EFFECTS_WORKFLOW_AUDIT.md) for validation and known gaps.
