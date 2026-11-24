# Auto Captions: Urdu Accuracy and Pipeline Audit

**Audit date:** 24 November 2026  
**Scope:** Android Auto Captions source, providers, audio pipeline, timing, UI, tests and existing diagnostic evidence.  
**Verdict:** The implementation has useful offline and RTL foundations, but Urdu accuracy is **not validated and not release-accepted**. The bundled recognizer is Whisper tiny quantized; the repository contains an actual diagnostic in which auto language identification classified a user-described Urdu recording as Hindi. No verified transcript exists for that recording, so neither accuracy nor a WER/CER can be stated. This report deliberately separates source-code fixes from evidence that requires human audio annotation and Android devices.

## Executive summary

The production path is an Android/Kotlin pipeline around vendored `whisper.cpp` v1.6.2. The bundled multilingual model is `ggml-tiny-q5_1.bin` (31 MiB; SHA-256 `798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e`). The model is configured for 16 kHz mono PCM. The UI offers Auto Detect and explicit Urdu selection; an explicit `ur` request is passed through as Urdu and is not rewritten to Hindi. Auto detection remains a model decision and is demonstrably fallible for Urdu/Hindi-near speech.

This audit found and fixed one reproducible pipeline defect: the generic streaming-provider paths recreated a stateless resampler for every decoder block, resetting fractional sample phase at each block. This can introduce sample-count drift and block-boundary discontinuities for non-16 kHz chunked sources. A stateful block API is now used in Offline Whisper, Android on-device speech and Gemini WAV submission, with a regression test for irregular 48 kHz block sizes.

No better model was selected: the project has no controlled, independently verified Pakistani Urdu corpus with exported hypotheses from each candidate engine. The existing tiny model remains the compatibility default, not an accuracy endorsement. The Android/JVM Gradle tests could not execute in this environment because Java/JAVA_HOME is absent. Python scoring-tool tests did run successfully (4 tests). No before/after WER, CER, timestamp MAE, Android performance or memory result is claimed.

## 1. Architecture traced from media to caption

1. **Entry/UI:** `AutoCaptionsPanel.kt` exposes spoken-language selection (`Auto Detect`, Urdu, English, Hindi, Arabic, Chinese, Spanish), source selection, progress, cancel/retry/error display, caption list/edit workflow, style/output options, and SRT export. The output-script choice is distinct from recognition language; Roman Urdu is an explicit output action, not a default Urdu conversion.
2. **Provider graph:** `CaptionsGraph.kt` registers, in offline-first order, native `OfflineWhisperSpeechEngine`, Android `SpeechRecognizer` on-device fallback, and optional `GeminiSpeechEngine`. Provider availability is refreshed at run time. Gemini is online and uses the existing AI provider credentials; it is not required when an offline provider is available.
3. **Media metadata/extraction:** `AndroidAudioExtractor.kt` probes audio track, codec, channel count, sample rate and duration; seeks to a source window; decodes via `MediaExtractor`/`MediaCodec`; mixes channels to mono; converts PCM float/16-bit samples; streams through a phase-retaining resampler to 16 kHz; emits 1-second chunks and the tail with relative timestamps. Codec failures and zero decoded samples are surfaced as errors. The extraction flow is bounded by requested source window, while the caption engine handles trim fallback.
4. **Preprocessing/VAD:** `AutoCaptionEngine.kt` builds bounded 120-second epochs. It tracks audio levels, uses an energy-based VAD on a boosted analysis view and feeds a more conservative (2x gain cap) view to Whisper. VAD speech islands are merged and padded for inference. If no islands are detected, the full window is attempted, preventing a complete VAD miss from silently yielding zero speech. This does not guarantee that partial VAD omissions are recovered. High-pass/DC handling remains conservative but has not been benchmarked on noisy Urdu.
5. **Recognition:** `OfflineWhisperSpeechEngine.kt` uses JNI into the vendored whisper.cpp implementation, normally with a 5-way beam, `best_of=1`, temperature 0 with fallback increment 0.2, `no_speech_thold=0.6`, `entropy_thold=2.4`, blank/non-speech suppression, token timestamps enabled, and no max-token cap. The exact explicit language is locked across slices. In auto mode, language is detected from a probe of up to six seconds of the longest speech island and then locked for that run; this avoids slice-to-slice script flips but can consistently choose the wrong language. `-translate` is only used when English translation is requested.
6. **Recognition alternatives/provider fallback:** The registry supports alternative engines, but there is no automatic multi-engine consensus/verification or confidence-calibrated candidate selector. Gemini is a separate provider, not a guaranteed second-pass verifier. Auto language selection is not an Urdu-specific classifier.
7. **Transcript/timing:** Whisper JSON is parsed into utterances, token/word timings and confidence. `TranscriptEngine` retains raw utterance text and, when measured word records are absent, represents the whole utterance as one timed unit rather than fabricating per-word timing. `WordTimestampEngine.estimate*` remains available for subtitle-import/helper paths; it must not be treated as measured ASR alignment. Native token timestamps are not a forced-alignment model and their accuracy has not been measured against manual boundaries.
8. **Segmentation/sync:** `CaptionSegmentationEngine` groups by punctuation, gaps/silence, line length and reading rate. `CaptionTimingEngine` orders/clamps cues and avoids overlap where possible. `AutoCaptionEngine` maps trimmed-window results back to source time and constructs the project/timeline. Long-file processing uses epochs. Diarization is optional and MFCC-based; it is not neural diarization and its Urdu/multi-speaker quality is not established.
9. **Rendering/export/translation:** Native text rendering uses Android layout/bidi and Urdu font assets; the GPU/software preview/export paths have dedicated RTL/karaoke tests. Subtitle parsers/exporters cover SRT/VTT/ASS/TXT. Urdu-to-Roman transliteration and English translation are output transformations and can change text; they are not used to “correct” the verbatim Urdu transcript.

