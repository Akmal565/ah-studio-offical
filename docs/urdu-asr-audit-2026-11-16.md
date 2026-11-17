# Urdu ASR audit — 2026-11-16

Status: source audit and controlled remediation, NOT accuracy/device acceptance. Supersedes historical claims in `auto-captions-audit.md` where they conflict with this checkout. No human recording or device measurement has been verified in this session.

## Source-inspected path
Paths below relative to app/src/main unless specified.

- UI/controller: java/com/example/ui/components/text/AutoCaptionsPanel.kt; ui/StudioViewModel.kt; engine/ai/AiAutoCaptionEngine.kt (integration search).
- Wiring/providers: java/com/example/captions/android/CaptionsGraph.kt; recognition/SpeechRecognition.kt; recognition/CaptionLanguages.kt; recognition/providers/{OfflineWhisperSpeechEngine,WhisperNativeBridge,VadSpeechChunker,AndroidOnDeviceSpeechEngine,GeminiSpeechEngine}.kt.
- Decode/preprocess: captions/android/audio/AndroidAudioExtractor.kt; captions/audio/Audio.kt.
- Native inference/model: cpp/whisper_jni.cpp; cpp/CMakeLists.txt; cpp/whisper/{whisper.cpp,whisper.h,LICENSE}; assets/captions/models/ggml-tiny-q5_1.bin.
- Transcript/timing: captions/transcript/Transcript.kt; captions/timing/{WordTimestampEngine,CaptionTimingEngine}.kt; captions/engine/AutoCaptionEngine.kt; captions/cache/CaptionCaches.kt.
- Existing evaluation: app/src/androidTest/java/com/example/captions/CaptionAccuracyBenchmarkInstrumentedTest.kt; app/src/test/java/com/example/captions/LocalWhisperAccuracyBenchmarkTest.kt; androidTest/assets/captions_bench/ground_truth.json and WAV files.

## Confirmed defects and risks (not guessed audio diagnoses)

1. **Language override after explicit selection.** `whisper_jni.cpp/nativeTranscribeEx` probes language even for explicit `ur`/`hi`, changing it to English above a probability threshold. This violates user intent; code switching must not override selected language. Remove the exception; auto detection only for auto.
2. **Artificial lexical bias.** Same file: `ScriptPreferenceFilter` adds 1.6/2.6 logits to Arabic/Devanagari tokens and suppresses unrelated scripts. Script is not acoustic evidence. Remove this unvalidated decoding intervention, preserving native model probabilities and explicit language conditioning.
3. **Recognized content deleted.** Same file drops third+ consecutive identical words and any consecutive equal segment regardless of time. Legitimate repetition is lost. Remove text-only deduplication; only evidence-based overlap merging is permissible.
4. **Misleading word precision.** Same file invents 40/60/80ms token/word times for missing alignment; `TranscriptEngine.fromRecognition` falls back to visual-length word estimates. Use segment fallback when native word times are unavailable; downstream timeline fallback requires care because current segmentation consumes CaptionWord. Do not claim forced alignment (none exists here).
5. **Incomplete no-VAD fallback.** `OfflineWhisperSpeechEngine` transcribes only the highest-energy <=28s window and drops short clips <2s. Route all available PCM through bounded windows when VAD fails.
6. **Unvalidated shortened encoder context.** JNI overrides `audio_ctx` for short clips. Remove from correctness baseline; benchmark before restoring optimization.
7. **Broken evaluation hides Urdu errors.** Instrumented benchmark `normalizeForWer` deletes the entire U+0600–U+06FF block, including Urdu letters! Replace with NFC + whitespace-only normalization; retain punctuation, diacritics, digits and character distinctions. Report raw and normalized results separately.
8. **Model validation bypass at runtime.** Existing checksum/header validator exists in `WhisperNativeBridge.kt`, but runtime chooses arbitrary `.bin` fallback and loads assets without checksum verification. Pin the known bundled filename and verify checksum before initialization; validate any materialized fallback too.
9. **Stale recognition cache.** `CaptionCaches.kt` key omits pipeline/model revision. Invalidate cache on this decoding-policy change.
10. **Long-audio boundaries still need work.** Chunker valley splits and outer engine epoch splits have no overlap. Energy VAD is not learned speech detection; can discard low-energy words even with padding. Streaming linear resampler maintains phase but has no anti-alias low-pass. Stereo mean may cancel antiphase speech. These need real recordings, spectral/PTS tests and controlled follow-up, not speculative noise filtering.
11. **Preprocessing formula defect.** `AudioPreprocessor` computes RC with sample period included, effectively making the documented 80Hz high-pass nearly a DC pass-through. Correct RC=1/(2*pi*f), test frequency response. Per-chunk DC removal/peak gain may pump noise; no aggressive denoiser should be introduced.

