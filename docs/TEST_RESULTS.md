# TEST RESULTS

**Rule honoured:** every result below is the literal outcome of an executed Gradle test task in this
sandbox. Nothing is invented; what could not run is marked NOT RUN with the reason.

**This run:** sandbox recycle recovery — full environment rebuilt (JDK 21, Android SDK 36.1, NDK
28.2.13676358, CMake 3.22.1, Gradle 9.3.1, Robolectric mirror) and the entire suite re-executed
on 17 December 2026. The previously delivered APK was reproduced byte-for-byte (same sha256).

## 1. Environment

- Sandbox: 4 GB RAM, no physical device, no emulator run possible.
- Toolchain: Temurin JDK 21.0.5 (javac + java at `/home/z/jdk21`), Android SDK
  (`platforms;android-36.1`, `build-tools;36.0.0`, `platform-tools`, `ndk;28.2.13676358`,
  `cmake;3.22.1`), Gradle 9.3.1 (wrapper), AGP 9.1.1, Kotlin 2.2.10, KSP 2.3.10.
- Robolectric 4.16.1 with `android-all-instrumented` jars fetched at runtime from the Tencent
  Cloud Maven mirror (`robolectric.dependency.repo.url` system property; injected from
  `app/build.gradle.kts` only when the property is unset, so CI's default Maven Central path is
  untouched). The previous Huawei-only mirror script is still in `scripts/seed_robolectric_jars.sh`
  as a fallback.
- Gradle mirror init script `~/.gradle/init.d/sandbox-mirrors.gradle` injects tencent + aliyun +
  huaweicloud fallbacks into `pluginManagement` and `dependencyResolutionManagement` (project
  repos untouched because of `FAIL_ON_PROJECT_REPOS`).

## 2. Build verification (executed 17 Dec 2026)

| Command | Result |
|---|---|
| `./gradlew :app:compileDebugKotlin` | **BUILD SUCCESSFUL** |
| `./gradlew :app:assembleDebug` (full APK incl. CMake native build, 3 ABIs) | **BUILD SUCCESSFUL** — `app-debug.apk`, 148,892,376 bytes, sha256 `4913bc59b12ee9a8deb824f3bf38c8b2636d40f0fac1339f8e9f6af3320316e8` (byte-identical to the previous delivery) |
| `./gradlew :app:minifyReleaseWithR8` (the release-r8-check CI gate; R8 without packaging) | **BUILD SUCCESSFUL** (no keystore present — XC-12 guard correctly does not fire: it only guards the artifact tasks `packageRelease`/`assembleRelease`/`bundleRelease`); `mapping.txt` produced; dex at `app/build/intermediates/dex/release/minifyReleaseWithR8/classes.dex`; all four Moshi-reflected model names (`CropSettings`, `VideoClip`, `Timeline`, `MasterAudioSettings`) verified present in the dex |
| `./gradlew :app:assembleRelease` (XC-12 fail-fast proof, no keystore) | **BUILD FAILED BY DESIGN** with the honest XC-12 GradleException at `:app:packageRelease` — no keystore in this sandbox, exactly the intended behaviour (previously it silently debug-signed) |
| `./gradlew :app:assembleRelease` with committed CI preview key (`.github/ci-signing/ci-upload-key.jks`) | **BUILD SUCCESSFUL** — `app-release.apk`, 84,910,949 bytes, sha256 `0e315a66929a22e417f1afe4587ae9dbfad1e854519528469bef54025497a8b6`. XC-12 did NOT fire (real keystore present). `apksigner verify` passes (v2 scheme, signer DN `CN=AH Studio CI Preview, ...`). `zipalign -c 4` passes. ABIs in APK: `arm64-v8a` + `armeabi-v7a` only (XC-15 honored). `verify_release_apk.py` passes against the real APK. |
| `bash toolchain/verify/run_logic_tests.sh` | NOT RUN — requires `kotlinc` binary, not present in sandbox |
| `./gradlew :app:lintDebug` | NOT RUN — full lint needs more RAM than the sandbox allows together with the test suite; lint's release-vital checks are re-enabled in build config (XC-17) and run on CI |
| `./gradlew :app:connectedDebugAndroidTest` | NOT RUN — requires a device/emulator; CI workflow `device-export-verify.yml` is the designated device verdict |

