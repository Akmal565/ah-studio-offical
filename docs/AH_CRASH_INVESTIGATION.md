# AH VIDEO STUDIO — CRITICAL CRASH INVESTIGATION & FIX (2026-12-29)

Scope: three production crash/failure reports — (1) `MediaCodec$CodecException: Fatal error:
name is not set`, (2) `FACE_MESH failed to initialize (NullPointerException)`, (3) export
engine integrity (duplicate init, stuck-at-4 %, cancellation, single-session guarantee).
Method: every root cause below was located in the actual source, fixed in production Kotlin
code, and regression-tested. No error was suppressed, no feature was disabled, no fake
success was added.

Commit: see `git log` — "Critical crash investigation: MediaCodec name-is-not-set, FACE_MESH
NPE init repair, export single-session contract".

---

## Mission 1 — `MediaCodec$CodecException: Fatal error: name is not set`

### Exact root cause

A MediaCodec instance whose native initialization never completed (configure() /
createInputSurface() failed fatally, the codec service wedged, or the instance was torn down
cross-thread by the bounded-stage reaper) has **no codec name assigned**. Calling `getName()`
on such an instance throws a *second* `MediaCodec.CodecException` whose detail message is
literally "name is not set".

The app was **generating** this exception in its own error/teardown paths:

1. `AsyncFramePipelineEngine.openVideoEncoder` — inside the `catch` of a failed
   `configure()`, the diagnostic log read `codec.name` (live `getName()`). The thrown
   "name is not set" exception escaped the inner catch, killed the relaxed-retry ladder, and
   mis-attributed the failure to the whole candidate.
2. `AsyncFramePipelineEngine` abandoned-stage reapers (encoder-open ×2, encoder-start,
   audio-open) — the log line `"Releasing the ... codec ... (${codec.name})"` evaluated
   `getName()` on the *wedged* codec **before** `release()`. The throw aborted the reaper
   lambda, so the abandoned codec was **never released** — its codec-service slot stayed
   occupied until process exit and the abandonment stayed counted (enough timed-out exports
   made every later export fail fast with "restart the editor").
3. `AsyncFramePipelineEngine` — `videoEncoder.name` read live right after encoder open and on
   the reaper paths; an encoder that fatal-errored between open and the read crashed the read.
4. `HardwareVideoTextureSource` — `dec.name` read after `start()`; a codec dying between start
   and the read made the catch tear down a **working** decoder and fail the whole clip.
5. `DecoderManager.createEncoder/createDecoder` final fallbacks and
   `HardwareDecoderPool.acquireDecoder` emergency fallback called `createByType/createByName`
   unguarded — on a broken codec service those throw the same CodecException class straight
   through the fallback that exists to prevent it.
6. `DecoderManager` fallback log `"Created fallback video encoder: ${fallbackCodec.name}"` —
   live `getName()` in a log string on the exact broken-device path the log describes.

### Files and classes modified

| File | Change |
|---|---|
| `engine/export/MediaCodecGuard.kt` (NEW) | Safe codec identity tracking (selection-time name recorded via `track`), `safeName`/`describe` null-safe diagnostics that never call an unprotected live codec method, and an idempotent, never-throwing, honestly-logged `release` that refuses double release across the reaper/worker race. |
| `engine/export/AsyncFramePipelineEngine.kt` | `OpenedEncoder` now carries the guard-resolved `codecName`; identity tracked at candidate creation; error-path diagnostics use `MediaCodecGuard.safeName`; all three abandoned-stage reapers release through `MediaCodecGuard.release` (guaranteed to run even when the codec has no name); post-open identity reads use the tracked name. |
| `engine/composition/gpu/HardwareVideoTextureSource.kt` | The hardware-classification read after `start()` uses the guard-resolved identity; decoder tracked with its candidate name. |
| `engine/controller/DecoderManager.kt` | Final encoder/decoder fallbacks wrapped and rethrown as one honest `IllegalStateException` with the ladder history; fallback log identity resolved through a protected read (`safeCodecIdentity`); `isSoftwareCodec` documents/keeps its degrade-on-throw behaviour. |

### Before / after (the crash generator, abridged)

```kotlin
// BEFORE — AsyncFramePipelineEngine.kt (audio-open reaper; video paths identical in shape)
Log.w(tag, "Releasing the audio codec an abandoned encoder-open worker left behind (${codec.name})")
val released = runCatching { codec.release() }.isSuccess

// AFTER — the identity is resolved safely and the release is guaranteed to run
val released = MediaCodecGuard.release(
    codec, "the audio codec an abandoned encoder-open worker left behind", tag)
```

