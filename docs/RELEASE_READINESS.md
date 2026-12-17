# RELEASE READINESS

**Verdict: NOT release-ready yet — one hard gate (signed release build cannot be produced honestly)
plus device verification remain.** The codebase itself is in the best shape it has been in: 118 of
120 audit findings are dispositioned with root-cause fixes, the full unit suite is green
(2,638 tests / 0 failures / 10 intentional skips across 8 chunks; rerun 17 Dec 2026 after a sandbox
recycle reproduced the byte-identical APK), and the debug APK builds natively.

---

## 1. What is done (ready)

| Area | State |
|---|---|
| Data safety | Project-switch undo corruption, shape-clip editing, selection truth, Room migration — fixed, tests green |
| Auto captions | ViewModel-owned pipeline, monotonic honest progress (100 % only after captions applied), junk-word filter strengthened, bounded translation, LRU cache (incl. a construction-crash regression the test suite caught and we fixed), thread heuristic |
| Export engine | Bounded verification, chunked audio RAM safety, failure-kind retry, priming compensation, texture-bind cache, leak reaper, foreground-service background export, non-purgeable library backing + relink |
| Timeline | Reverse restore fidelity (exact trimmed window), ripple policies, one-undo-per-action, undo memory halved, visible-window culling, invariant-tested speed changes |
| Audio DSP | RBJ formulas corrected, fade-in artefacts removed at clip starts, duration-preserving voice FX, recorder robustness, WAV parser hardening |
| Fake features | All 12 FK findings resolved: real wiring where possible, honest removal/rewording where a backend does not exist. Nothing is simulated |
| Duplicates | 292 dead files deleted after zero-reference proof; shared primitives (slider, preset card, time formatting, GLSL noise lib, palette) with per-site visuals preserved |
| Security | CAMERA permission removed, backup rules exclude secrets, release no longer silently debug-signs, release ABIs arm-only, FileProvider paths documented |
| Tests | 2,638 unit tests green (chunked across 8 sub-suite invocations); 10 intentional native-gated skips; 5 new test files pin the fixed contracts; shader parity 1,163 checks green |

## 2. Hard gates before release (must be closed)

1. **Signed release build.** No release keystore exists in this environment. Since XC-12 the
   release packaging (`packageRelease`/`assembleRelease`/`bundleRelease`) **fails fast** instead of
   silently producing a debug-signed APK — verified on 17 Dec 2026 (`assembleRelease` → honest
   GradleException at `:app:packageRelease`). The owner provides the keystore via repo secrets
   (`RELEASE_KEYSTORE_BASE64`, `STORE_PASSWORD`, `KEY_PASSWORD`); `main.yml` decodes and uses them
   automatically when present, and until then it skips the signed-release steps with a loud notice
   and still publishes the installable debug APK to the rolling release.
   The **R8 gate itself no longer needs signing**: `release-r8-check.yml` runs
   `:app:minifyReleaseWithR8` (same shrinking, no packaging) and verifies the Moshi-reflected
   model names in the dex — verified green in the sandbox on 17 Dec 2026.
2. **Device verification.** All 113 FIXED findings carry the status `FIXED - DEVICE TEST PENDING`.
   The minimum device pass is listed in BUG_FIX_REPORT.md §5 and must include the existing
   `connectedDebugAndroidTest` gate (workflow `device-export-verify.yml`).
3. **Full-suite single run on CI.** The sandbox executed the suite in 8 chunks (Robolectric
   metaspace + JVM heap exhaustion in a single run on 4 GB RAM); CI runs it as one task — that run
   must be green on `main`. The `app/build.gradle.kts` test JVM args (`-Xmx1024m`,
   `-XX:MaxMetaspaceSize=768m`) and the Robolectric mirror property are conditioned so CI's defaults
   remain in effect. CI green also depends on the committed `gradle.properties` staying
   machine-agnostic (no `org.gradle.java.home`) — enforced by the note in that file.

## 3. Known open items (honest, small, documented)

- **XC-11 residual:** auth tokens are excluded from backup but remain plaintext at rest in Room.
  At-rest encryption is a schema-touching migration — scheduled follow-up, not rushed in this
  stability pass.
- **XC-14 residual:** one incremental extraction shipped (TimelineAudioNav, TimelineEngine
  8,036 → 7,955 LOC). Further increments (StudioViewModel ~6.7k, EditorScreen ~4.1k, ~83 main-only
  `_timeline` write sites to wrap in `withStateLock`, ClipMeshTracker `uriFor` rebind) are scoped in
  BUG_FIX_REPORT.md §5.
- **FileProvider scope:** `cache-path path="."` is still load-bearing (share/open of staged exports);
  export staging moved to `cacheDir/exports/`, and narrowing to `exports/` + `camera/` is a
  one-line follow-up once no legacy share target needs the root.
- **Product decisions awaited (cannot be invented):** cloud sync backend, real YouTube OAuth,
  PRO/creator tier system, VP9/WebM alpha UI exposure.

## 4. Version / build facts

- versionCode **2**, versionName **1.1.0** (bumped in XC-17).
- Debug APK (x86_64 + arm, all ABIs): 148,892,376 bytes, sha256
  `4913bc59b12ee9a8deb824f3bf38c8b2636d40f0fac1339f8e9f6af3320316e8`,
  builds green with the native engine. Byte-identical APK reproduced across sandbox recycles
  (debug build is reproducible given the same source tree + toolchain).
- The debug APK is also staged at `download/ah-video-studio-debug-1.1.0.apk` for direct install.
- Release ABIs: arm64-v8a + armeabi-v7a only (payload-relevant).
- minSdk 24, targetSdk 36, compileSdk 36.1, NDK 28.2.13676358, Gradle 9.3.1 / AGP 9.1.1.
- 16 KB page-size compatibility and R8 keep rules retained and verified by the CI gates.

## 5. Roll-out recommendation

1. Close the three hard gates above (keystore build, device pass, CI green).
2. Ship as an internal testing track first, with crash reporting enabled — the crash handler now
   surfaces background-thread crashes (XC-08), so the first release build is also the verification
   instrument.
3. Keep the `AUDIT_FINDINGS_TRACKER.md` statuses in sync: a finding moves to
   `FIXED AND VERIFIED` only after its device check passes.
