# AH Video Studio — Rendering & Export Engine Audit, Export Page Redesign (2026-11-14)

- **Branch:** `arena/15087738-ms-code` (base `fff715305547a98aaacd07529168bbc1b2d58bab` of `main`)
- **Type:** Audit (static, source-read) + targeted fixes + full redesign of the Export *process* page.
- **Build/test status in this environment:** no JDK, Android SDK, emulator, or Gradle dependency
  access exists in this sandbox (outbound network is limited; the project's Maven/Gradle hosts are
  unreachable). Nothing was compiled, run, benchmarked, or exported here. Every "Verified" finding
  below cites code by `file:line` at HEAD *after* this change set. Performance figures that require a
  device are marked **Unverified (device)** and ship with the exact instrumentation to measure them —
  no speed-up is claimed that was not measured.

---

## 1. Architecture map (as built)

```
EditorScreen → StudioViewModel.startExport
  └─ ProfessionalExportEngine.export            (orchestration, verify, progress flow)
       ├─ ProfessionalCodecCapabilities.inspect (device codec scan, capability report)
       ├─ ExportEncoderPlanner.plan             (HW-first encoder pick, 4K degrade ladder)
       ├─ AsyncFramePipelineEngine.export       (THE pipeline)
       │    ├─ AH-AudioMix thread               (TimelineAudioMixer → ShortArray, chunked, cancel-aware)
       │    ├─ Decoders                         (HardwareClipDecoder ×N: MediaCodec→SurfaceTexture OES)
       │    ├─ EGL thread                       (EglCore + WindowSurface → encoder input Surface)
       │    ├─ GpuCompositionRenderer           (Kotlin GL compositor; native C++ NextGen engine when enabled)
       │    ├─ ExportPhase/phaseFraction        (live stage telemetry → progress UI + stall watchdog)
       │    ├─ AttemptWatchdog                  (per-attempt stall detection, named failure verdicts)
       │    └─ MuxerCoordinator                 (track registration, CSD/keyframe rules, monotonic PTS)
       ├─ ExportValidator.validate              (container probe + frame decode + black-frame check)
       └─ VideoExporter (progress StateFlow → ExportScreen)
```

Progress path: `AsyncFramePipelineEngine` (phase + frame counters) → `ProfessionalExportEngine`
(`ProfessionalExportProgress`, monotonic clamp) → `StudioViewModel` → `VideoExporter._exportState`
(`ExportState.Rendering`) → `ExportScreen` (Compose). The UI percentage is therefore engine-derived,
never timer-derived. `ExportProgressModel` keeps the ring ≤ 0.96 until verification passes; `Success`
(1.0) is only emitted after the file is verified, valid
(`ProfessionalExportEngine.kt:532` sets `VERIFYING … 0.96f`, `:558` sets `COMPLETED 1f` only after
`ExportValidator.validate(...)` returns `valid == true`).

---

## 2. Phase 1 — audit findings

### 2.1 Verified structurally sound (code)