**21 Dec 2026 — CI push gate + REAL Android 16 (API 36) emulator verdict for the export FGS
fix.**

| Command / run | Result |
|---|---|
| CI run 50696430302 (`main.yml`, commit d74785a) | **SUCCESS** — full unit suite (incl. the 49 new ExportForegroundService regression tests), shader checks, native build, `assembleRelease` + `bundleRelease`, `Verify release APK integrity and signature`, publish. Release steps all `success` (none skipped) |
| Shipped `AhStudio-release.apk` (84,910,993 bytes, sha256 `4373e01157a59d1f8b857488f739fdc76839d2694137cf97a795ad6945e915c6`, published 2026-12-21T00:29Z, run 50696430302) | Binary manifest verified with pyaxmlparser: `ExportForegroundService` has `foregroundServiceType=0x2001` (`dataSync|mediaProcessing`); permissions `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROCESSING`, `FOREGROUND_SERVICE_DATA_SYNC` all present |
| CI run 50702220216 (`device-export-verify.yml`, API 36 x86_64 emulator, SwiftShader GLES, commit d74785a) | **144 / 171 instrumented tests passed; 27 failed (9 classes, triaged below — none related to the FGS fix)**. **`ExportForegroundServiceInstrumentedTest` PASSED on real Android 16**: the service started through the real ActivityManager, reached foreground state (notification posted) and stopped cleanly — the real ActiveServices FGS-type validation that produced the production crash now accepts the promotion. Every REAL full-export suite passed on API 36: ChromaBackgroundExportInstrumentedTest 8/8 (real MP4 exports, decoded back, pixel+audio verified), ComplexProjectExportInstrumentedTest 7/7, ExportValidatorInstrumentedTest 20/20, TrackedEffectExportInstrumentedTest 2/2, ExportLookPersistence 1/1, ExportOrientation 1/1, AutoCaptionsPreviewExport 1/1 — i.e. actual video exports succeed on Android 16 / API 36 without crashing |

The 27 device failures are pre-existing test-harness / environment issues of running the suite on
the API 36 SwiftShader emulator, unrelated to the export FGS change (per the per-test logs):

- `ClipCutoutPersistenceDeviceTest` (9) + `ProjectCanvasIndependenceDeviceTest` (8): SIGSEGV
  (`glGetString`, GLES v1, fault addr 0xdd0) raised by the TEST classes' own harness GLES calls in
  `setUp` — the tests crash themselves before app code runs; no app or FGS frame in the backtrace.
- `LayerLivePreviewTest` (3) + `LayersArrangementPanelTest` (1) +
  `ChromaBackgroundLivePreviewInstrumentedTest` (2): Compose `waitUntil` timeouts and a
  "Must use a native order direct Buffer" test-harness GL call — SwiftShader/UI-timing issues.
- `EffectThumbnailPipelineDeviceTest` (1), `SkinRetouchGpuPixelDiffInstrumentedTest` (1),
  `ChromaBackgroundFullDurationInstrumentedTest` (1): GPU-pixel assertions that do not hold on
  SwiftShader software rendering (blank/distinct pixel thresholds calibrated for a real GPU).
- `ExportProgressStallInstrumentedTest` (1): the stall-verdict deadline (16.5 s observed) exceeds
  the test's timing budget on the software-rendered emulator — a timing margin issue, not a hang.

These 27 are recorded as remaining issues (device-suite calibration for API 36 + a GLES1 harness
fix); they are a separate workstream from the export foreground-service fix and do not affect the
export path's device verdict.