Offline graph already prioritizes native Whisper; Gemini remains an optional provider, not a mandatory dependency. Five language IDs are already correct (`ur/en/hi/zh/ar`). No evidence that the UI maps Urdu directly to Hindi. The tiny multilingual model and the above policies are plausible contributors; the dominant cause of the user's particular wrong words cannot be identified without their audio and raw output.

## Model decision and provenance

Retain the existing multilingual tiny q5_1 model as a compatibility baseline, NOT a proven Urdu accuracy winner. Expected bytes 32,152,673; expected SHA256 `798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e` (verify actual file separately). Vendored runtime identifies v1.6.2. Runtime MIT license is in cpp/whisper/LICENSE. Upstream sources: https://github.com/ggerganov/whisper.cpp and https://github.com/openai/whisper (MIT). Model conversion provenance/revision must be independently established; a matching local checksum is integrity, not upstream provenance proof.

Comparison plan: tiny/base/small multilingual quantizations on Android CPU, same raw audio and explicit ur; medium/large-v3 only on adequately provisioned devices or server. Large-v3-turbo requires a compatible newer runtime/conversion (do not assume v1.6.2 support). Faster-Whisper is a server/desktop candidate, not drop-in Android JNI. Other engines need demonstrable Urdu model support and licensing before adoption. Compare measured WER/CER, RTF, peak RSS, initialization, thermal/battery and license. No candidate has won a human-Urdu comparison here. No silent lower-model switch, mandatory API, new ASR engine or model binary is introduced.

## Controlled phases

1. This audit before code changes.
2. Repair provable decoding, preprocessing, coverage, integrity and evaluation defects with regression checks; preserve architecture and renderers.
3. Obtain consenting Pakistani human recordings, including user's exact script, manually verified references and timestamp annotations. Existing WAV provenance is not established and must not be labeled human or accepted as exact-script ground truth without listening/verification.
4. Run real model comparison and human-word error review; select model/device tiers explicitly. Implement overlap merge/epoch continuity and genuine alignment only with regression evidence.
5. Android build, five-language tests and physical-device preview/export/memory/battery tests. Acceptance remains blocked until these pass.

Not yet verified: manual correction overwrite protection, selected-segment regeneration, undo/redo, timeline scrubbing/export sync, background lifecycle/low-memory, all other-language recognition. Existing render architecture is preserved; this is not a complete render/export audit. No fabricated WER/CER, before/after text or device figures will be supplied.

## Implemented phase-2 changes and exact file inventory

Production files modified (all below app/src/main):
- `cpp/whisper_jni.cpp`: removed explicit-language override, ScriptPreferenceFilter implementation/callback, text-only repeat deletion, shortened audio_ctx; restored upstream 0.6 no-speech baseline; restricted artifact removal to exact markers instead of arbitrary parenthesized speech; no invented word/segment durations; invalid token alignment drops to segment output. Native inference failure/abort now throws rather than returning an empty English success result.
- `java/com/example/captions/recognition/providers/OfflineWhisperSpeechEngine.kt`: pinned bundled filename, runtime asset checksum, validation of fallback disk copy, rejects English-only model for explicit non-English language; VAD failure covers all PCM instead of a single best window, including short clips. Existing memory-bounded outer epochs remain in use.
- `java/com/example/captions/recognition/providers/WhisperNativeBridge.kt`: rejects invalid parser spans instead of inventing 40/120ms durations. Existing model validator reused, not duplicated.
- `java/com/example/captions/audio/Audio.kt`: corrected high-pass RC formula.
- `java/com/example/captions/cache/CaptionCaches.kt`: revision salt invalidates pre-fix recognition results.
- `java/com/example/captions/transcript/Transcript.kt`: NFC + Unicode-space normalization without letter/word folding; retains rawText; missing word alignment stays one segment-timed text unit using existing renderer data type, source NONE. Existing withEstimatedWords API retained as no-op; generic WordTimestampEngine remains for non-ASR callers. Fine-grained karaoke is unavailable on a segment-only result rather than faked.