| # | Area | Status |
|---|------|--------|
| S-1 | Zero-copy video path: MediaCodec → SurfaceTexture (OES) → GPU compositor → encoder Surface. No CPU readback of decoded frames in the normal path. | Verified (`AsyncFramePipelineEngine.kt` runAttempt; `HardwareVideoTextureSource`) |
| S-2 | Bounded frame queues and backpressure: `FramePacketQueue` is capacity-bounded with timed polls; encoders/decoders feed through bounded stages. | Verified (`FramePacketQueue`, `runBoundedStage`) |
| S-3 | Cancel path: `cancel()` sets `userCancelled` + `currentStop`; all waits are bounded (`HD_WAIT` style loops with deadlines, `phaseBudget`, `AttemptWatchdog`); `CancellationException` propagates to `markExternalCancelled()` and the partial file is deleted. | Verified (control flow in `export()` / `runAttempt()` / `cancel()`) |
| S-4 | No EGL leaks in the normal path: cleanup order is makeCurrent → decoders → renderer → EGL surface/context, each step individually guarded (`cleanup("…") { … }`), `cleanupPending` blocks the next export if teardown timed out, and no attempt may reuse shared decoder state while cleanup is pending. | Verified (`cleanup(...)` block; `cleanLatch`) |
| S-5 | Encoder fallback ladder: HEVC→AVC then ≤1080p30; black-output attempts get a dedicated Kotlin-compositor retry; a terminal (non-retryable) stall verdict wins over a later environmental fallback error. | Verified (`buildAttempts`, `useNativeCompositor`, final-stall-verdict logic) |
| S-6 | Hardware-first encoder selection with capability probing: `encodersFor()` sorts hardware codecs first; `isHardwareAccelerated` on API 29+, name-heuristic below; real encoder name + HW/SW honesty is published to the UI (`activeEncoderName`, `activeEncoderHardware`) — a software fallback is never labelled "GPU". | Verified (`ExportEncoderPlanner.kt:181-196`; `asyncFramePipelineEngine.activeEncoder*`) |
| S-7 | Orientation/aspect: pixels are upright at the encoder (GRAY policy `FLIP_Y_FOR_ENCODER = false`, no muxer rotation hint, decoder `KEY_ROTATION = 0`); enforced by `ExportOrientationPolicy` + `verify_export_orientation.py` toolchain test. | Verified (policy constants + grep) |
| S-8 | Preview/export parity: both paths call `CompositionRenderGraph.assemble/present` with identical arguments (project-level look fallback passed the same way). | Verified (comment + code in `AsyncFramePipelineEngine` compose call site) |
| S-9 | MP4 integrity: `MuxerCoordinator` registers tracks only with CSD present, never writes codec-config as samples, enforces monotonic per-track PTS, drops leading non-key samples, requires the first video sample to be a sync frame, and throws (never swallows) on muxer failure. | Verified (`MuxerCoordinator`) |
| S-10 | Output validation before success: container probe (boxes, tracks, duration, rotation) + sampled-frame decode (first/middle/last + extras) with black-frame statistics; invalid files are deleted and reported as failure. | Verified (`ExportValidator.validate`, `ExportContentRules`) |
| S-11 | Texture cache: `imageTextureCache` in `GpuCompositionRenderer` reuses texture storage (`texSubImage2D` when size/config match) and entries are keyed with a frame counter; cleared on renderer release. | Verified (`GpuCompositionRenderer.kt:2458-2472`, `:1380`, `:2914/:2967`) |
| S-12 | Progress monotonicity: raw fraction is clamped non-decreasing in the collector (`reportedMax`); pre-roll stages have weighted sub-progress (no frozen 5 % during a mix); 100 % is unreachable before verification. | Verified (`ProfessionalExportEngine` progress job; `ExportProgressModel`) |

### 2.2 Confirmed issues — FIXED in this change set

**C-1 (Medium, memory) — Export-resolution image bitmaps pinned for the whole encode.**
Every pre-loaded image layer (`imageBitmaps`) was kept as an ARGB_8888 heap bitmap from pre-load
until teardown — e.g. 1920×1080×4 B ≈ 8.3 MB per still, 3840×2160×4 B ≈ 33.2 MB per still — even
though after `uploadImageTexture()` only the texture (GPU) and the bitmap *dimensions* (chroma-key
background frame setup) were ever read again. `uploadImageTexture()` uploads synchronously
(`GlShaderUtil.uploadBitmapToTexture`, `copyPixelsToBuffer` + `glTexSubImage2D`, or `GLUtils.texImage2D`)
and never retains the bitmap.
**Fix:** the GL-init loop now records `imageDims[uri] = w×h`, recycles the bitmap immediately after a
successful upload (keeps bitmaps whose upload failed so the existing lazy re-upload path can recover
them), and both chroma-background read sites use `imageDims` with the bitmap as fallback.
**Savings (arithmetic, device-verified heap measurement is Unverified):** a 6-still 1080p project ≈ 50 MB;
a 6-still 4K project ≈ 200 MB less peak heap during encode. Behaviour unchanged: identical textures,
identical chroma frames, identical failure semantics (missing chroma background still fails loudly).
Files: `AsyncFramePipelineEngine.kt` (`imageDims` map, GL-init recycle loop, chroma image path, cleanup).