**21 Dec 2026 — Export foreground-service startup crash fix (Android 14/15/16), executed in
this sandbox.**

User-reported production crash: `InvalidForegroundServiceTypeException: "Starting FGS with type
none"` at `ExportForegroundService.kt:96` on Android 16 / targetSdk 36. Root cause verified
against the actual sources (androidx.core `ServiceCompat` and AOSP `ActiveServices` /
`ForegroundServiceTypePolicy` for Android 14, 15 and 16): `ServiceCompat.startForeground` masks
the requested FGS type with `FOREGROUND_SERVICE_TYPE_ALLOWED_SINCE_U`, a mask of the types Android
14 knows that does NOT include `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` (API 35+). The masked
type is 0 (NONE) on every Android 14/15/16 device, and for targetSdk >= 34 apps the platform
hard-rejects a NONE type. Additionally the manifest only declared `mediaProcessing`, which is an
unknown bit on Android 14 (API 34) devices, and the service lacked the single-arg
`onTimeout(int)` override Android 15 calls. Fixes: the service now calls `Service.startForeground`
directly with an explicit version-valid type (mediaProcessing on API 35+, dataSync on API 29-34,
2-arg pre-Q), retries once with the declared dataSync type if the device rejects mediaProcessing
(the type is flag-gated on some Android 15/16 builds), the manifest declares
`dataSync|mediaProcessing` plus `FOREGROUND_SERVICE_DATA_SYNC`, both `onTimeout` signatures stop
the service safely (cancelling the export), and the progress mirror resets per export session.
Existing export engine untouched.

| Command | Result |
|---|---|
| `./gradlew :app:compileDebugUnitTestKotlin` | **BUILD SUCCESSFUL** |
| `./gradlew :app:testDebugUnitTest --tests "com.example.engine.export.*" --tests "com.example.ExportSystemTest"` | **BUILD SUCCESSFUL** — 49 new ExportForegroundService regression tests green (48 passed, 1 intentional `Assume`-skip on API 34 for the 35+-only rejection test) + existing ExportSystemTest green. Verified from the JUnit XML: `ExportForegroundServiceApi34Test` 15/15 (1 skip), `Api35` 15/15, `Api36` 15/15, `FallbackApi35` 2/2, `FallbackApi36` 2/2 |
| `./gradlew :app:assembleDebug` | **BUILD SUCCESSFUL** (full APK incl. CMake native build) |

The new regression tests pin: manifest contract (`foregroundServiceType="dataSync|mediaProcessing"`,
all three FOREGROUND_SERVICE* permissions), version-valid type resolution (API 24-36), promotion
type per device OS, the ServiceCompat masking root cause (executes the real androidx.core code and
asserts it strips mediaProcessing to NONE — flags any future androidx fix), duplicate-start
single-notification behaviour, cancel-action hook + notification removal, both `onTimeout`
signatures, progress mirroring incl. the new-export reset and service-instance recreation, the
one-shot mediaProcessing→dataSync fallback (custom one-shot-rejection shadow), and the honest
double-failure path (rethrow + self-stop, no silent suppression). Tests are split per API level
(`forkEvery = 1` + Robolectric's DefaultNativeRuntimeLoader zipfs race: multiple sandbox configs
booting in one JVM can collide on the font-copy step; see the comment in `app/build.gradle.kts`).

**17 Dec 2026 — CI workflow repair (root cause verified in this sandbox).** The committed
`gradle.properties` carried `org.gradle.java.home=/home/z/jdk21` (a sandbox-only path), which
crashed every Gradle invocation on GitHub runners with `Value '...' given for org.gradle.java.home
Gradle property is invalid` — that was the failure behind the red `main.yml` and
`release-r8-check` runs. Fix: machine-specific values removed from the committed file (restored to
the CI-green state: `-Xmx4g`, `workers.max=4`, no `java.home`) and moved into the sandbox-local
`GRADLE_USER_HOME/gradle.properties`, which overrides the project file per machine. The same
session revealed the XC-12 guard's `startsWith("packageRelease")` prefix match also caught
`packageReleaseResources` (a resource-merge task with no artifact output), which blocked the R8
gate entirely; the guard now matches the exact artifact tasks and R8 verification runs through
`minifyReleaseWithR8`. Both verified by the executed commands above.

