# Whisper Small: slow inference and apparent skip

## Diagnosis (not yet confirmed on the reporting phone)

- For one panel entry point, extraction maps to 0–25%, then transcription to 25–90%. At 25%, the model can be doing the full-context auto-language encoder pass before transcription reports a segment. The AI Suite entry uses a different mapping. A 71% display is likewise an aggregate, not necessarily model download progress.
- Each speech slice used to have a fixed wall-clock deadline of 90 seconds plus 12 seconds per second of audio. A 17.5-second slice therefore has a five-minute deadline. There is no evidence this reliably distinguishes a hang from a slow but functioning phone. JNI throws directly on abort, bypassing the intended friendly watchdog message. This is a plausible explanation, not a proven device diagnosis.
- Each Small inference, including the separate auto-language probe and the setup smoke test, runs a full encoder context. Beam decoding and fallbacks also cost time. The previous VAD policy could run many encoder passes for separated phrases. Native progress is sparse during an encoder/decoder pass; time elapsed is not proof of percentage completed.
- The floating card disappeared immediately on error, leaving details in the originating panel or AI status. No deliberate inference-slice skip was found in the inspected pipeline. Android process death/low memory may look similar, and cannot be caught after the process is killed.

## Changes

- Removed the slice-length wall-clock watchdog. Slow inference now continues unless explicitly cancelled or native inference fails. This means a genuine native hang has no automatic deadline; users must cancel. A native failure fails the run rather than returning a partial transcript.
- Report actual language-detection and numbered-section stages through both entry points, while retaining real engine progress only. The card notes work can take minutes and leaves errors visible until explicitly closed.
- Pack VAD islands separated by up to three seconds of **padded** silence within the existing bounded slice, keeping original samples and longer gaps excluded. This can reduce full encoder invocations, but its speed and recognition/word-boundary impact have not been benchmarked. The separate language probe, model size, full context, beam width, and decoder quality settings remain unchanged. Old recognition cache policy is invalidated because inputs to inference changed.
- Added an abortable local extension to the bundled whisper.cpp language detector, used both by the JNI probe and whisper_full auto-detection. Failure of the probe is no longer silently replaced with English. Mel computation is not interruptible; native cancellation still depends on ggml callback responsiveness. The explicit panel Cancel invokes both coroutine and native cancellation. Lifecycle/process death and arbitrary coroutine cancellation do not guarantee immediate native interruption.
- Small remains the only model; no fake progress, dummy inference, or new translation capability is introduced.

## Files changed for this issue

- `app/src/main/java/com/example/captions/recognition/providers/OfflineWhisperSpeechEngine.kt`: watchdog removal, failure handling, real stages.
- `app/src/main/java/com/example/captions/recognition/providers/VadSpeechChunker.kt`: bounded packing of nearby islands.
- `app/src/main/java/com/example/captions/recognition/SpeechRecognition.kt`, `app/src/main/java/com/example/captions/engine/AutoCaptionEngine.kt`: pass stage alongside actual progress.
- `app/src/main/java/com/example/ai/AIToolsService.kt`, `app/src/main/java/com/example/ui/StudioViewModel.kt`: display stage in both caption entry points and retain failures.
- `app/src/main/java/com/example/ui/components/captions/AutoCaptionsFloatingProgress.kt`, `app/src/main/java/com/example/ui/screens/EditorScreen.kt`, `app/src/main/java/com/example/ui/components/text/AutoCaptionsPanel.kt`: stage/failure UI and dismissal, comment update.
- `app/src/main/java/com/example/captions/cache/CaptionCaches.kt`: recognition-policy cache invalidation.
- `app/src/main/cpp/whisper/whisper.cpp`, `app/src/main/cpp/whisper/whisper.h`, `app/src/main/cpp/whisper_jni.cpp`: abort-aware language detection and explicit probe errors.
- `app/src/test/java/com/example/captions/OfflineAutoCaptionsLogicTest.kt`: added island-packing coverage test.
- `app/src/androidTest/java/com/example/captions/WhisperSmallInferenceInstrumentedTest.kt`: added real-model automatic-language stage/inference checks (not run here).
- `toolchain/verify/run_caption_inference_tests.sh` and `toolchain/verify/caption_inference/`: host tests against the production chunker and production Kotlin provider with a **fake** native bridge and shape-only serialization/JSON/timeline stubs.
- This report.

## Verification and limits

- `toolchain/verify/run_caption_inference_tests.sh`: passed. Checks packed islands, preserved VAD regions, long-silence gaps, continuous-span coverage and limits; fake-native provider tests cover actual progress/stage routing, failure in a later slice, language-probe failure, and explicit coroutine-plus-native cancellation. These do not measure inference or verify JNI behavior.
- `g++ -std=c++17 -fsyntax-only` passed for both modified native C++ files using OpenJDK 17 JNI headers. This does not link or execute on Android.
- Existing setup host tests: 14 downloader, 6 stubbed manager, 3 real-validator/synthetic-header tests passed; 3 Small-only source configuration checks passed. `git diff --check` passed.
- `./gradlew :app:compileDebugKotlin :app:compileDebugAndroidTestKotlin` could not start: the wrapper download from services.gradle.org failed with `SSLHandshakeException`. No Android compilation, device tests, model download, real JNI cancellation, full end-to-end transcript, elapsed-time or word-error-rate benchmark was run. Compose failure UI and Android memory/OS-kill behavior remain unverified.
- Validate on the affected phone with a real checksum-verified Small model: record model initialization duration, selected language, section/stage, logcat around any stop, total runtime, cancellation latency, and compare output/word boundaries with baseline recordings including Urdu, mixed speech, pauses and long clips. Report the exact error if it still fails. Selecting the known spoken language avoids the separate auto-detection pass but does not eliminate full transcription work.