**C-2 (Low, UI/UX correctness — the reported defect) — Export progress page rendered dark values on a
dark page with a giant contextless ring and duplicated/hidden info.**
The progress screen showed a bare `CircularProgressIndicator` with no relation to the app's actual
state, unreadable rows, and no essential-info hierarchy (the attached screenshot). It also showed
nothing about *which* stage was running before the first frame.
**Fix:** full redesign of the export process page — see §5.

### 2.3 Known limitations (documented, not silently worked around)

| # | Issue | Where | Disposition |
|---|-------|-------|-------------|
| L-1 | The whole timeline PCM mix is materialised in a `ShortArray` (`AudioExportProcessor.mixTimelineAudio` allocates `totalFrames × channels` up front; a 10-min 48 kHz stereo project ≈ 115 MB, and ≈ 345 MB more if an intermediate Float window is also live). A hard ceiling with a named error exists for absurd lengths, but streaming mix→AAC was not implemented. | `AudioExportProcessor.kt:204-216`, `mixResult` in `AsyncFramePipelineEngine` | Requires restructuring the audio-feed await path (mix would need to be chunked into the encoder feeder). Deliberately not done blind without a device to verify against — risk of audio/PTS regressions is higher than the win. |
| L-2 | Video decode still falls back to `MediaMetadataRetriever` stills for clips no codec can decode; each such frame costs ~50–200 ms and duplicates can occur on decode deadlines (previous picture returned). Counted and logged (`metrics.fallbackFrames`, `fallbackTimeNs`). | `fetchFallbackBitmap`, `StillFrameFallback` | Safety net, not the normal path. Removing it would turn "slower export" into "failed export" on unsupported sources. |
| L-3 | Per-frame face/pose tracking waits can still add latency on heavy AR projects (bounded, and `ExportTrackingPrewarm`/`TrackingPrewarmPlan` pre-compute outside the loop). | frame loop + prewarm | Already mitigated by prewarm; residual cost is device-dependent (Unverified). |
| L-4 | Software fallback is scoped per attempt and never re-promotes to hardware mid-attempt. | by design | Re-promotion mid-attempt would double-allocate codecs; correct as-is. |
| L-5 | `RenderBitmapPool` is wired to the proxy-preview engine, not to the export frame path (the export path is texture-based, so there is no bitmap per frame to pool on the GPU path). | `EngineMemoryManager`, `ProxyMediaEngine` | Not a defect; export needs no intermediate bitmaps in the normal path. |
| L-6 | Native `NextGenGpuCompositionEngine` black-frame fallback class of failure is defended by `ExportBlackFrameGuard` + the Kotlin-compositor retry, not by a root-cause GL fix. | black-frame ladder | The retry path is the designed remedy; a GL-level repro needs a device. |
| L-7 | Old `VideoExporter.export()` single-clip path and `ProfessionalExportEngine` coexist by design (one-clip helper for share flows; the timeline path is authoritative). No duplicate engine was introduced. | — | Documented; not merged silently (merging is a behavioural change). |

### 2.4 Not possible to verify here (device/build required)

- Actual wall-clock speedup or memory profile of any change (no device/emulator).
- Encoder configure success on vendor codecs; the ladder's real behaviour.
- All swipe-through flows of the new page on a real screen (small/large screens, font scaling).
- Instrumented suite: `app/src/androidTest/.../ChromaBackgroundExportInstrumentedTest`,
  `ComplexProjectExportInstrumentedTest`, `ExportOrientationInstrumentedTest`, `ExportValidatorInstrumentedTest`,
  `ExportProgressStallInstrumentedTest`, `OesSamplerRegressionInstrumentedTest`, `CompositionRegressionInstrumentedTest`,
  `TrackedEffectExportInstrumentedTest` (run on CI via the manual `device-export-verify` workflow).

---

## 3. Phase 2/3/4/8 — what the codebase already does (verified), and what this change adds