## 2. Model and Urdu recognition audit

- **Provider/model:** Offline primary is vendored whisper.cpp v1.6.2 and the bundled multilingual tiny Q5_1 GGML model noted above. The model checksum is verified at load/package-test time. The APK model test expects multilingual vocabulary size 51,865 and quantization type 2009/Q5_1. Model provenance/license verification and comparisons against base/small/large or specialized Urdu models remain open.
- **Model limitations:** Tiny quantization/model capacity is a quality/latency tradeoff. Whisper is multilingual but does not make Urdu/Hindi orthographic/language identification unambiguous. Code-switched English/Punjabi/Arabic names and uncommon Urdu vocabulary are vulnerable. No lexicon is allowed to overwrite words without acoustic evidence; no grammar rewrite is applied.
- **Observed Urdu/Hindi failure:** `docs/urdu1-recording-asr-check-2026-11-16.md` records actual host inference on a user-described Urdu 30.4-second clip with the bundled tiny model. With `auto`, language identification returned `hi` at model probability 0.897585 and primarily Latin-script mixed output. Explicit `ur` returned Urdu script but visibly unstable technical and ordinary words across preprocessing runs. There is no verified human transcript; those outputs are hypotheses and no WER/CER is available. This is a concrete LID warning, not an accuracy score.
- **Manual language control:** selecting Urdu is the current correct mitigation when the user knows the speech is Urdu. It prevents the engine choosing Hindi but cannot ensure lexical correctness. The app must not silently convert a Hindi-labeled result to Urdu script or return Roman Urdu by default.
- **Confidence:** Provider token confidence is not yet calibrated against Urdu correctness. Low-confidence words are not consistently exposed in the UI as a review queue. A second-pass workflow and unresolved-word flagging remain future work; a language model/LLM rewrite is specifically not recommended.

## 3. Root causes and confirmed code risks

### Confirmed from existing evidence/source

1. **Auto LID can map Urdu to Hindi.** The recorded clip above reproduces this. The underlying tiny model's auto-LID is not sufficiently reliable to use as a Pakistani Urdu guarantee.
2. **Capacity/quantization and domain gap.** A tiny quantized general multilingual model has limited robustness for fast speech, names, mixed Urdu-English, Punjabi influence, noise and music. There is no measured comparison to establish a better candidate.
3. **Per-block resampling phase reset (fixed in this change).** `OfflineWhisperSpeechEngine.transcribe`, `AndroidOnDeviceSpeechEngine.transcribe`, and `GeminiSpeechEngine.writeWav` previously applied a fresh stateless resampler to each non-16 kHz block. Fractional input/output phase was discarded on every block. The paths now share a stateful resampler instance for the entire flow, with source-rate updates on format changes.
4. **VAD boundary risk.** Energy-only VAD can omit quiet consonants/words, misclassify music/noise, and split speech islands. Padding mitigates hard edges but does not prove recovery of all missed islands. Full-window fallback only activates when no region is detected, not when some speech is missed.
5. **Alignment claims need qualification.** Token-level timestamps from Whisper are estimates; imported captions and missing-token fallbacks may use segment-only/estimated presentation. There is no forced-aligner/manual boundary benchmark.

