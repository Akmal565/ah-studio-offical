# Export & Rendering Engine Upgrade — 2026-10-25

Scope: the export performance/UX layer only. No editing screen, timeline tool, tracking engine,
effect panel or asset gallery behaviour was touched. This continues the two earlier fixes
(`docs/export-pipeline-audit.md`, `docs/EXPORT_STALL_FIX_2026-10-16.md` and the 2026-10 commit
"CapCut-style parallel track baking", which removed the per-frame face/body detection stall — the
root cause of the reported 30-minutes-for-a-1-minute-clip export).

## What this change adds (spec gaps that were still open)

1. **One-tap export presets** (`ExportPresets.kt`, `ExportScreen.kt`)
   - `Fast`: 720p · 30 FPS · H.264 · Standard bitrate — the quickest compatible export.
   - `Recommended`: 1080p · 30 FPS · Auto codec · High bitrate — balanced default (matches the
     panel's previous default so existing users keep their expected output).
   - `High Quality`: project resolution kept when it is already >= 1080p (smaller canvases are
     upgraded UP to 1080p, never down), project frame rate preserved, Ultra bitrate.
   - `Custom`: the existing manual resolution / fps / codec / bitrate chips (unchanged).
   - Touching any manual chip switches the selection back to `Custom`; nothing changes silently.
   - The panel seeds the preset from the current settings via `ExportPreset.detect`, so an
     untouched 1080p/30 project shows "Recommended" already selected.

2. **Honest encoder labeling** (spec: "do not falsely label an export as GPU-accelerated")
   - `AsyncFramePipelineEngine` now publishes `activeEncoderName` / `activeEncoderHardware` — the
     codec that the current attempt ACTUALLY opened (hardware vendor codec vs OMX.google /
     c2.android software fallback), refreshed on every retry ladder step.
   - The progress panel shows a `HW encoder` (green) or `Software encoder` (amber) chip, plus the
     codec name. The idle banner was reworded to "Hardware-first Export Engine" (a true statement
     about the strategy) instead of claiming acceleration for every export.

3. **Complete progress panel** (`ExportScreen.kt` rendering state)
   - Elapsed time, ETA ("~mm:ss" once frames flow), encode speed (fps), frame counter, the ACTUAL
     output size (from the live encoder plan), the preset label, a "Adjusted to this device's
     encoder limits" note when the plan degraded, and a thermal notice when the device throttles.
   - Percentage ring, cancel, pause/resume, success + gallery location, and error messages were
     already present; the success card now also shows the real export wall time ("Exported in
     mm:ss") for easy benchmarking.

4. **Thermal awareness** (`ExportThermalGate.kt`, `ExportThermalPolicy` + call sites)
   - `PowerManager.getCurrentThermalStatus()` (API 29+, cached 2 s; below API 29 = nominal).
   - From SEVERE: the render loop stops firing the tracking prefetch-ahead (a pure optimisation).
   - From CRITICAL: a 2 ms/frame render-loop yield keeps the SoC out of emergency states.
   - The policy NEVER changes the encoded picture (no resolution/bitrate/effect changes); the
     output is byte-identical whether the device is cool or throttling. Throttling is logged at
     most once per 5 s and surfaced in the progress payload.
   - `ProfessionalExportEngine` attaches/detaches the gate per export; all reads are safe no-ops
     when unattached (legacy single-clip path, JVM tests).

5. **Benchmark plumbing**
   - `ExportState.Success.wallClockMs` carries the real export wall time to the UI.
   - `ProfessionalExportProgress` carries elapsed/encoder/plan/thermal facts for any tool that
     reads the progress flow.

## Already in place from the earlier fixes (verified, not re-implemented)

- Hardware-first encoder planner (`ExportEncoderPlanner`, `DecoderManager.listExportEncoderCandidates`),
  HEVC for >= 4K in AUTO, software fallback ladder, CQ > CBR > VBR offline rate control,
  `KEY_OPERATING_RATE`/`KEY_PRIORITY` speed hints, profile/level whitelist, 16-alignment.
- OES zero-copy decode -> GL composition -> surface encoder (counted in `metrics.zeroCopyFrames`).
- Parallel audio mix that overlaps the encode window; bounded muxer backlog (96 MB) and audio
  backpressure (24 MB soft cap); per-phase stall watchdog with hard budgets; black-frame guard with
  compositor retry; MP4 validation gates; temp-file-in-cache + MediaStore publish after validation.
- Tracking prewarm (parallel detection workers, 100 s budget) + render-loop prefetch-ahead, which
  removed the original 30-minutes-per-minute bottleneck (see commit f50c0fc).

## Files changed

| File | Change |
|---|---|
| `engine/export/ExportPresets.kt` | NEW — preset enum, `configFor`, `atLeastFullHd`, `detect` |
| `engine/export/ExportThermalGate.kt` | NEW — `ThermalStatus`, `ExportThermalPolicy`, `ExportThermalGate` |
| `engine/export/AsyncFramePipelineEngine.kt` | publish real encoder name/type; thermal-gated prefetch; CRITICAL+ yield |
| `engine/export/ProfessionalExportEngine.kt` | progress payload + thermal attach/detach + throttled logging |
| `engine/export/VideoExporter.kt` | `ExportState.Rendering`/`Success` fields; progress bridge params |
| `ui/StudioViewModel.kt` | bridge new progress fields; measure export wall time; preset label state |
| `ui/screens/ExportScreen.kt` | preset row, manual-chip -> Custom switching, live facts card, honest encoder chip, success wall time |
| `app/src/test/.../ExportPresetsTest.kt` | NEW — 9 tests pinning preset mappings and never-reduce rule |
| `app/src/test/.../ExportThermalPolicyTest.kt` | NEW — 6 tests pinning the thermal policy |

## Benchmarks: how to measure (no device farm in CI)

CI builds the APK/AAB and runs lint + the JVM unit suite; real-device timings must be taken on the
hardware you care about. The app now prints everything needed:

- Device log: `ExportDiagnostics.heartbeat` (every 5 s: phase, frames, elapsed, fps),
  `[EXPORT_TIMING] render=<ms> validation=<ms>` and `[EXPORT_COMPLETE]` lines, plus
  `Video Encoder initialized: <codec> (hardwareAccelerated=<bool> ...)`.
- UI: the success card shows the total export wall time; the progress card shows live encode fps.
- Procedure: same project, 3 runs per scenario, record wall time + `[EXPORT_TIMING]` +
  output size. Scenarios: 60 s no effects; 60 s with filters; 60 s with text/overlays/transitions;
  60 s with face/body-tracked effects (this is the path the earlier fix targeted); a >5 min
  project for memory stability. Compare against the pre-fix build (before f50c0fc the tracked
  scenario took 30+ min for 1 min of video at 1080p; untracked exports were already
  encoder-bound, roughly realtime-to-2x depending on device).
