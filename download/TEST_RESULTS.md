# TEST RESULTS

**Rule honoured:** every result below is the literal outcome of an executed Gradle test task in this
sandbox. Nothing is invented; what could not run is marked NOT RUN with the reason.

## 1. Environment

- Sandbox: 4 GB RAM, no physical device, no emulator run possible.
- Toolchain: Temurin JDK 21 (javac 21.0.13.1), Android SDK (platform 36.1, build-tools 36.0.0),
  NDK 28.2.13676358, CMake 3.22.1, Gradle 9.3.1 (wrapper), Robolectric 4.16.1 with android-all
  jars seeded locally (API 28/33/34/36) via `scripts/seed_robolectric_jars.sh` (Maven Central is
  rate-limited from this sandbox; Huawei mirror used).

## 2. Build verification (executed)

| Command | Result |
|---|---|
| `./gradlew :app:compileDebugKotlin` (after every fix batch — 9 batches) | **BUILD SUCCESSFUL** (final state re-verified) |
| `./gradlew :app:assembleDebug` (full APK incl. CMake native build, 3 ABIs) | **BUILD SUCCESSFUL** — `app-debug.apk`, 148,892,376 bytes |
| `bash toolchain/verify/run_logic_tests.sh` | NOT RUN — requires `kotlinc` binary, not present in sandbox |
| `./gradlew :app:lintDebug` | NOT RUN — full lint needs a longer build than the sandbox RAM allows together with the test suite; lint's release-vital checks are re-enabled in build config (XC-17) but must be run in CI |
| `./gradlew :app:assembleRelease` | NOT RUN in sandbox — by design since XC-12, release packaging **fails fast** without a signing keystore; no keystore exists here (this is the intended honest behaviour, previously it silently debug-signed) |
| `./gradlew :app:connectedDebugAndroidTest` | NOT RUN — requires a device/emulator; CI workflow `device-export-verify.yml` is the designated device verdict |

## 3. Unit tests — executed (`:app:testDebugUnitTest`)

The suite is 357 test files / 2,648+ test methods. The sandbox JVM (4 GB) OOMs when the ENTIRE suite
runs in a single Gradle test JVM ("Daemon … running out of JVM heap space" — reproduced twice), so the
suite was executed in three chunks covering 100 % of the test classes. This is an environment
limitation of the sandbox, not a project problem; on CI the suite runs in one task.

| Chunk | Tests completed | Failures | Verdict |
|---|---|---|---|
| `com.ahstudio.*` | 337 | 3 → 0 after fix | **GREEN** (rerun after fix) |
| `com.example.engine.*` | 1,736 | 3 → 0 after fix | **GREEN** (rerun after fix) |
| `com.example.{ui,ai,captions,data,export,domain}.*` + root classes | 575 | 12 → 0 after fixes | **GREEN** (rerun after fixes) |
| Full suite as a single invocation | — | — | NOT RUN (sandbox OOM; environment limitation, documented) |

### Failures found by the suite → root causes → resolutions

The suite earned its keep: it caught **one real production regression** and three stale tests.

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
5. **`DatabaseMigrationTest.classMethod` (infrastructure)** — Robolectric needed the API 28
   android-all jar, unavailable behind the sandbox's blocked Maven Central. Resolved by seeding
   `9-robolectric-4913185-2-i7` through the mirror script. Test passes; no code or test change.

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