### Existing fixes verified by source inspection (not re-benchmarked here)

- 48 kHz downmix/resample now happens before sample-based chunk accounting; the historical 3x chunk timestamp drift was addressed by `StreamingLinearResampler` and has a sample-count regression test.
- Audio extraction seeks and trims to requested source windows; zero-sample/invalid decode is reported and one full-window recovery is attempted.
- Silence analysis uses actual energy VAD regions; optional diarization is skipped when disabled; PCM epoch buffering is capped at 120 seconds.
- Missing provider word timestamps no longer discard utterance text; raw utterance text is preserved.
- Explicit language tags remain distinct (`ur`, `hi`, etc.) and Urdu RTL rendering/export paths have tests.

These code-level fixes do not prove their physical-device end-to-end behavior in this run.

## 4. Implemented change in this audit

**Files changed:**

- `app/src/main/java/com/example/captions/audio/Audio.kt` — added `StreamingLinearResampler.process(FloatArray)` as a state-preserving block API.
- `app/src/main/java/com/example/captions/recognition/providers/OfflineWhisperSpeechEngine.kt` — keeps one streaming resampler across source PCM chunks.
- `app/src/main/java/com/example/captions/recognition/providers/AndroidOnDeviceSpeechEngine.kt` — same stateful chunk conversion.
- `app/src/main/java/com/example/captions/recognition/providers/GeminiSpeechEngine.kt` — same stateful conversion while writing the WAV request.
- `app/src/test/java/com/example/captions/OfflineAutoCaptionsLogicTest.kt` — regression test for irregular 48 kHz block lengths preserving 16 kHz sample count.

This corrects sample stream continuity; it does not improve the acoustic model or claim Urdu recognition improvement. The 16 kHz production Android extractor path is unaffected by the new branch for already-target-rate chunks.

## 5. Tests, dataset and metrics

### Executed in this environment

- `python3 toolchain/verify/test_urdu_asr_score.py`: **4 passed**. These validate scorer mechanics, Unicode distinctions, insertions/deletions, checksum validation and null timing behavior. They are not ASR accuracy tests.
- `python3 -m py_compile toolchain/verify/urdu_asr_score.py`: passed.
- Manual resampler arithmetic check for irregular 48 kHz blocks: output count matched 64,000 samples for four seconds. This is a lightweight algorithm check, not Android execution.
- `bash gradlew :app:testDebugUnitTest --tests 'com.example.captions.*' --no-daemon`: **not run**; failed before Gradle startup because no `java` command / `JAVA_HOME` exists in the environment. `./gradlew` is also not executable in this checkout, so invocation requires `bash gradlew`.

### Existing repository test assets

- `app/src/test/resources/captions/SOURCES.md` identifies a real Pakistani Urdu studio sample, a real Urdu+English mixed recording, and real Hindi/English/multi-speaker samples. Their source notes are valuable provenance, but no independent verification of each exact verbatim reference is asserted here.
- `app/src/androidTest/assets/captions_bench/` includes `ur_normal`, `ur_slow`, and `ur_quiet` along with other languages. The prior audit describes these generated/eSpeak fixtures as synthetic smoke tests. Treat them as DSP/model smoke tests only; they do not satisfy the user's independently human-verified real-audio acceptance dataset.
- `AutoCaptionsTenPointVerificationTest`, `CaptionAccuracyBenchmarkInstrumentedTest`, `AutoCaptionsApkModelInstrumentedTest`, and `AutoCaptionsPreviewExportInstrumentedTest` cover code paths including Urdu inference, model packaging, long-audio memory, cancellation, preview/export, SRT/VTT, and RTL layout. None was executed here; several need a real Android device/native library/model. Test existence is not a passing result.

### Accuracy and timing results (honest status)