**Already in place (verified §2.1):** OES zero-copy decode path; texture cache with storage reuse;
bounded queues/backpressure; GPU-first compositing with Kotlin fallback; capability-based HW encoder
selection (hardware codecs sorted first, API-29 `isHardwareAccelerated`, 4K degrade ladder); HW-first
decoder allocation with a learned codec-pressure ladder (`CodecAllocationPolicy`, `learnedHardwareLimit`);
background PCM mix overlapped with the encode (wall clock ≈ max(mix, encode), not sum); monotonic
progress with honest ETA (ETA only while the frame stage is running); stall watchdog with named
verdicts; texture/framebuffer/EGL/codec teardown ordering; `imageBitmaps` cleanup; no frames skipped
to fake speed; bitrates and PTS from a deterministic plan (`ExportRenderPlanner.ExportFramePlan`).

**Added in this change:** C-1 (peak-heap reduction for image-heavy projects, §2.2) and C-2 (the
page). No engine logic, retry policy, codec policy, or muxer code was modified; no fake caching was
added; cache invalidation rules are unchanged (`uploadImageTexture` still keys on `generationId` +
size). The two-pass `decodeSampledBitmap` (bounds pass → `inSampleSize` → strict scale) was verified
and left as-is.

**Explicitly NOT done (would need a device + measurements):** streaming the PCM mix into the AAC
encoder (L-1), removal of the `KEY_I_FRAME_INTERVAL = 1` all-intra setting (prior audit flagged it
as a file-size/trade-off issue; changing GOP structure blind can alter seeking/quality expectations —
needs measurement), native-compositor root-caused black frames (L-6).

---

## 4. Phase 4 accuracy note

Claiming "exports are X% faster" without measuring is not done here. The speed-relevant mechanisms
(HW-first encode/decode, overlap of mix and encode, zero-copy path, bounded backpressure) are
observable in code and are exercised by the existing device benchmarks; the honest verification
steps are:

1. `adb logcat | grep -E "\[EXPORT_TIMING\]|\[EXPORT_COMPLETE\]|EXPORT_DIAG|ExportPipeline"` — render
   wall time, validation wall time, per-attempt plan, codec name, progress heartbeats every 5 s.
2. `AsyncFramePipelineEngine.metrics.describe()` at export end — decode/compose/gpuRender/encodeWait
   per frame and the retriever-fallback count (the single biggest real-world speed killer).
3. Compare `ExportEncoderPlanner` plan line vs. requested settings to confirm HW encoder was used
   (`activeEncoderHardware == true`; the page shows "HW encoder" only then).

CI path for this: push → `main.yml` build+unit tests; manual `device-export-verify` workflow runs the
instrumented export suite on an API-30 SwiftShader emulator (~40–60 min).

---

## 5. Phase 5/6/7 — the new Export *process* page

`ExportScreen.kt` — the `Rendering` branch of the export screen is now a full-bleed dark page
(AH Video Studio palette: `StudioDarkBg` background, `StudioSurface`/`StudioSurfaceVariant`,
`SkyBlueLight`/`CyanAccent` accent, `TextPrimary/Secondary/Tertiary`). The settings (idle) page is
untouched, per the constraint not to redesign export settings. Success and error states were
re-styled to the same dark surface with all actions and test tags preserved.

**Layout (matches the reference, minimal):**

```
[×]                                   ← close (same target as the old back arrow: EDITOR)

        ┌──────────────────┐
        │  O━━━━ ring 0-100│  ← Canvas arc, round cap, cyan glow + gradient sweep,
        │  ╭──────────╮    │     animated between real ticks (animateFloatAsState, 300 ms)
        │  │ real app │    │  ← R.mipmap.ic_launcher_round, CircleShape — the installed icon
        │  │  icon    │    │
        │  ╰──────────╯    │
        └──────────────────┘
                46%
        Processing video frames     ← engine's phase label ("Paused" in amber when paused)
        Frame 512 of 1848           ← only when the pipeline reports a frame count

   ─────────────────────────────────
   Status          Processing video frames
   Resolution      1920×1080   (or the requested label before the plan is known)
   Frame Rate      30 FPS
   Remaining       ~1:12  (or "Calculating…")
   Speed           38.4 fps   (em-dash until frames flow)
   ─────────────────────────────────
   [ ⏸ ]  [ ✕ Cancel Export        ]   ← outlined pause/resume + dark-red tonal cancel
```

