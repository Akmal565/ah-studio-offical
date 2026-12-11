# Whisper Small setup failure: investigation and fix

## Evidence and diagnosis

The provided screenshot shows **Setup failed** but the detailed red error is clipped below the bottom of the scrollable panel. Its exact text, and therefore the cause on that individual phone, cannot be determined from the image. No device logs or live device were available.

A concrete, independent model-verification bug was found: the app required raw GGML `ftype == 2009`, taken from the previous model. The native loader actually separates the quantization version (`ftype / 1000`) from the type (`ftype % 1000`). Public upstream runtime output for `ggml-small-q5_1.bin` shows Q5_1 type 9 and quantization version 1 ([upstream issue](https://github.com/ggml-org/whisper.cpp/issues/3654)); that encodes as 1009 and was rejected despite an otherwise valid download. The exact bytes served to the affected phone were not observed. This rejection could produce the checksum-or-format error and delete the fully downloaded partial file. The fix accepts versions 1 and 2 with Q5_1 type 9 **only after** the unchanged pinned size and SHA-256 plus multilingual Small layer checks. Native load and actual inference must still succeed before READY. The pinned SHA-256 remains `ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb`.

## Changes

- `captions/recognition/providers/WhisperNativeBridge.kt`, `captions/model/WhisperSmallModelManager.kt`: correct version-aware header validation. Existing complete valid model/partial files remain reusable; a partial already deleted by the older version must be downloaded again.
- `captions/model/WhisperModelDownload.kt`: bounded retry/backoff for IO errors, interrupted transfers and HTTP 408/429/5xx; preserve or resume partial bytes, restart a malformed server range safely, and allow longer slow-network reads. Non-transient HTTP errors and storage errors are surfaced without repeated blind downloads. Cancellation during backoff stops retrying. Checksum and atomic installation remain mandatory.
- `captions/model/WhisperSmallModelManager.kt`: do not reject a usable mobile/VPN connection solely because Android's separate VALIDATED probe failed; let the HTTPS request establish actual connectivity. Show automatic-retry state and preserve duplicate-start/cancel behavior.
- `ui/components/text/AutoCaptionsPanel.kt`: place Retry/Cancel beside status and the detailed failure before the informational paragraph; show saved partial size. The card is shared with AI Suite.
- `app/src/test/java/com/example/captions/model/WhisperModelDownloadTest.kt`, `WhisperSmallModelValidationTest.kt`, `toolchain/verify/caption_model/*`, `toolchain/verify/run_whisper_download_tests.sh`: local-server retries, interruption, resume, redirect, storage, cancellation, and real Kotlin validator tests with synthetic headers (not real model weights).
- `app/src/androidTest/java/com/example/captions/WhisperSmallInferenceInstrumentedTest.kt`: when a checksum-verified model is explicitly provisioned in app external test storage, install that test fixture privately and run the production manager/native inference; this is not a test of the production downloader. It continues to skip if neither an installed model nor fixture exists.

## Verification performed

- Host harness: **20 passed** (14 real loopback HTTP transfer tests and 6 manager tests with Android/native stubs); production header validator: **3 passed** using synthetic bytes. No native inference was performed by these tests.
- Small-only source checks: **3 passed**. `git diff --check` passed.
- Android Gradle build/unit/instrumentation attempt: blocked before compilation by an SSL handshake downloading Gradle from `services.gradle.org`. No Android SDK/device or actual pinned model bytes were available here. The test fixture and smartphone install/inference paths remain unverified on device.
- Full production download, redirects on the real CDN, RAM/OS-kill behavior, and Urdu, English and natural mixed-language accuracy still need device validation. Downloads are process-scoped, not an Android foreground service; the OS can stop them in the background, and opening the panel resumes retained data. A handled out-of-memory error can be reported but an OS process kill cannot.

## On-phone verification after installing a build with this fix

Connect to stable Wi-Fi or mobile data, leave at least ~250 MiB free plus working RAM, and open Auto Captions. Allow Small to download, verify and initialize. The progress reflects real bytes; the user does not need a download button. If setup fails, the error and Retry action are now nearer the top of the card; provide the complete visible message and whether the failure happened during download, verification, or initialization. Test transcription only after the UI shows **Small Ready**. If the old app already deleted a complete model during the faulty verification, a fresh download is required.