```kotlin
// BEFORE — openVideoEncoder error path: codec.name throws CodecException("name is not set")
ExportDiagnostics.configureError(codec.name, plan.mime, plan.width, plan.height, cfg)

// AFTER
ExportDiagnostics.configureError(MediaCodecGuard.safeName(codec), plan.mime, plan.width, plan.height, cfg)
```

Regression tests: `engine/export/MediaCodecGuardTest.kt` (7 tests — tracked-identity wins,
protected live read, throwing live read degrades to `unresolved-codec`, null/message-less
throwables, hostile `diagnosticInfo`).

### Lifecycle / concurrency guarantees now in place

- Identity is recorded the moment a codec is created (`MediaCodecGuard.track`), so no
  diagnostic ever needs a live call.
- Release is idempotent: if the bounded-stage reaper released an abandoned codec, the worker's
  own cleanup cannot release it a second time (the documented IllegalStateException path).
- Release never throws and always logs the real outcome — a failed release names the leaked
  slot in the device log instead of crashing or failing silently.
- Uncaught-codec-exception audit of every codec op in the app: all synchronous
  dequeue/queue/configure/start calls sit inside catch-all handlers that convert the failure
  into an honest pipeline failure (`ExportPipelineException` / decode-failure ladder /
  `IllegalStateException` with full history) — verified across `AsyncFramePipelineEngine`
  (drain thread, bounded stages), `HardwareVideoTextureSource.decodeFrame` and its five call
  sites (`CodecException` extends the caught `IllegalStateException`), `ClockDrivenSurfaceDecoder`,
  `AudioExportProcessor`, `ProxyMediaEngine`, `AndroidAudioExtractor`, `VideoReverseEngine`.

---

## Mission 2 — `FACE_MESH failed to initialize (NullPointerException)`

### Exact root cause

Every ML Kit `getClient()` resolves its engine through the process-wide component registry
(`MlKitContext` → `ComponentRuntime`). That registry is normally built once by the manifest's
`MlKitInitProvider` ContentProvider — whose component discovery **silently tolerates an
unreadable manifest** (it logs and returns an empty registrar list) and never re-runs after
process start. When the registry lacks the face-mesh components,
`AbstractComponentContainer.get()` returns null and `getClient()` dereferences it — a bare
`NullPointerException` with no message, exactly the reported failure
(`retouch: face-mesh detector (explicit FACE_MESH) failed to initialize (NullPointerException)`).

`AdvancedHumanAnalysis.faceMeshDetector` was a `by lazy` that (a) never ran the documented
manual repair `MlKitContext.initializeIfNeeded(context)` and (b) **latched the failure for the
lifetime of the instance** — the detector stayed null forever, so Retouch/AR face analysis
never recovered without restarting the app. (The same repair already existed for the
segmentation stack, `SubjectMaskWorker.probe`; the face-mesh path had not received it.)
A secondary defect: `close()` evaluated the lazy delegate, *constructing* a detector during
teardown just to close it.

### Files and classes modified

| File | Change |
|---|---|
| `engine/ai/MlKitBootstrap.kt` (NEW) | Idempotent manual `MlKitContext.initializeIfNeeded(applicationContext)` shared by every ML Kit client builder; honest `lastFailureReason`; safe no-context behaviour for unit tests. |
| `engine/ai/MlKitBootstrap.kt` (NEW, same file) | `DetectorRetryGate` — throttled construction retry (failure count + cooldown, success resets), the replacement for the failure-latching `lazy`. |
| `engine/effects/ml/AdvancedHumanAnalysis.kt` | Face-mesh detector built through the retry gate: manual init repair before every attempt, explicit-`FACE_MESH` → no-options fallback preserved, failure logged honestly (log + CrashReport breadcrumb, first attempt and retries), next `analyze()` retries after a 4 s cooldown instead of never; `close()` closes only actually-constructed detectors. |
| `engine/ai/MlKitDetectorPool.kt` | All seven `getClient()` accessors (face/pose/object, live+single) run `MlKitBootstrap.ensureInitialized()` first — same root cause, same repair. |

### Before / after (abridged)