Test files modified:
- `app/src/androidTest/java/com/example/captions/CaptionAccuracyBenchmarkInstrumentedTest.kt`: preserves Urdu alphabet in scoring, no hypothesis truncation, correct CPU milliseconds (Android Process.getElapsedCpuTime already returns ms), explicitly identifies synthetic fixtures. This benchmark still compares decode configurations, NOT the full old/new native pipelines.
- `app/src/test/java/com/example/captions/LocalWhisperAccuracyBenchmarkTest.kt`: same conservative normalization policy.
- `app/src/test/java/com/example/captions/{TranscriptUtteranceFallbackTest,TranscriptUtteranceTextPreservationTest}.kt`: update regression expectations from invented word timings to segment-only fallback while preserving text and timeline output.

New files:
- This audit/report.
- `app/src/test/java/com/example/captions/UrduRecognitionPolicyTest.kt`: five-language mapping, lexical normalization, raw transcript retention, segment fallback, DSP frequency-response regression.
- `toolchain/verify/urdu_asr_score.py` and `test_urdu_asr_score.py`: host-side repeatable scoring of verified human-recording ASR exports, per-word edit paths, raw/normalized WER/CER, aggregate corpus WER/CER, optional LID and matched-segment timing MAE. Refuses missing human verification and audio checksum mismatch. No synthesis or transcription generation. Human verification is a curator assertion, not automatically proven by this tool.

No production ASR service/repository/class or model binary added. No unrelated UI, JNI architecture, C++ standard, renderer, timeline or export code changed. Removed unsafe heuristics, not working alternate providers; no confirmed fake production transcript generator was found in the inspected path. A complete-project dead-code certification is NOT claimed.

## Validation actually performed

- Bundled file SHA-256: **matches** `798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e`; size **32,152,673 bytes**. This verifies identity against the repository pin, not external conversion provenance or Urdu accuracy.
- `python3 -m unittest discover -s MYCODE2-main/toolchain/verify -p test_urdu_asr_score.py -v`: **4 passed**. These test scoring mechanics; they are NOT ASR accuracy measurements.
- `g++ -std=c++17 -fsyntax-only` on modified `whisper_jni.cpp`, using OpenJDK 17 headers temporarily fetched from openjdk/jdk17u tag jdk-17.0.13+11: **passed**. Headers removed afterward. This is host syntax checking, NOT Android NDK linking or inference.
- `git diff --check`: **passed**.
- From Android project root: `sh gradlew :app:assembleDebug :app:testDebugUnitTest`: **blocked**, exit 1: JAVA_HOME unset and no java executable. New/updated Kotlin tests have NOT run. No adb/device tool available in PATH. No Android build, emulator or physical-device success claimed.
- Actual human Urdu WER/CER: **not measured**. Before/after user-audio transcript: **unavailable**. Model comparison: **not run**. Device RAM/CPU/battery/RTF and export synchronization: **not measured**. This session has not run audio inference, so this is a remediation patch, not successful-recognition certification.

## Human recording and acceptance protocol

A real speaker recording cannot be created by code or substituted with TTS. Record a consenting native Pakistani Urdu speaker reading the exact user script below, and retain the unedited original audio/video with checksum and a manually checked verbatim transcript. Deviations from the script must be reflected in the reference, not treated as model errors.