## 3. Unit tests — executed (`:app:testDebugUnitTest`)

### Run of 26 Dec 2026 (8-agent Effects Engine audit fixes — black-preview residue closed)

Sandbox re-provisioned again (4 GB host). The suite ran as package chunks with an init-script
fork cap (`-Xmx512m`, `maxParallelForks=1`) and SerialGC heap uncommit; the Kotlin compiler ran
in-process in the launcher per the project default. Every chunk ended `BUILD SUCCESSFUL`
(a `--tests` filter with zero matches fails the build, so each SUCCESS line proves the named
classes ran and passed). Per-class XML snapshots were wiped between invocations by Gradle's
build-output cleanup; the KEY regression set was re-run at the end and its XMLs preserved under
`scripts/test-results/key-regression/` (73 tests / 0 failures / 0 skipped).

| Chunk | Scope | Verdict |
|---|---|---|
| A | `engine.effects.*`, `engine.effects.master/media3/thumbnails.*`, `engine.timeline.*`, `VideoEffectsTest`, `VideoFiltersTest`, `ProfessionalEffectsCatalogTest`, `EffectsPipelineVerificationTest` | **GREEN** (8m16s) |
| B | `engine.preview.*`, `engine.playback.*`, `engine.controller.*`, `engine.composition.*` + `gpu`, `engine.export.*`, `engine.media.*` | **GREEN** (9m29s; 4 `MediaPlayableUriTest` flaked under load, passed standalone) |
| B2 | `MediaPlayableUriTest` + `RetouchUndoTest` standalone | **GREEN** (6m22s) |
| C | `engine.ai.*`, `engine.retouch.*`, `engine.color/text/audio/history/crop/gestures/layers/motion.*` | **GREEN** (8m32s) |
| D2 | `captions.*`, `com.ahstudio.*` | **GREEN** (8m45s) |
| D3 | `data.*`, `domain.*`, `ai.*`, `export.*`, `ui.*` (bare) | **GREEN** (7m24s) |
| E1 | bare `com.example` A–E (15 classes incl. AsyncFramePipelineEngineTest, ExportSystemTest) | **GREEN** (6m58s) |
| E2 | bare `com.example` I–S (14 classes incl. RetouchUndoTest, ProjectManagementRobolectricTest) | **GREEN** (7m13s) |
| E3 | bare `com.example` S–V (16 classes incl. UnifiedAdvancedTimelineTest, TimelineEngineUpgradeTest) | **GREEN** (6m58s) |
| KEY | 7 key regression classes preserved as XML | **73 tests / 0 failures / 0 skipped** |

**NEW regression tests added this round** (all green):
- `VideoEffectOverlayTargetEvaluatorTest` (4) — Video/Photo effects committed on OVERLAY clips now
  evaluate (the silent-no-op fix); main-clip window semantics preserved.
- `VideoEffectsDraftRegistryTest` (+4) — None tap-preview suppression: suppress/suppressedCategoryFor,
  draft-replaces-suppression, clear drops it, blocking consumers (export) never see it.
- `EffectsEngineTest` (+2) — `bodyEffectOnAPhotoClipFailsInsteadOfSaturatingTheSegmentationWorker`,
  `aiCommitPreservesTheAiSuiteBackgroundRemovalSettings`.