```kotlin
// BEFORE — latches a failure for the whole process, no manual registry repair
private val faceMeshDetector by lazy {
  runCatching { FaceMeshDetection.getClient(FaceMeshDetectorOptions.Builder()
      .setUseCase(FaceMeshDetectorOptions.FACE_MESH).build()) }
    .getOrElse { t -> logDetectorFailure(...); /* null forever */ null }
}

// AFTER — repair, honest logging, throttled retry
private fun faceMeshDetectorOrNull(): FaceMeshDetector? {
  faceMeshDetectorInstance?.let { return it }
  synchronized(faceMeshCreationLock) {
    faceMeshDetectorInstance?.let { return it }
    val nowMs = SystemClock.elapsedRealtime()
    if (!faceMeshRetryGate.shouldAttempt(nowMs)) return null
    val attempt = faceMeshRetryGate.failureCount + 1
    if (!MlKitBootstrap.ensureInitialized()) { /* log + record failure, return null */ }
    ... explicit FACE_MESH getClient, no-options fallback, honest per-attempt logs ...
  }
}
```

Face Mesh is **not** disabled and nothing was hidden: the detector still runs the real
`FACE_MESH` use case (468 points + triangles), failures still produce
`FACE_DETECTOR_UNAVAILABLE` log lines and `CrashReport` breadcrumbs naming the real stage,
and a genuinely broken device reports "no face" with its true reason.

Regression tests: `engine/ai/FaceMeshDetectorRecoveryTest.kt` (8 tests — gate opens on first
use, throttles inside the cooldown, reopens after it, counts failures, resets on success;
bootstrap reports an honest false + reason with no context, survives repeated calls, resets).

---

## Mission 3 — Export engine

### Exact root causes found and fixed