**Reality guarantees:**
- Ring angle and percentage come from `ExportState.Rendering.progressPercent`, which the engine
  derives from pre-roll phase weights and frame counts (`ExportProgressModel`), clamped
  non-decreasing, and capped below 1.0 until the exported file is validated. Smooth animation is a
  visual interpolation only — it never changes reported values, never reaches 100 % early, and never
  runs on a timer.
- The percentage is the raw reported percent; the ETA (`~m:ss` / `~n sec`) appears only when the
  pipeline estimates one (`estimatedRemainingSec > 0`); Speed shows only when frames are actually
  encoding; Status/Resolution/Frame Rate/Remaining/Speed are the only rows shown — plus at most one
  amber line for a degraded encoder plan and/or an active thermal throttle (both carried from the
  pipeline, both hidden when absent).
- The app icon is the real launcher drawable (`R.mipmap.ic_launcher_round`, clipped to a circle) —
  not a mock. No fake screenshots are shown.
- Pause/Resume (existing feature, `videoExporter.pauseExport()/resumeExport()`) is kept as a compact
  square outlined button so no existing control was removed; "Cancel Export" calls the existing
  `videoExporter.cancelExport()`.

**Files:** `app/src/main/java/com/example/ui/screens/ExportScreen.kt` only. The page is a private
composable (`ExportProgressPage`) with `ExportInfoRow` / `formatRemainingDuration` helpers; all
pre-existing test tags on untouched controls are preserved; a `cancel_export_button` tag was added.

---

## 6. Before/after summary

| Item | Before | After |
|------|--------|-------|
| Progress ring | Generic `CircularProgressIndicator`, no icon | Canvas arc around the real launcher icon, animated between real ticks, cyan/blue gradient |
| Reported value | percent text + rows, some unreadable (dark on dark) | percent + high-contrast spec rows (label left, value right) |
| Status fidelity | phase label existed but page didn't center on it | status line IS the engine's stage label; "Paused" state explicit |
| 100 % timing | ≤ 0.96 until verified (verified) | unchanged (was already correct) |
| Peak heap (image-heavy export) | ARGB_8888 copies of every image held till teardown | recycled after GL upload; ~8 MB (1080p) – ~33 MB (4K) reclaimed per image (arithmetic; device measurement Unverified) |
| Settings page / engine policy | — | untouched |

---

## 7. Remaining risks & next steps (need a device)

1. Run `device-export-verify` (manual workflow) — or `./gradlew :app:connectedDebugAndroidTest` on a
   physical device — and record: export wall time, `metrics.describe()`, peak RSS (`adb shell dumpsys
   meminfo <pkg>`) at start/mid/end of export, for 720p/1080p, single/multi-track, chroma-key +
   background, 1:1/9:16/16:9. Before/after deltas should be appended to this document.
2. L-1 streaming PCM mix — the one real remaining architecture item; do it with the device harness in place.
3. All-intra GOP (`KEY_I_FRAME_INTERVAL = 1`) — measure file size vs. decode/seek behaviour before changing.
4. Instrumented proof that the new page renders each `ExportState` (a Compose UI test with a fake
   `ExportState.Rendering` would be cheap; none exists yet).

*Generated by the Arena coding agent on 2026-11-14. No performance claim in this document is based on
a measurement that was not run; §4 and §7 say how to produce those numbers on a device.*

---

## Addendum — 2026-11-15 follow-up: same crash signature reported again