> السلام علیکم! آج ہم AH Studio میں آٹو کیپشنز کے نئے فیچر کو ٹیسٹ کر رہے ہیں۔ اس ویڈیو میں ہم دیکھیں گے کہ بولے گئے الفاظ کتنی درستگی کے ساتھ اردو میں لکھے جاتے ہیں۔ اگر آپ اپنی ویڈیو میں کیپشنز شامل کرنا چاہتے ہیں تو آٹو کیپشنز کے بٹن پر کلک کریں، اردو زبان منتخب کریں اور Generate پر کلک کریں۔ اب سافٹ ویئر آپ کی آواز کو سمجھے گا اور بولے گئے الفاظ کے مطابق کیپشنز تیار کرے گا۔

Collect separate conversational, fast, slow, noisy, code-switched, similar-sounding, multi-minute, and multi-speaker recordings. Do not derive ASR hypotheses from this text. Annotate sentence boundaries and segment timestamps manually. Existing androidTest benchmark source explicitly describes its fixtures as **espeak synthetic speech**; those are smoke tests only, not the human acceptance set.

Scoring input JSON (store audio outside Git) must contain `model` (source/revision/checksum), `conditions` (device/runtime/threads/audio conditions), and nonempty `recordings`. Every recording needs `id`, `audio` (path relative to JSON), `audio_sha256`, `human_verified: true`, `reference`, `hypothesis` (exported actual inference). Optional `language`/`predicted_language` and manually paired `reference_segments`/`hypothesis_segments` enable LID and exact-text boundary MAE. Segment objects have `text`, `start_ms`, `end_ms`. Unmatched segments produce null timing MAE, never fabricated precision. Sentence-boundary error classification and per-word forced alignment remain manual/unimplemented. Insertions include repeated words in the per-token edit path; repeated reference speech is retained.

Run:
```
python3 toolchain/verify/urdu_asr_score.py /path/to/human-results.json --output /path/to/score.json
```
NFC + whitespace only; no Urdu/Arabic character folding, punctuation removal, lowercasing, digit folding, diacritic stripping, translation or lexical correction. WER uses whitespace tokens. CER counts Unicode codepoints including spaces. Empty-reference rates are null rather than falsely zero. Keep raw and normalized transcripts/results. Score the same versioned corpus before and after, and set a reviewed regression threshold only after a baseline exists.

## Remaining acceptance blockers

- No winning model selected by human Urdu measurements; tiny remains an explicit compatibility baseline, not a quality endorsement. No model download/tier picker added; pinned bundled integrity only. Independently verify model source revision and model license provenance before distribution.
- VAD-positive slicing can still omit speech; valley/outer epoch boundaries still lack overlap and context merge. No claim of complete boundary-loss fix.
- No learned VAD, optional denoiser, clipping count, anti-alias resampling correction, forced aligner or speaker accuracy validation added.
- Native allocation-failure/low-memory lifecycle, concurrent requests, cancellation races, background lifecycle and unload policy still need device tests.
- Existing editing/undo/regeneration/manual-correction preservation, source trim fallback, render/scrub/export sync remain unverified.
- New segment-only fallback can produce long captions and whole-segment highlighting. It intentionally avoids unsupported per-word precision; device UI/export review required.
- Other four language mappings preserved in source, but recognition quality has not been tested.

**Acceptance: INCOMPLETE.** Do not release this as an accuracy-verified Urdu engine until Android builds and physical-device human-audio tests pass.

## Follow-up: user recording supplied

After the initial audit, the user identified a recording on main: `audio urdu1/WhatsApp Video 2026-11-16 at 20.41.13.mp4`. Actual host inference has now been performed using the existing bundled multilingual model on its decoded 30.4-second audio. See `urdu1-recording-asr-check-2026-11-16.md` for source checksum, conditions, three unedited outputs and timings. Auto language detection selected **hi, p=0.897585**; explicit ur produced Urdu script but questionable lexical output. This supersedes the initial session's “no audio inference” status only; WER/CER, human transcription, model comparison and Android acceptance remain incomplete.