| Metric | Baseline before code change | After code change | Status |
|---|---:|---:|---|
| Urdu strict WER / CER | Not measurable: no independently human-verified transcript paired with the actual recorded diagnostic audio | Not measured | No claim |
| Urdu normalized WER / CER | Not measurable on a verified corpus | Not measured | No claim |
| Urdu LID accuracy | One recorded auto-LID miss on a user-described Urdu clip; no corpus denominator | Not measured | Not an accuracy percentage |
| Word/caption boundary MAE | No manually paired boundaries | Not measured | No claim |
| Processing time / memory | Existing host diagnostic gives model inference runs only (not Android E2E); see source recording report | Not measured | No before/after comparison |
| Resampler count check | Existing 48 kHz regression covers the native `push` resampler path | New irregular-block `process` regression added but Gradle test unavailable | Pending JVM/device run |

The scorer at `toolchain/verify/urdu_asr_score.py` reports raw and NFC-plus-whitespace normalized WER/CER and substitutions/deletions/insertions; it requires audio checksums and `human_verified: true`. It intentionally does not fold Urdu/Arabic letters, remove punctuation or diacritics, lowercase, translate or correct words. A timestamp MAE is emitted only when exact-text segments are manually paired. Use it with recordings outside Git and preserve original audio and raw hypotheses.

## 6. UI/playback/export audit

Source inspection confirms the language menu contains explicit Urdu; RTL Unicode is passed as normal text rather than manually reversed; the project contains Urdu Nastaliq fonts; UI offers caption review/edit and progress/cancel/error paths; subtitle parsing/export supports SRT and VTT (and ASS/TXT); and preview/export tests exercise Urdu Nastaliq and karaoke timing. The actual Android rendering, user selection persistence, synchronization under scrub/playback, SRT/VTT visual round-trip and long export were not device-verified in this turn. No unrelated UI redesign was made.

## 7. Remaining limitations and acceptance blockers

1. Collect real recordings for the requested categories (basic, natural, fast, slow, noise/music, multiple speakers, Urdu-English, Urdu-Punjabi, Arabic terms, ages/voice types/mobile/studio). Each must retain original media plus SHA-256 and a separately human-verified verbatim transcript and, for timing tests, manually paired boundaries. The provided scripted example text is not audio.
2. Run the same checksum-pinned human corpus through the baseline and candidate engines with settings/versions recorded. Compare bundled tiny against suitable Whisper base/small and feasible Urdu-specific candidates on the same audio; include device RAM, latency, power and license/provenance. Do not select by assumption or introduce a paid API without explicit cost/configuration disclosure.
3. Evaluate LID confusion matrix Urdu/Hindi/Punjabi and code-switch handling. Preserve explicit Urdu selection. Automatic Urdu prioritization can bias true Hindi; any such mode must be a user choice, not an unverified forced rewrite.
4. Add Urdu confidence calibration, a review/uncertainty UI, and (only if feasible) evidence-based alternate decode comparison. Avoid grammatical or LLM rewriting.
5. Test VAD omissions, chunk context continuity, gaps, clipping and noise with real media. Consider a learned VAD and forced alignment only after benchmark evidence; do not advertise estimated token timestamps as exact.
6. Run unit/integration tests with JDK/Android SDK, then on physical supported Android devices: long-media extraction and memory, playback/scrub, RTL rendering, cancellation/background lifecycle, export and regression across English/Hindi/Arabic/other languages.
7. Verify model origin/license and all bundled audio/font asset licenses for distribution.

## Final status

**INCOMPLETE — not accuracy-certified for Pakistani Urdu.** One concrete streaming resampling defect has been corrected and regression coverage added. Existing architecture has manual Urdu selection and RTL rendering support. The most important recognized quality issue remains auto Urdu/Hindi language confusion with the small bundled model, plus unmeasured lexical accuracy. No synthetic benchmark, generated script or unverified transcript has been used as evidence of WER/CER or successful Urdu ASR.

### Relevant source and evidence

- `docs/auto-captions-audit.md` — earlier architecture/root-cause and implementation history.
- `docs/urdu-asr-audit-2026-11-16.md` — test corpus/scoring acceptance policy and blockers.
- `docs/urdu1-recording-asr-check-2026-11-16.md` — actual audio host inference, settings, checksum and unedited outputs (no verified reference).
- `app/src/test/resources/captions/SOURCES.md` — repository fixture provenance.
