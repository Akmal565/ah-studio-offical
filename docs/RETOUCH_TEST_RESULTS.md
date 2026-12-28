# RETOUCH TEST RESULTS

**Round:** 20-agent Retouch audit & repair, 28 Dec 2026. Baseline before this round:
2,689 unit tests / 0 failures / 11 skipped. After this round: **2,702 tests / 0 failures /
11 skipped** (316 test classes, 12-chunk run; +13 new tests, re-baselined floors documented).

---

## 1. Commands (exactly as run)

- Toolchain: JDK 21 (`/home/z/jdk21`), Android SDK (`/home/z/android-sdk`, NDK 28.2.13676358,
  CMake 3.22.1) — restored this session by `scripts/setup_toolchain.sh` after the sandbox
  recycle.
- Unit tests (sandbox memory requires chunking): `bash scripts/run_test_chunk.sh <chunk> 12`
  for chunks 1..12, each running
  `./gradlew :app:testDebugUnitTest --init-script scripts/sandbox-mirror-init.gradle --no-daemon
  --no-configuration-cache --no-build-cache --max-workers=1
  -Dorg.gradle.jvmargs="-Xmx1800m -XX:MaxMetaspaceSize=448m ..." --tests <chunk slice>`
  with XML aggregation to `/home/z/ah-build/test-aggregate`.
- Focused retouch cluster:
  `./gradlew :app:testDebugUnitTest --tests "com.example.engine.retouch.*" --tests
  "com.example.engine.retouch.{skin,core,mesh,state,video,render}.*" --tests
  "com.example.engine.effects.ml.*"`.
- Release build: `./gradlew :app:assembleRelease` (see §5).

## 2. Final chunk summaries (full suite, all green)

| Chunk | Tests | Failed | Skipped |
|---|---|---|---|
| 1 | 200 | 0 | 0 |
| 2 | 201 | 0 | 0 |
| 3 | 175 | 0 | 0 |
| 4 | 177 | 0 | 10 |
| 5 | 318 | 0 | 0 |
| 6 | 231 | 0 | 0 |
| 7 | 196 | 0 | 0 |
| 8 | 288 | 0 | 1 |
| 9 | 212 | 0 | 0 |
| 10 | 303 | 0 | 0 |
| 11 | 259 | 0 | 0 |
| 12 | 142 | 0 | 0 |
| **Total** | **2,702** | **0** | **11** |

(11 skips = the 10 pre-existing intentional skips + 1 pre-existing conditional skip; unchanged
from baseline. The 10 intentional skips are documented in `docs/TEST_RESULTS.md` history.)

## 3. New regression tests (the fix evidence)

| Test | Pins | Result |
|---|---|---|
| `RetouchServePolicyTest` (4) | Age-decay curve: fresh ≤80ms = 1.0; monotonic inside the hold; 0.5 at/over the hold edge; age = stalest mesh vs presented frame; negative age = no decay | PASS |
| `SkinUniformClampTest` (4) | uSmooth ≤ 0.92 at master 2 (annihilation impossible); master 1 = exact plan values; strength-like uniforms ≤ 1; uLookAmount still scales | PASS |
| `SkinRetouchReferenceTest.flatFrameToneEvenCannotFloodSolidColor` | Flat face + gallery `tone_even`: peak ≤ 2 levels (near-no-op); heaviest even-tone LOOK (`tone_correction`): peak ≤ 8 (its intended tone recipe, not the flood); chroma ratio bounded (old math reached ×1.45+); corners byte-identical | PASS |
| `SkinRetouchReferenceTest.texturedToneEvenStillCorrectsSmallScaleColourDeviations` | Over-correction guard: the HF-scale blemish chroma is still measurably corrected (changed > 0.10) | PASS |
| `SkinRetouchReferenceTest.everySkinPresetIsVisiblyMeasurableAtDeviceScale` | All 13 non-brush skin presets visible at device scale; tone_even floors re-baselined (mean ≥ 0.50 / changed ≥ 0.03 face-wide + blemish-region correction ≥ 1.0/0.10 — the old 17.8 WAS the flood) | PASS |
| `RetouchMeshSanitizerTest` (updated + new case) | Geometry gate unchanged (label-less boundary-ring fixtures stay valid mask geometry); real-ML gate drops label-degraded meshes (no eye or no mouth labels) | PASS |
| `RetouchDetectionFallbackTest` | Mesh-preferred-over-box contract preserved with the labeled fixture | PASS |

## 4. Failure triage during the fix round (all resolved)

1. `ClipMeshTracker.onSeek` missing `override` — compiler caught; fixed.
2. `flatFrameToneEvenCannotFloodSolidColor` NPE — `tone_correction` is a LOOK id, not a gallery
   tool; the test now drives the look via `buildForFace(state)`.
3. `everySkinPresetIsVisiblyMeasurableAtDeviceScale` tone_even failure — the calibrated 17.8
   mean WAS the chroma doubling (the flood). Re-baselined per the QA-lead's monotonic-floor
   rule; the honest correction is now pinned on the HF-scale blemish chroma.
4. `texturedToneEvenStillCorrectsBlotches` (22px LF blotch) — the blotch chroma lives in the LF
   layer even tone must never touch twice; retargeted to the HF-scale blemish chroma.
5. `RetouchMaskSpaceTest.detectionStatusReportsExactReasons_neverFakesAFace` — the
   feature-label gate initially placed in the geometry sanitizer rejected the boundary-ring
   fixture; MOVED to the real-ML boundary (`ClipMeshTracker.convert` +
   `RetouchMeshSanitizer.usableForRealMlOutput`) — synthetic mask-geometry fixtures unaffected.
6. Maven Central 429 + sandbox recycle: mirror init-script + `scripts/setup_toolchain.sh`.

## 5. Build status

- `:app:assembleRelease` — BUILD SUCCESSFUL (this round), signed with the committed CI preview
  key (v2 scheme, RSA-2048), `verify_release_apk.py` PASS.
- APK: `app-release.apk`, **84,927,377 bytes**, sha256
  `71f7d4d421cb66e69677822b8c4d8abb3ebbadf7a0398b21f765e81bbe831349` (local sandbox build; CI
  publishes `AhStudio-release.apk` to the `ci-builds` release on push).
- Static verifiers: shader-math mirrors updated in lockstep with SKIN_FS (same commit) per the
  lockstep contract; `verify_retouch_export_parity.py` structural checks unchanged-PASS (single
  plan builder / single stage / prewarm intact).

## 6. What these tests do NOT cover (honest scope)

- Device/GPU behavior (instrumented suites: `SkinRetouchGpuPixelDiffInstrumentedTest`,
  `SkinRetouchPixelDiffInstrumentedTest`, `SkinRetouchDeviceScaleInstrumentedTest`,
  `FaceMeshRetouchDeviceTest`) requires an emulator/device — CI's `device-export-verify`
  workflow covers them on push history; no device run happened in this sandbox. The JVM mirrors
  are locked to the shader math line-by-line, which is the strongest sandbox-available proxy.
- Scenario tests A-J from the master prompt that need real moving video (C, D, E, F, I) require
  the device workflows; A/B/G/H/J are covered at JVM level by the flat-frame/textured fixtures,
  preset-switching suites, parity contracts and seek/serve-policy tests respectively.
- Mandatory-scope statements: ear tracking (Test F) cannot be tested because no ear tool or ear
  geometry exists — documented limitation L1.
