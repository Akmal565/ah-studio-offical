# Master audio

Audio > Master is one of several independent audio tools. The separate **Audio Effects** tool
(presets and character voices, applied live during playback and baked into export) is documented in
[AUDIO_EFFECTS.md](AUDIO_EFFECTS.md); it keeps its own per-clip state and does not interact with
master settings. The legacy Volume, Voice Changer and Record tools likewise keep their own fields.

Select an unlocked audio clip, then open Audio > Master. Changes to EQ, Dynamics,
Clean, and Time are rendered after a short pause; playback and export use the
resulting WAV. Rendering is offline, not real-time. Progress and errors are shown
in the panel. Analyze measures the currently selected clip; Render again retries
the current settings.

A render starts from the pre-master source rather than stacking successive
adjustments. The original source and applied settings are saved with the timeline,
so they survive project reopen and participate in undo/redo. Reset/Restore restores
the original clip source and clears settings. Turning effects off bypasses them while
retaining their parameters. The original source must still be accessible. Undo a
trim, split or source change made after mastering before changing master settings
or restoring; this avoids replacing a different source range. Other clip effects
remain separate. Rendered WAVs are kept because project saves and undo/redo may
still refer to them; they should not be deleted while in use.

Noise reduction learns the first half-second of the selected source range, which
should contain only room tone; it cannot reliably distinguish speech included in
that profile. Very short clips without enough samples for a profile report an error.
The current offline implementation decodes audio into memory and rejects clips that
exceed a conservative share of available heap; trim long recordings before mastering.