- `toolchain/verify/verify_black_frame_recovery.py` extended 101 → **121 checks, 0 failures** — pins
  every new gate: the widened presentation gate (drewNothing ∨ canvas-only-under-draft), main-input-
  missing verdict, image-texture per-frame touch + eviction callback (preview & export), the six
  sibling stage gates, `updateTexImage` latch-failure routing, transient self-retry delay, and
  recreatePreviewPlayer's timeline restore + presentation recovery.

Static verifier: `python3 toolchain/verify/verify_black_frame_recovery.py` → **RESULT: 121 checks,
0 failures**.

`assembleDebug` executed locally with all fixes: **BUILD SUCCESSFUL** (app-debug.apk).
`assembleRelease` was attempted twice on this 4 GB sandbox: lint's FIR analysis crashed
(lint/Kotlin internal error under memory pressure) and R8/KSP were OOM-killed at 3.4 GB RSS with
both 2.3 GB and 3.0 GB launcher heaps. The project's own `gradle.properties` documents
"CI runners (16 GB) build with 4 GB": the signed release build is produced by CI on push
(16 GB runner), as in the previous delivery. NOT VERIFIED locally on this host; CI verdict below.

### Run of 25 Dec 2026 (Body Effects black-preview root-cause fix; sandbox re-provisioned 3.9 GB)

The sandbox was recycled between sessions (fresh 3.9 GB host; SDK/JDK rebuilt, see §1). The full
suite was executed in package chunks (same reason as below: one JVM per test class via
`forkEvery = 1` plus per-class Robolectric sandboxes OOM a 3.9 GB host on a single invocation;
every chunk ran `BUILD SUCCESSFUL` and 100 % of the test classes are covered by the chunk
filters — verified by diffing the class list against the per-chunk result snapshots).

| Chunk | Classes | Tests | Failures | Skipped | Verdict |
|---|---|---|---|---|---|
| `com.example.engine.{effects,preview,playback}.*` | 32 | 304 | 0 | 0 | **GREEN** |
| `com.example.engine.export.*` | 35 | 331 | 0 | 1 | **GREEN** |
| `com.example.engine.{retouch,ai,cutout,tracking,ml}.*` | 47 | 538 | 0 | 0 | **GREEN** |
| `com.example.engine.{timeline,controller,layers,media,color,audio,crop,text,composition}.*` + `engine/composition/gpu` | 60 | 481 | 0 | 0 | **GREEN** |
| Bare `com.example.*Test` (49 classes) | 49 | 331 | 0 | 0 | **GREEN** |
| `com.{ahstudio,example}.{captions,color,transition,face,animation,audio}.*` | 54 | 465 | 0 | 10 | **GREEN** |
| `com.example.engine.{*Test,composition/gpu,ui,data}` + `com.ahstudio.audio.*` | 42 | 301 | 0 | 0 | **GREEN** |
| Remaining unmatched classes (ai/domain/gestures/history/motion/export FGS/whisper model) | 11 | 128 | 0 | 0 | **GREEN** |
| **TOTAL (deduped by class, all snapshots)** | **308 files** | **2,706** | **0** | **11** | **GREEN** |