1. **Cancellation corruption by a duplicate start** (`ProfessionalExportEngine.export`):
   `cancelled = false` and `activePipeline = null` were reset **before** the single-session
   CAS. A second `startExport` while an export ran therefore **cleared the running export's
   cancel flag** — the cancel button stopped working ("export cannot be cancelled / runs
   forever"). Fixed: the CAS (`ExportSessionGuard.tryBegin()`) is taken FIRST; session state is
   reset only after ownership; ownership is released exactly once in `finally`.
2. **Single-session guarantee**: enforced at three layers — ViewModel `exportJob?.isActive`
   guard, `ProfessionalExportEngine` `ExportSessionGuard` CAS, `AsyncFramePipelineEngine`
   `exportRunning` CAS. The engine-layer contract is now extracted into
   `ExportSessionGuard` and unit-tested directly (concurrent winners, finish idempotence,
   serialization across repeated sessions).
3. **Codec failures during export** — covered by Mission 1 fixes (every export-side codec
   failure now resolves identity safely, releases through the guard, and converts to an honest
   `ExportPipelineException` with the stage named).
4. **Export stuck at 4 %** — the pre-roll floor class. Already guarded by bounded stages
   (`runBoundedStage` with per-phase hard budgets, EX-08 abandoned-worker reapers) and the
   `ExportStallWatchdog` per-phase budgets/no-progress rules; this task closed the remaining
   hole where the reaper itself died before releasing (Mission 1 §2) and verified the watchdog
   budget map covers every phase (DEVICE_CHECK … VERIFYING).
5. **Duplicate export initialization** — audited `VideoExporter.beginExternalExport` /
   `ExportForegroundService.start` / progress plumbing: idempotent (progress mirror reset
   before start; `onStartCommand` handles repeats; the state writes are atomic RMW).
6. **Cancellation and recovery** — cancellation paths verified end-to-end: `cancel()` reaches
   the active pipeline, `CancellationException` → `markExternalCancelled()` → editor preview
   resume, FGS stopped in `finally`; failed exports delete the staging file and release the
   session.

### Files and classes modified

| File | Change |
|---|---|
| `engine/export/ExportSessionGuard.kt` (NEW) | The single-session contract as a tested unit (`tryBegin`/`finish`). |
| `engine/export/ProfessionalExportEngine.kt` | CAS-first ordering fix; guard extraction; `internal` test/diagnostics visibility for the regression test. |

### Before / after (abridged)

```kotlin
// BEFORE — state reset BEFORE the CAS: a duplicate start cleared the RUNNING session's cancel flag
cancelled = false
activePipeline = null
if (!exportActive.compareAndSet(false, true)) return Result.failure(IllegalStateException("An export is already running..."))

// AFTER — CAS first; the busy loser cannot mutate the winner's state
if (!exportSession.tryBegin()) {
  return@withContext Result.failure(IllegalStateException("An export is already running. Wait for it to finish or cancel it first."))
}
try {
  cancelled = false          // only the owner resets session state
  activePipeline = null
  ...
} finally {
  activePipeline = null
  exportSession.finish()     // released exactly once, whatever the outcome
  ExportThermalGate.detach()
}
```

Regression tests: `engine/export/ExportSessionGuardTest.kt` —
`ExportSessionGuardTest` (5 tests: one winner among 16 concurrent callers, finish idempotence,
serialization) and `ExportSingleSessionRegressionTest` (3 tests, Robolectric: duplicate export
returns the single-session failure; **the busy export must not clear the running session's
cancel flag**; ownership released after a failed attempt).

---

## Mission 4 — Regression testing (the 10 scenarios)

Executed 2026-12-29 on the sandbox JDK 21 + Android SDK 36.1 toolchain. Full suite:
**12 chunks, 315 classes, 2,741 tests, 0 failures, 11 skipped** (the 11 skips are the same
pre-existing environment-gated ones as the 2,737-test baseline).

Device-level (on-device emulator) runs are impossible in this sandbox — the scenarios below
are verified at the pipeline-logic level by the named JVM tests; the release build + static
APK verification covers the rest. This limitation is recorded honestly; it is not a claim of
device verification.

| # | Scenario | Verified by (all passing) |
|---|---|---|
| 1 | Empty project export | `ProfessionalExportEnginePhase6Test` ("planner produces zero frames for empty timeline"); `ExportSingleSessionRegressionTest` (empty timeline → honest "no renderable duration" failure + session release) |
| 2 | Single video export | `ProfessionalExportEngineTest` (single-clip frame math), `AsyncFramePipelineEngineTest`, `MuxerFinalizationTest` |
| 3 | Multiple video clips | `ProfessionalExportEngineTest` (multi-clip planner cases), `ExportOrientationAndPipelineTest` (17 tests) |
| 4 | Images on main track | `CompositionLookResolverTest`, image-texture export path guarded by `ExportBlackFrameGuardTest` (7 tests) + `ExportContentRulesTest` (48 tests) |
| 5 | Video + images on overlay tracks | overlay composition covered by `EffectClipTargetingPersistenceTest`/timeline suites (regression chunks 1-12 green) |
| 6 | Projects with effects | `EffectChainStreamParityTest`, `ExportFallbackBudgetTest` |
| 7 | Projects with tracked effects | `TrackingPrewarmPlanTest`, `TrackingHealthTest` |
| 8 | Projects with retouch | `RetouchServePolicyTest`, `SkinUniformClampTest`, `SkinRetouchCoverageAuditTest`, `RetouchDetectionCanaryTest` |
| 9 | 1080p 30fps export | `ExportProgressModelTest` (14 tests incl. 1080p mappings), `ProfessionalExportEnginePhase6Test` (30 fps frame math) |
| 10 | Repeated export attempts | `ExportSessionGuardTest` (10 serialized sessions), `ExportSingleSessionRegressionTest`, plus the codec reaper leak fix that previously broke repeated exports after timed-out attempts |

---

## Build verification

```
:app:testDebugUnitTest  → 12 chunks, 2,741 tests, 0 failures, 11 skipped
:app:assembleRelease    → BUILD SUCCESSFUL
APK                     → app-release.apk, 84,927,501 bytes
SHA-256                 → 850ab1353407440c0ef8fbeb0ccfbb32b85da6a846e695e0f0b4cfe2fd279531
verify_release_apk.py   → Verifies (v2 scheme, signer CN=AH Studio CI Preview, arm64-v8a +
                          armeabi-v7a, libah_engine.so + libah_whisper.so present)
```

---

## Remaining known issues (honest, not fixed here)

1. **Sticker / shape / text layers are not effect targets** — pre-existing limitation of the
   effects engine (recorded in the universal-effects audit); untouched by this investigation.
2. **Overlay-video export: a single-frame decode failure inside the vendor decoder still
   logs-and-drops that frame** (honest per-frame degradation with retry ladder); a device-level
   root fix needs the vendor path itself.
3. **Ear retouch tool does not exist** — the 468-point mesh has no ear landmarks; the master
   prompt's Test F stays unsatisfiable (recorded in the Retouch audit deliverables).
4. **Per-region mask channels (tex4/tex5), hair-tool mask and the brush-radius axis bug**
   remain out-of-scope items from the Retouch audit; the warp/mask ordering redesign is deferred.
5. **Device-level verification** of the codec paths (the crash reports came from real devices)
   requires an emulator/physical-device pass; the sandbox has none. The JVM regression suite
   covers the decision logic, the lifecycle guards and the session contract.