**Report:** exporting still killed the app on the device. Crash: thread main, SDK 35,
`java.lang.IllegalArgumentException: Only VectorDrawables and rasterized asset types are supported ex. PNG, JPG, WEBP`,
Compose draw/measure phase. Last breadcrumbs: `newProject: state+save ok, navigating to editor` →
`editor: composed` → `updateTimeline ok` → `seekTo ok` (no `export_ui:` breadcrumb — the process died
before the export page's first composition completed).

**Forensics (git history + release APK):**
- The exact exception string is produced only by Compose's `painterResource`/`vectorResource`
  XML-branch rejection. Two call sites existed in the 2026-11-14 release:
  1. `EffectsPanels.EffectThumbFallback` — preset thumbnails (inline dex string, confirmed
     against the release R8 mapping, fix `208053f`, 2026-11-14T17:43Z: `BitmapFactory.decodeResource`
     + glyph fallback; stale `R.drawable` constants can resolve to layer-list XML after a silent
     app update with the old process kept alive).
  2. `ExportScreen` export process page — the launcher icon (fix `c9ec16954`, 2026-11-14T22:52Z:
     `ContextCompat.getDrawable` + Canvas rasterization; themed-glyph fallback).
- Both fixes are on `main` (this branch includes them). A repo-wide sweep of every `painterResource` /
  `vectorResource` / Coil / XML reference confirms **zero Compose XML-drawable call sites remain**:
  launcher icons are rasterized at runtime (`ExportScreen`, `TrackingFloatingProgressIndicator`,
  `AutoCaptionsFloatingProgress`), preset thumbnails decode via `BitmapFactory` with a glyph fallback,
  preset `preset_thumb_*.jpg` are rasters, `ic_app_logo.png` / `ic_ah_studio_logo.jpg` are rasters.
- The fixed build never shipped. The rolling `ci-builds` GitHub Release only carries builds whose
  CI went fully green. The last green `main` run before the report was `10802cf5c` (2026-11-14T19:57Z;
  contains the effects-thumbnails fix `208053f` but NOT the export-page fix `c9ec16954`). The runs
  for `c9ec16954` (2026-11-14T22:53Z), `f9bd4eb` (PR #13 merge, 2026-11-15T03:29Z) and `3827f84`
  (Auto Captions, direct push, 2026-11-15T04:23Z) ALL FAILED at the `lintDebug` step with the same two
  Kotlin compile errors:
    - `AudioEffectsAudioProcessor.kt:66` — `AudioFormat` / `UnhandledAudioFormatException` are nested
      classes of `androidx.media3.common.audio.AudioProcessor` in Media3 1.5.1
      (`androidx.media3.common.audio.AudioProcessor.AudioFormat`); the file imported neither, so
      `onConfigure` "overrides nothing" and the whole file failed to compile.
    - `VideoPlaybackEngine.kt:1790` — unresolved `effectsFactory.audioProcessor()`, a knock-on of the
      processor failing to compile.
  Result: tests, builds and the release publish step were all skipped; the `ci-builds` release
  kept serving a build without the export-page fix — the exact code path whose `painterResource`
  crashed the export tap (first composition of the export page, before any `export_ui:` breadcrumb,
  which is why the reported log ends at `seekTo ok`).
  This branch fixes those imports, so `main` compiles again and the release can publish the crash fix.

**What this branch adds (regression prevention, not a re-fix):**
- `toolchain/verify/verify_compose_xml_resources.py` — CI-enforced static guard that fails the
  build if any Compose `painterResource`/`vectorResource` call site ever resolves to a non-`<vector>`
  XML (adaptive-icon / layer-list / shape) on any config qualifier, or to a missing resource.
  Non-literal ids surface as warnings, not silence. `--self-test` builds a synthetic fixture tree
  and asserts the guard catches every class of bad variant (adaptive-icon masked over raster,
  layer-list, shape XML, raster passed to `vectorResource`, missing id) — the guard itself is tested.
- Wired into `.github/workflows/main.yml` (runs right after the shader contract check, ~2s, no deps).

**Not verified (honest boundary):** no device run has been performed for this addendum; nothing here
claims the crash is fixed on-device until the reporter re-tests with a build from `main` at or after
`c9ec16954` (or the `ci-builds` release published after it). If the crash reproduces on THAT build,
the full stack trace (or a `logcat -b crash` capture) is required to map obfuscated frames via the
CI-uploaded `release-mapping` artifact — the in-tree breadcrumbs will show exactly which screen was
composing.