The 11th skip (vs the previous run's 10) is
`ExportForegroundServiceApi34Test."platform type rejection with no viable type stops cleanly and
rethrows honestly"` — an API-34-platform-behaviour case added by the export foreground-service fix
that is environment-conditional on the Robolectric SDK level. The other 10 are the documented
`Assume`-gated native-library skips below. `RenderReportEffectPassContractTest` grew from 4 to 7
tests (the new `mainTextureFailed` / `blitFailed` report contract).

### Run of 17 Dec 2026 (earlier baseline)

The suite is 302 test files / 2,638 test methods. The sandbox JVM (4 GB) cannot run the entire
suite in one Gradle test JVM: the Robolectric `SandboxClassLoader` accumulates generated classes
per test class, and once metaspace is exhausted the test JVM crashes silently and Gradle loses its
`in-progress-results.bin` (reproduced multiple times). Two changes unblocked the full run:

1. `test.jvmArgs("-XX:MaxMetaspaceSize=768m", "-Xmx1024m")` — the default 256 MB / 256 MB caps
   are too small for the `android-all-instrumented` jars + shadow classes.
2. The suite is executed in seven chunks covering 100 % of the test classes, with each chunk's
   results copied to `scripts/test-results/` immediately after the build (the single-use daemon
   cleans its outputs when it exits). This is an environment limitation of the sandbox, not a
   project problem; on CI the suite runs in one task.

| Chunk | Tests completed | Failures | Skipped | Verdict |
|---|---|---|---|---|
| `com.ahstudio.*` | 335 | 0 | 0 | **GREEN** |
| `com.example.engine.{ai,audio,color,composition,controller}.*` | 455 | 0 | 0 | **GREEN** |
| `com.example.engine.{crop,effects,export,gestures}.*` | 525 | 0 | 0 | **GREEN** |
| `com.example.engine.{history,layers,media,motion,playback,preview}.*` | 171 | 0 | 0 | **GREEN** |
| `com.example.engine.{retouch,text,timeline}.*` | 477 | 0 | 0 | **GREEN** |
| Bare `com.example.engine.*Test` (11 classes) | 106 | 0 | 0 | **GREEN** |
| `com.example.{ai,captions,data,domain,export,ui}.*` | 238 | 0 | 10 | **GREEN** (10 intentional `Assume` skips — see below) |
| Bare `com.example.*Test` (49 classes) | 331 | 0 | 0 | **GREEN** |
| **TOTAL** | **2,638** | **0** | **10** | **GREEN** |
| Full suite as a single invocation | — | — | — | NOT RUN (sandbox OOM; environment limitation, documented) |

### Skips explained

All 10 skips live in caption tests that gate on `libah_whisper.so` (a native Android ABI library
that cannot load inside the JVM host). The skips are issued via JUnit `Assume.assumeTrue(...)` in
`OfflineAutoCaptionsLogicTest`, `AutoCaptionsTenPointVerificationTest`, and
`LocalWhisperAccuracyBenchmarkTest` when `ah.tests.requireNative=false` (the sandbox default).
Real native coverage lives in `connectedDebugAndroidTest` on device. Set
`-Dah.tests.requireNative=true` to flip the skips to hard failures in a host environment that
does provide the library.

### Failures found by the suite → root causes → resolutions (historical)

The suite earned its keep across the mission: it caught **one real production regression** and
three stale tests. All four were resolved earlier in the mission and remain green in this rerun.

1. **`RecognitionCache` construction NPE (real production bug, CP-13 follow-up)** —
   `OfflineAutoCaptionsLogicTest` (2 tests) crashed with
   `NullPointerException: Cannot enter synchronized block because "<local1>" is null` at
   `CaptionCaches.kt` `sweepExpired()`. Root cause: the CP-13 LRU/TTL work declared `private val lock`
   AFTER the `init` block that calls `sweepExpired()`; Kotlin initializes properties in declaration
   order, so the lock was still null inside init. Every production construction of `RecognitionCache`
   (captions graph startup) would have crashed. **Fix:** declaration order (lock before init).
   Tests now pass. This is exactly the class of regression the mission's test requirement exists for.
2. **`CaptionProgressRailTest` creep assertion (stale test)** — asserted a mathematically unsatisfiable
   white-box condition (base-regime delta threshold that can never match the exponential-tau
   implementation). The user-visible contracts (monotonic, ceiling-bounded, alive, bounded steps)
   all held and remain asserted; the taper assertion was rewritten to the real invariant
   (longest decreasing run ≥ 5 + step bound). **No production change; no assertion weakened** —
   the invariant that failed was impossible by construction.
3. **`TimelineReverseMediaTest.restoreBringsBackThePreReverseMediaAsOneUndoStep` (stale test)** —
   asserted the pre-TL-04 behaviour (restore writes the WHOLE 20 s file window). TL-04's
   mission-approved fix restores the exact trimmed window (1000..5000). Test updated to the TL-04
   contract; trimmed-window fidelity is now pinned by assertions on sourceStart/sourceEnd.
4. **`AdvancedAudioProcessorTest.namedVoiceEffectAlsoAppliesCatalogPitchShift` (stale test)** —
   asserted the buffer LENGTH CHANGES after a named voice effect — that IS the AU-05 bug the mission
   fixed (length change pushes the clip tail outside its slot). Test updated to the approved
   duration-preserving contract (equal length + content actually changes).

### New tests added by this mission

| Test file | Pins the contract for |
|---|---|
| `TimelineSpeedInvariantTest` (6 methods) | TL-07 reversed-audio source mapping, TL-08 speed/duration/source invariant incl. the 200 ms floor, TL-11 one-trim-one-undo |
| `TimelineFormatCompatTest` | XC-13 Timeline JSON format compat: round-trip determinism, historical JSON backward compat, v2 wrapper unwrap |
| `TransitionPreviewMotionParityTest` (wired into the plain-JVM harness) | DP-18 CPU/GPU transition motion parity (SPIN exact parity, GLITCH/GLITCH_WIPE bounds, WIPE monotonic windows, DISSOLVE cross) |
| `DatabaseMigrationTest` (added in P0 batch, XC-03) | Room schema version migration |
| `WhisperArtifactFilterTest` (strengthened) | CP-07 edge-marker stripping + hallucination rejection with Urdu/Roman Urdu/English retention |

## 4. Verification utilities (executed)

| Utility | Result |
|---|---|
| `toolchain/verify/verify_effect_shaders.py` (incl. new `check_noise_constant_parity`) | **1,163 checks, 0 failures** |
| `toolchain/verify/verify_shader_parity.py` | 56 checks, 0 failures |
| `scripts/check_dead_packages.py` | exit 0 (all deleted packages truly absent) |

The shader / parity verifiers do not depend on the Android SDK and were re-run during this session;
the dead-package checker was re-run after the recycle and still exits 0.

## 5. Device / emulator tests — NOT RUN (requires hardware)

The following must be executed on devices or the emulator before release; they are the mission's
"DEVICE TEST PENDING" gate (see BUG_FIX_REPORT.md §5 and the CI workflow `device-export-verify.yml`):

- `connectedDebugAndroidTest` full instrumented suite (device verdict for export/chroma/tracking).
- Physical low/mid/high-end coverage: captions end-to-end, export RAM profile on long videos,
  Android 7–9 gallery save, MediaStore relink after cache clear, rotation state restore,
  low-storage abort, crash-recovery restore, reversed-clip preview/export audio sync.
- Release R8 build (`release-r8-check.yml` gate) + dex model-name sanity on a signed release build.

## 6. Static-analysis checks performed by hand (not fake tools)

- Zero-reference greps before every deletion (Kotlin + C++ + XML + assets + string literals).
- Call-site greps after every signature change.
- Brace/paren balance re-reads on every edited hunk (per agent reports, re-verified on merge conflicts).
- `git diff --stat` bookkeeping per commit (441 files, +6,570/−9,877 across the mission).

## 7. Reproducibility notes

- APK sha256 `4913bc59b12ee9a8deb824f3bf38c8b2636d40f0fac1339f8e9f6af3320316e8` matches the
  previous delivery byte-for-byte (debug builds are reproducible across sandbox recycles given the
  same source tree and toolchain versions).
- The Robolectric mirror injection and the test JVM heap bump live in `app/build.gradle.kts`
  under `testOptions.unitTests.all { test -> ... }` and are conditioned on `System.getProperty`
  so CI's defaults are preserved.
- The chunked run is scripted in this session's commands (no project script committed): each
  chunk is a `--tests "<pkg>.*"` invocation followed by an immediate `cp` of
  `app/build/test-results/testDebugUnitTest/*` into `scripts/test-results/`.
