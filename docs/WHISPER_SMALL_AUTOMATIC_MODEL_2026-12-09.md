# Auto-Captions: Whisper Small only — 2026-12-09

## Behavior

Auto-Captions and the AI Suite caption card automatically start or resume setup when opened. No model weights ship in the APK. The only registered speech recognizer is the downloaded multilingual **Whisper Small Q5_1**; there is no alternative speech recognition fallback or model choice. The Generate buttons require READY, and other programmatic generation paths wait for the same setup result. The app-private installed file is checked before a network request; it is not downloaded again when its size, SHA-256 and GGML Small/multilingual header match.

- Pinned artifact: `https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin`
- Size 190,085,487 bytes (~181 MiB); SHA-256 `ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb`.
- The original Whisper weights and whisper.cpp are MIT-licensed; check upstream licenses when distributing mirrors. The hash and size were cross-checked against the upstream LFS pointer; the model was not downloaded in this environment.

The app streams to a private `.part` file with byte/speed reporting, validates response ranges for resume, checks free storage and connectivity, verifies the full file, and renames within the same directory. Corrupt data is not installed. The process-scoped manager coalesces concurrent starts, preserves partial data after interruption, and checks it on a later opening. Metered connections are allowed and disclosed. Cancel/retry controls exist; disconnecting blocked reads or native initialization may take time. The download is **not** a foreground service: Android may suspend/kill it in the background; reopening can resume it. Storage in `noBackupFilesDir` is private and requires no extra storage permission.

After verification the actual file is loaded by whisper.cpp, checked as multilingual, and run on a silent buffer. READY requires the inference result to parse, not just a nonzero pointer. This smoke test is not language-accuracy validation. Recognition cache entries are keyed by provider identity, including model revision. Ordinary transcription and the separate native translate-to-English option remain distinct; other target-language translation can use a separately configured online service.

## Modified files in this work

- `app/build.gradle.kts`, `app/src/main/assets/captions/models/ggml-tiny-q5_1.bin` (deleted): remove bundled-model build tasks, release gate and weights.
- `app/src/main/AndroidManifest.xml`: network-state permission; remove speech-recognition-service visibility query.
- `app/src/main/cpp/whisper_jni.cpp`, `app/src/main/java/com/example/captions/recognition/providers/WhisperNativeBridge.kt`: remove asset loader; retain JNI file loader, native synchronization and GGML checks.
- `app/src/main/java/com/example/captions/recognition/providers/OfflineWhisperSpeechEngine.kt`: Small-only file engine, verified initialization and real inference smoke test; remove asset model code. `AndroidOnDeviceSpeechEngine.kt` and `GeminiSpeechEngine.kt` are removed from this caption-recognition subsystem.
- `app/src/main/java/com/example/captions/model/WhisperModelDownload.kt`, `WhisperSmallModelManager.kt`: download, recovery, integrity, state, initialization, cancellation and retry.
- `app/src/main/java/com/example/captions/android/CaptionsGraph.kt`: singleton manager and Small-only provider registry; waiting gate for generation.
- `app/src/main/java/com/example/ui/components/text/AutoCaptionsPanel.kt`, `app/src/main/java/com/example/ui/screens/AISuiteScreen.kt`: automatic setup, actual download progress and retry/cancel in both entry points, Small-only generation gating.
- `app/src/main/java/com/example/ui/StudioViewModel.kt`, `app/src/main/java/com/example/ai/AIToolsService.kt`, `app/src/main/java/com/example/engine/ai/AiAutoCaptionEngine.kt`: wait for setup in both generation paths, report actual provider and preserve cancellation.
- `app/src/main/java/com/example/captions/cache/CaptionCaches.kt`, `captions/engine/AutoCaptionEngine.kt`, `captions/recognition/SpeechRecognition.kt`, `app/src/main/java/com/example/engine/captions/TimelineCaptionPlanner.kt`: earlier audit fixes for provider cache isolation, translation capability, timeline selection and cue bounds.
- Tests: `app/src/test/java/com/example/captions/model/WhisperModelDownloadTest.kt`, `OfflineAutoCaptionsLogicTest.kt`, `AutoCaptionsTenPointVerificationTest.kt`, `LocalWhisperAccuracyBenchmarkTest.kt`; Android tests `AutoCaptionsApkModelInstrumentedTest.kt`, `AutoCaptionAudioPipelineInstrumentedTest.kt`, `CaptionAccuracyBenchmarkInstrumentedTest.kt`, `WhisperSmallInferenceInstrumentedTest.kt`. Device tests require a verified installed or separately provisioned Small model and do not silently pass inference without one.
- `.github/workflows/postpatch-verify.yml`: provision the pinned, checksum-verified Small model only for the device benchmark.
- `toolchain/verify/caption_model/*`, `run_whisper_download_tests.sh`, `run_logic_tests.sh`, `test_whisper_small_only.py`: host test harnesses/stubs, Small-only configuration regressions and updated native model path.
- `docs/AUTO_CAPTIONS_AUDIT_2026-12-09.md`: historical audit, with this report superseding its model/fallback descriptions.

## Results and limitations

- Focused host tests: **13 passed** (8 local HTTP downloader tests, 5 manager tests with fake Android/native components). Cover installed, initial, interruption/resume, invalid range, corruption, storage, offline, duplicate start, restart, cancellation and initialization failure. They do not validate Android networking or real inference.
- Small-only source-configuration checks: **3 passed**. Urdu scoring utility tests: **4 passed**; these test scoring, not speech recognition.
- Production recognition Kotlin sources compiled using Kotlin 2.2.10 with shape-only JSON/serialization stubs. This is not an Android build or device execution.
- `toolchain/verify/run_logic_tests.sh` could not compile its existing host source set because timeline types including `TextClip` and `Clip3DAnimation` are missing; no tests ran in that harness.
- Workflow shell verifier could not run because PyYAML is absent.
- Android Gradle build and unit tests could not start: the Gradle wrapper download from `services.gradle.org` failed with `SSLHandshakeException` under sandbox network restrictions. No Android SDK/device was available. Host JNI syntax check could not run because the provisioned JDK contains no JNI headers.
- No real upstream model download, Android installation, native Small initialization, or Urdu/English/mixed-language inference was run here. The instrumented language smoke test uses synthetic audio; its concatenated mixed fixture is not natural code-switching and is not a WER/CER benchmark. Do not infer transcript accuracy, translation quality or perfect language support from these checks.
- Verify CDN redirects/Range, mobile/offline/process death, low storage/RAM, cancellation and actual inference on representative physical devices. Small is more resource-intensive and the existing inference watchdog needs device profiling. A process killed by the OS cannot report a handled error. Review generated captions; previous timeline/cache limitations remain.
