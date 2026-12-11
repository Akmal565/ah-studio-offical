> Historical audit: model packaging, provider options, and fallback statements below are superseded by `WHISPER_SMALL_AUTOMATIC_MODEL_2026-12-09.md`; Auto-Captions now uses downloaded Whisper Small only.

# Auto captions — source audit and corrective pass, 2026-12-09

## Verdict

Offline-first captions exist, but **neither full accuracy nor release acceptance is established**. This pass audits the checked-in Android implementation, corrects the defects below, and adds regression tests. It does not add or train a new speech model. Older architecture documents claiming custom model import or 100% offline operation do not describe this checkout.

## Path and capabilities inspected

- `AutoCaptionsPanel` and `StudioViewModel` expose source, spoken/output language, pacing, styles, optional speaker detection, review/edit, SRT import/export and cancellation. AI Suite uses the same main orchestration.
- `TimelineCaptionPlanner` chooses source segments; `AndroidAudioExtractor` probes, trims, decodes and resamples; `AutoCaptionEngine` performs bounded epoch processing, energy VAD, transcription, optional MFCC speaker clustering, segmentation and timing; `AIToolsService` maps captions to the project. `TimelineEngine` commits auto captions in a batch, keeping manual text.
- Registry selects available compatible offline Whisper, then Android device speech, then configured Gemini. Gemini sends PCM-derived WAV to the provider; this is not a fully offline feature. The panel now states the potential cloud fallback, but it does **not** provide a per-run cloud consent switch. Device speech availability and language support depend on the Android device.
- Native `whisper.cpp` uses the bundled multilingual **tiny Q5_1** model. Asset checksum observed: `798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e` (also enforced by build configuration). There is no model selector or custom model import in this checkout. The model is a speed/size tradeoff, not a guarantee of transcription quality.
- Cue segmentation, word timing, text rendering, RTL styling, subtitle parser/exporter, translation/transliteration and diarization are separate stages. Whisper token times and presentation-only proportional times are estimates, not validated forced alignment; Roman Urdu is transliteration rather than verbatim recognition. MFCC clustering is not validated speaker identification.

## Corrected in this pass

1. **Cross-provider cache contamination:** recognition cache keys omitted the provider, so a selected engine could reuse another engine's transcript. Keys now include provider ID and a new policy version; mismatched or malformed records are rejected. Old entries become misses. Cache still keys on URI rather than media content hash, so in-place file replacement, provider model changes under the same ID, and future policy changes require invalidation. Concurrent cache writes and size/retention deserve further work.
2. **Incomplete AUTO timelines and explicit track ordering:** AUTO previously omitted muted main-track clips whenever another main-track clip was unmuted; VIDEO/AUDIO explicit modes processed unmuted clips before earlier muted clips. AUTO now includes main-track original audio in timeline order, and explicit modes also use timeline order. This intentionally follows existing muted-original-audio policy; it is not a mix of audible timeline tracks. AUTO still prioritizes video over voiceover and can choose unsuitable audio; choose the source explicitly. MIXED transcribes segments separately, not an actual simultaneous audio mix.
3. **False English translation:** Android device speech and Gemini providers ignore the speech-translation option; the pipeline nonetheless labelled results as English. Providers now explicitly declare this capability; only bundled Whisper declares it, and unsupported translation fails before probing/decoding instead of returning untranslated speech as English. This is not evidence of translation quality.
4. **Imported/edited word timing bounds:** minimum 80 ms per word could extend highlights beyond the clip, and subtitle imports extended short cues to 400 ms. Valid imported cue durations are now preserved, invalid/zero-length cues are skipped, and proportional presentation estimates remain inside the cue; extremely short cues with more words than milliseconds have no fabricated word timings.
5. **Cancellation and disclosure:** both generation paths now rethrow coroutine cancellation rather than converting it to a normal failure. Progress names the actual selected provider rather than asserting offline. UI discloses potential cloud fallback and no longer displays a completion badge based only on offline readiness.

Regression cases are in `OfflineAutoCaptionsLogicTest.kt`: provider/translation cache isolation, rejecting unsupported translation before decode, mixed mute timeline order, and cue/word boundaries. Existing translation fake explicitly declares support.

## Remaining release blockers / follow-up

- **Accuracy:** prior `docs/urdu1-recording-asr-check-2026-11-16.md` records a user-described Urdu sample auto-detected as Hindi; it has no verified human transcript. Explicitly selecting Urdu avoids that particular auto-language selection, not recognition mistakes. Do not claim WER/CER from it.
- **Models:** compare licensed multilingual base/small and task-specific candidates with tiny on the same consented, manually transcribed Urdu, Hindi, English, code-switching, quiet/noisy and music datasets. Record checksum, parameters, raw outputs and dataset provenance. Measure per-language WER/CER (with normalization policy), hallucinations on silence/music, timestamp error, runtime, memory, storage and battery on representative Android devices before choosing a model. Avoid silently rewriting recognized text. Larger model assets are not included here.
- **Source/timeline safety:** MIXED is not mixed PCM; simultaneous speech, voiceover over video, overlapping captions, trim/speed boundaries, and clips shorter than the existing minimums need device end-to-end tests. Long-running jobs currently do not snapshot-guard against unrelated timeline edits before batch replacement. Estimated timings and clipped boundaries need renderer/export checks.
- **Privacy and provider controls:** add explicit provider selection/consent before any cloud upload across all entry points; verify network, credentials and data retention policies. The offline-ready badge describes availability, not necessarily which provider a run uses.
- **Translation and speakers:** evaluate translation adequacy, mixed languages, transliteration, speaker identity consistency across segments and overlap; surface uncertain words for human review. Calibrate model confidence before using it as accuracy.
- **Audio and UI:** quantify VAD misses (full-window fallback only covers zero detected regions), quiet/noisy audio, stereo phase cancellation, cache invalidation and storage. Verify cancel/retry, lifecycle, undo, SRT round-trip, Arabic/Urdu RTL, karaoke highlighting, GPU/software preview and exported video on real devices.

## Verification in this environment

- SHA-256 of checked-in model matches the build specification.
- `python3 -m unittest discover -s toolchain/verify -p 'test_urdu_asr_score.py' -v`: 4 passed. These are scoring-tool tests, **not** ASR accuracy measurements.
- Android/Kotlin build and new regression tests could not be run here: no Java/JDK, Kotlin compiler or Android SDK is installed. No real audio inference, Android device, WER/CER, timing accuracy, or performance validation was performed in this pass.
