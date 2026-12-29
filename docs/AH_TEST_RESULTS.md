# AH TEST RESULTS — 16-Agent Full Codebase Audit (2026-12-29)

Environment: Linux sandbox, 4 GB RAM, JDK 21 (Adoptium), Android SDK 36.1 / NDK 28.2.13676358,
Robolectric 4.16.1. No physical device or emulator is available in this sandbox — instrumented
tests and visual verification are delegated to CI (documented below).

## 1. Compilation

| Build | Result |
|---|---|
| `:app:compileDebugKotlin` | SUCCESS (after fixing 3 compile errors introduced mid-implementation: missing `Mutex.withLock` import, duplicate companion object) |
| `:app:compileReleaseKotlin` + `:app:assembleRelease` | SUCCESS — signed release APK built with the CI keystore; see §4 |
| `lintDebug` | Delegated to CI (run #65 gate); no new lint failures expected — no new API usage beyond `androidx.exifinterface` |

## 2. Full JVM regression suite (12-chunk runner, all 322 test classes)

**Result: 2,737 tests — 0 failures — 11 skipped** (baseline before this mission: 2,689 / 0 / 11;
+48 tests from this mission's new regression suites).

| Chunk | Tests | Failed | Skipped |
|---|---|---|---|
| 1 | 207 | 0 | 0 |
| 2 | 184 | 0 | 0 |
| 3 | 181 | 0 | 0 |
| 4 | 197 | 0 | 10 |
| 5 | 291 | 0 | 0 |
| 6 | 232 | 0 | 0 |
| 7 | 195 | 0 | 0 |
| 8 | 273 | 0 | 0 |
| 9 | 216 | 6 → 0 | 1 |
| 10 | 317 | 0 | 0 |
| 11 | 267 | 0 | 0 |
| 12 | 177 | 0 | 0 |
| **Total** | **2,737** | **0** | **11** |

- The 6 chunk-9 failures were ONE contract test
  (`ExportForegroundServiceTestContract › platform type rejection with no viable type stops
  cleanly and rethrows honestly`, run on the Api34/35/36 configs) pinning the OLD rethrow-on-FGS-
  promotion-failure behaviour that bug AH-30 intentionally replaced. The contract was updated to
  assert the new honest-degradation contract (clean `stopSelf` + visible `Log.e` via ShadowLog +
  no process-killing throw) and the six FGS suites re-ran green
  (`BUILD SUCCESSFUL` on the focused re-run).
- The 11 skips are the documented baseline (`ah.tests.requireNative=false` → caption native tests
  `Assume`-skip without `libwhisper` in the JVM sandbox).

### New regression tests added by this mission (all green)

| Suite | Tests | Pins |
|---|---|---|
| `TimelineAuditFixRegressionTest` | 8 | multi-select duplicate/paste keep every copy + packing invariant + exact undo; overlay paste routing; single-duplicate ripple; shiftTracks moves shapes; left-trim re-pack; keyframe-drag undo; template-history isolation |
| `TextEntranceScaleRegressionTest` | 7 | empty-text animation families (6 presets) render empty without throwing; reveal still reveals; fade/slide keep `clip.scale`; zoom composes as multiplier; no-entrance identity |
| `VideoEffectRendererExclusivityTest` | 5 | shader-backed colour/motion types excluded on the GPU path exactly once; canvas-only types kept on both paths |
| `ExportForegroundServiceTest` (updated contract) | 1 | FGS total-promotion failure: clean stop + visible error log + no throw |

### Targeted pre-run cluster (fast feedback before the full suite)

253 tests / 3 test-variant failures (the two defects in the new code itself: multi-duplicate
insert position + my test's wrong zoom arithmetic — both fixed and re-verified). All existing
suites around the changed areas stayed green: `TimelineMultiSelectTest`,
`TimelineMultiTrackIntegrationTest`, `TimelineTrackRulesTest`, `EffectsPipelineVerificationTest`,
`VideoEffectsTest`, `EffectsEngineTest`, `PreviewCoveragePolicyTest`, `PreviewLayerPlannerTest`,
`VideoEffectDraftMergeTest`, `EffectTargetScopingTest`, `RetouchServePolicyTest`,
`SkinUniformClampTest`, `RetouchMeshSanitizerTest`, `TimelineAudioMixerTest`,
`EffectChainStreamParityTest` (40 presets bit-identical), `AudioMixPlan/MathTest`,
`AudioEffects*LogicTest`, `TextAnimatePresetsTest`, `TextSelectionBoundsRegressionTest`,
`TextGlyphParityTest`, `PreviewDecodeRetryPolicyTest`, `PlayerPresentationRecoveryPolicyTest`.

## 3. Instrumented / device tests (honest status)

NOT RUN in this sandbox (no emulator/device). CI is the device verdict:
- `main.yml` push gate: shader gate (glslangValidator), `lintDebug`, all-variant `test`,
  `assembleDebug` + `bundleRelease` + `assembleRelease` + `verify_release_apk.py` (real apksigner
  verify + sha256) — every push.
- `device-export-verify` (workflow_dispatch): the 46-class instrumented suite on an API 36
  SwiftShader emulator (export validator ×20, chroma export, FGS real-foreground, GPU pixel-diff,
  caption benchmark, tracked effects).
- `postpatch-verify` (PRs): emulator + `connectedDebugAndroidTest`.
- Recommendation (Agent 16): promote a fast device smoke subset onto push.

## 4. Release artifact

- `:app:assembleRelease` SUCCESS (signed, CI keystore fallback path, R8 minify enabled).
- `toolchain/verify/verify_release_apk.py` (build-tools/36.0.0): signature + sha256 verification
  run locally — see the final section of `AH_FINAL_RELEASE_READINESS.md` for the artifact hash
  recorded at delivery time.
- Static verifier scripts re-run locally and passing: `render_contract`, `texture_units`,
  `gl_sampler_contract`, `black_frame_recovery`, `shader_parity`, `effect_shaders`
  (no GLSL sources changed in this mission; the Kotlin-side shader-type mapping is pinned by
  `VideoEffectRendererExclusivityTest`).

## 5. What was NOT verified (honest list)

- On-device visual verification (photo EXIF upright rendering, face-warp decay feel, AR filter
  recovery, effect strength re-tuning on real GPU) — code-path reviewed only; CI device suite is
  the gate.
- Emulator export runs (VP9 naming, audio-only policy, FBO memory at 4K) — documented as
  recommendations/limitations.
- `lintDebug` result for this exact diff — runs on push in CI.


---

## Crash investigation re-run (2026-12-29, post-audit follow-up)

- Targeted: MediaCodecGuardTest (7), FaceMeshDetectorRecoveryTest (8), ExportSessionGuardTest (5),
  ExportSingleSessionRegressionTest (3), plus affected engine/export/retouch classes — 88 tests, 0 failures.
- Full JVM regression (12-chunk runner, 315 executed classes): **2,741 tests, 0 failures, 11 skipped**
  (same 11 pre-existing environment-gated skips as the 2,737 baseline; +18 new regression tests).
- Release: `assembleRelease` BUILD SUCCESSFUL; `verify_release_apk.py` Verifies (v2 scheme);
  app-release.apk 84,927,501 bytes, SHA-256 `850ab1353407440c0ef8fbeb0ccfbb32b85da6a846e695e0f0b4cfe2fd279531`.
- Not verified on device (no emulator in sandbox): live codec failure injection and ML Kit
  registry failure on real hardware — the decision logic, lifecycle guards and session contract
  are unit-tested; CI device suite remains the gate. (Report: `docs/AH_CRASH_INVESTIGATION.md`.)
