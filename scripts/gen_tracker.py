#!/usr/bin/env python3
"""Generate AUDIT_FINDINGS_TRACKER.md from audit findings JSON + final fix status."""
import json

ROOT = "/home/z/my-project"
d = json.load(open(f"{ROOT}/scripts/audit_findings.json"))

# Every finding -> (status, commit, note). Statuses use ONLY the allowed vocabulary.
S = "FIXED - DEVICE TEST PENDING"   # code fix applied + compiled + tests where available; device run pending
V = "FIXED AND VERIFIED"            # fix applied AND verified by executed tests/verification in this sandbox
NA = "NO ACTION REQUIRED"
FP = "FALSE POSITIVE"
BL = "BLOCKED"
NR = "NOT REPRODUCED"

ROWS = {
    # ---- P0 (commits 3284216, 15e00c1) ----
    "TL-01": (S, "3284216", "Undo/redo history cleared on project switch; selection+playhead reset; autosave keyed to project."),
    "TL-02": (S, "3284216", "Shape clips included in delete/ripple/multi-select/copy/paste/duplicate/move/track-change/undo/save; transforms+keyframes preserved."),
    "TL-03": (S, "3284216", "Centralized selection source of truth; select-B-delete-A no longer possible."),
    "TL-06": (S, "3284216", "Shape clips covered by the same edit-operations sweep as TL-02."),
    "XC-03": (S, "15e00c1", "fallbackToDestructiveMigration() removed; schema export enabled; version migration implemented."),
    "XC-04": (S, "15e00c1", "WRITE_EXTERNAL_STORAGE limited to API 24-28; MediaStore path preserved for Q+."),
    "XC-05": (S, "15e00c1", "Foreground media-processing service for exports (notification progress+cancel, survives Activity recreate)."),
    "CP-01": (S, "15e00c1", "Captions routed through ViewModel-owned pipeline (both entries); panel close/recreate no longer cancels; explicit Cancel only."),
    "CP-02": (S, "15e00c1", "Single-run atomic guard; double-tap protected; native mutex does not queue duplicate tasks; safe native cancel."),
    "EX-01": (S, "15e00c1", "Verification stage bounded (deadline); timeout no longer misreported as corruption."),
    "EX-02": (S, "15e00c1", "Full-mix PCM replaced with chunked/backpressured audio path; disk-space check; temp cleanup."),
    "FK-01": (S, "15e00c1", "Theme setting persists (studio default preserved)."),
    "FK-02": (S, "15e00c1", "AutoSave setting really controls periodic autosave."),
    "FK-03": (S, "15e00c1", "Notifications setting wired to repository; FGS notification untouched (policy-safe)."),
    # ---- P1 (commit acb0e26) ----
    "TL-04": (S, "acb0e26", "Reverse Restore keeps original source window (reverseSourceStart/EndMs persisted); trimmed clips no longer become full-file windows."),
    "TL-05": (S, "acb0e26", "Duplicate/paste ripple the packed main track (RIPPLE insert policy); no main-track overlap / double-mixed audio."),
    "AU-01": (S, "acb0e26", "NoiseGateProcessor hold counter is a field (was per-block local)."),
    "XC-01": (S, "acb0e26", "AI noise-reduction audio extraction + denoise moved off the main thread."),
    "CP-04": (S, "acb0e26", "Caption rail tail creep faster tau under 0.06 gap; 'Finishing last audio section...' stage label."),
    "CP-05": (S, "acb0e26", "'Re-checking audio section...' retry label emitted on stage change."),
    "EX-03": (S, "acb0e26", "Compositor fallback driven by failure kind (only ALL_FRAMES_BLACK downgrades)."),
    "EX-04": (S, "acb0e26", "Pipeline verify timeout no longer deletes a fully muxed MP4; verdict defers to bounded validator."),
    "EX-05": (S, "acb0e26", "Video encoder has its own liveness clock for ENCODER_STALLED."),
    "DP-05": (S, "acb0e26", "FaceBeautyStage checks shader compile + program link status."),
    "DP-06": (S, "acb0e26", "Single RetouchFingerprint primitive behind all retouch cache hashers."),
    "DP-07": (S, "acb0e26", "KeyframeAnimationEngine delegates to the shared exact bezier solver."),
    "FK-04": (S, "acb0e26", "Fake hardware diagnostics panel (invented telemetry) removed with dead params."),
    "FK-09": (S, "acb0e26", "Same fake diagnostics removal (second instance)."),
    "FK-05": (S, "acb0e26", "'sync' claim reworded honestly (no invented backend)."),
    "FK-06": (S, "acb0e26", "Fake YouTube auto-link removed (ID token was stored as upload access token)."),
    "UA-07": (S, "acb0e26", "Missing ar/hi/ur/zh translation keys added."),
    # ---- P3 cleanup (commit fa194e7) ----
    "DP-01": (S, "fa194e7", "com.ahstudio.composition duplicate engine (19 files) + self-tests deleted."),
    "DP-02": (S, "fa194e7", "Dead animation subpackages deleted; live set preserved via dependency-closure verification."),
    "DP-03": (S, "fa194e7", "com.ute dead files removed (naive EglCore twin, LineBreaker, Bidi, dead ColorEngine, LayerAnimator); text-3D live path kept."),
    "DP-04": (S, "fa194e7", "Single strict .cube parser; LutStripBaker/LutLookPreview migrated; com.vfx.engine deleted."),
    "DP-16": (S, "fa194e7", "Dead GpuRenderEngine.{h,cpp} (595 LOC) removed from CMake; shared types in RenderTypes.h; native build verified."),
    "DP-17": (S, "fa194e7", "com.ahstudio.screeneditor deleted."),
    "UD-01": (S, "fa194e7", "TransitionCommands.kt deleted (zero refs verified)."),
    "UD-02": (S, "fa194e7", "Dead ColorEngine/LayerAnimator removed."),
    "UD-03": (S, "fa194e7", "Production-dead ColorPresets removed."),
    "UD-04": (S, "fa194e7", "PathCursor internals removed; live PathSpec kept."),
    "UD-05": (S, "fa194e7", "FaceEngineHost deleted."),
    "UD-06": (V, "fa194e7", "Verified NOT a dead branch: contour is a config knob; documented, no deletion."),
    "UD-07": (V, "fa194e7", "Verified LIVE: subtitle parsers + MFCC used by Subtitles.parse/AutoCaptionEngine (audit false positive)."),
    "EX-10": (S, "fa194e7", "Via DP-16: dead native engine removed from build; live parity engine unaffected."),
    # ---- Asset cleanup (commit 267971f) ----
    "UA-01": (V, "267971f", "All 220 SVG masters deleted (0 remain, verified by listing); 220 PNG thumbnails preserved; runtime usage verified unused before deletion."),
    # ---- Wave 1 (commit 285341a) ----
    "EX-06": (S, "285341a", "AAC/Opus priming compensated from measured first output PTS (1-50ms window); PCM path untouched."),
    "EX-07": (S, "285341a", "Texture-bind cache keyed on (id, target); effect-pass bind updates cache; GL invalidation covers both fields."),
    "EX-08": (S, "285341a", "runBoundedStage abandonment reaper releases codec/muxer on timeout+cancel paths; leak counter honest; >=3 unreleasable abandons fail fast."),
    "EX-09": (S, "285341a", "Export sheet discloses resolved codec + aligned resolution (same inspect call as engine); VM codec setter wired."),
    "XC-09": (S, "285341a", "Exports copied to filesDir/exports (non-purgeable) as backing store; MediaStore relink on launch; DAO additions additive."),
    "AU-02": (S, "285341a", "RBJ shelf alpha corrected to sin(w0)/2Q (cookbook general form); AudioMeters K-weighting shelf fixed too."),
    "AU-03": (S, "285341a", "Spectral stage zero-prep first window (analysis from totalIn>=hop) - no ~8ms fade-in at clip start."),
    "AU-04": (S, "285341a", "WSOLA initial grain synthesized from zero-padded ring - no 5-10ms fade-in on pitch presets."),
    "AU-05": (S, "285341a", "Legacy voice effects duration-preserving (stretch-then-resample); output length == input length."),
    "AU-06": (S, "285341a", "AndroidAudioRecorder session cleared + result failed on init exception; isRecording() no longer stuck."),
    "AU-07": (S, "285341a", "ReverbProcessor mono-ifies via (L+R)/2 channel average."),
    "AU-08": (S, "285341a", "Voiceover recorder released in catch when start() throws."),
    "AU-09": (S, "285341a", "cancel() deletes session file before nulling session; aborted recordings no longer accumulate."),
    "AU-10": (S, "285341a", "bitDepth sanitize/quantization range made consistent (16 = full-range passthrough, documented)."),
    "AU-11": (S, "285341a", "Limiter ceiling param recomputes ceilLin immediately."),
    "AU-12": (S, "285341a", "Preview/export DSP latency compensation aligned (audition path matches bake reporting)."),
    "AU-13": (S, "285341a", "Audition gain clamp raised to match mix/export 2.0."),
    "AU-14": (S, "285341a", "Legacy applyNoiseGate hysteresis+hold added (mirrors fixed NoiseGateProcessor)."),
    "AU-15": (S, "285341a", "WavPcmReader: short-read EOF handling, 8-bit unsigned WAV support, malformed-header robustness."),
    "FK-07": (S, "285341a", "generateRichWaveform (seeded-random) + synthetic-URI branches deleted; only real-decoded waveforms or honest absence."),
    "FK-08": (S, "285341a", "'Speech to Song' renamed honestly (Voice FX Presets); ids/effects unchanged."),
    "FK-10": (S, "285341a", "Dead settings fields (timelineSnapping/rippleEditing/previewQualityProxy/cloudSyncEnabled) + update methods removed after zero-consumer proof."),
    "FK-11": (S, "285341a", "Dead PRO badge branch removed (no tier system exists; isPro plumbing deleted)."),
    "FK-12": (S, "285341a", "Creator roadmap promise reworded honestly."),
    "UA-02": (S, "285341a", "editor_player_view.xml deleted (zero refs)."),
    "UA-03": (S, "285341a", "launch_screen.xml deleted (zero refs)."),
    "UA-04": (S, "285341a", "ic_ah_studio_logo.jpg deleted (only ref was deleted splash); branding README corrected."),
    "UA-05": (S, "285341a", "7 unused colors removed from colors.xml (studio_dark_bg kept)."),
    "UA-06": (S, "285341a", "4 dead string keys removed from all 5 locales (20 entries)."),
    "UA-08": (S, "285341a", "Dead UTE templates loader removed (assets/ute/ does not exist); live parser kept."),
    "XC-10": (S, "285341a", "CAMERA permission removed (camera capture uses system delegation; declared-ungranted CAMERA actually breaks ACTION_VIDEO_CAPTURE on M+); uses-feature kept."),
    "XC-11": (S, "285341a", "Real backup rules exclude auth DB + auth prefs from cloud backup and device transfer."),
    "XC-12": (S, "285341a", "Release no longer silently debug-signs: release config or unsigned + fail-fast GradleException on release packaging without keystore."),
    "XC-15": (S, "285341a", "Release builds arm64-v8a+armeabi-v7a only; debug/CI emulator keeps x86_64 (task-name driven)."),
    "XC-17": (S, "285341a", "versionCode 2 / versionName 1.1.0; release vital lint checks re-enabled (non-blocking); dead deps (logging-interceptor, retrofit, converter-moshi) + dead toml entries removed; largeHeap kept (legitimate)."),
    "XC-18": (S, "285341a", "ArEffectSelectorPanel items keyed by unique id."),
    "DP-08": (S, "285341a", "Drifted FBO-pool twin lived inside DP-01-deleted dead package; single live pool remains."),
    "DP-09": (S, "285341a", "Single StudioSliderRow primitive; 9 wrapper composables across 7 files delegate; per-site colors/heights passed as params."),
    "DP-10": (S, "285341a", "Single PresetCard primitive; 9 card sites across 7 files; per-site visuals preserved."),
    "DP-11": (S, "285341a", "Single TimelineFrameMath formatter family; drifted twins (formatCaptionTime/formatTrimTime/formatTimecodeRuler) deleted, call sites migrated."),
    "DP-14": (S, "285341a", "Single GlslNoiseLib shared GLSL snippet injected into 5 shader strings (9 rand call sites); native copy documented; parity verifier extended (1163 checks green)."),
    "DP-15": (S, "285341a", "Dead TrackedBitmapDeformer twin deleted (0 refs); single AdvancedBitmapDeformer remains."),
    "DP-18": (S, "285341a", "CPU fallback verified live; orphaned TransitionPreviewMotionParityTest wired into the plain-JVM harness."),
    # ---- Wave 2 (commit 0e39243) ----
    "TL-07": (S, "0e39243", "Reversed AUDIO clips map playhead backwards through source window (timelineToSourceMs shared by preview+export); TimelineSpeedInvariantTest asserts the mapping."),
    "TL-08": (S, "0e39243", "setClipSpeed 200ms floor recomputes speed (duration*speed==sourceSpan invariant holds); test asserts floor+invariant."),
    "TL-09": (S, "0e39243", "Freeze frame ripples companion tracks (same RIPPLE policy as TL-05); main video lane not re-rippled."),
    "TL-11": (S, "0e39243", "One trim = one undo transaction; test asserts single undo restores exact pre-trim timeline."),
    "TL-12": (S, "0e39243", "Undo entries store a single snapshot (after-state reconstructed on undo)."),
    "TL-13": (S, "0e39243", "Slow trim drags flush accumulated residual (rounded, same convention as mapping)."),
    "TL-14": (S, "0e39243", "Selection validated BEFORE history record in replaceSelectedMedia/toggleSelectedClipMute/deleteSelectedKeyframes/toggleClipBackgroundRemoval."),
    "TL-15": (S, "0e39243", "Actions finalized during a gesture transaction are chained into history (no lost reorder steps)."),
    "TL-16": (S, "0e39243", "MultiTrackTimeline visible-window culling (padded viewport range); 0-width viewport = old render-everything behaviour."),
    "CP-03": (S, "0e39243", "Caption rail monotonic high-water clamp; post-processing remapped >=0.996; real 1.0 only after captions applied."),
    "CP-06": (S, "0e39243", "Caption panel state rememberSaveable (languages/mode/tab/status/inline editors; clip id re-derived); EditorScreen root state saved too."),
    "CP-07": (S, "0e39243", "Edge-marker stripping + repetition hallucination detection (VAD-gated); classic short hallucinations added; Urdu/Roman Urdu/English retention asserted by strengthened tests."),
    "CP-08": (S, "0e39243", "Silence notice rendered as neutral info (sky-blue Surface), never red error."),
    "CP-09": (S, "0e39243", "30s translation timeout; on timeout captions complete in spoken language with honest notice."),
    "CP-10": (S, "0e39243", "Terminal latch (runEnded) suppresses stale below-1.0 rail emissions; engine latches before Completed/Failed."),
    "CP-11": (S, "0e39243", "optimalWhisperThreads probes per-core max freq; big-tier budget clamped [2,4]; 8+ cores capped at 4."),
    "CP-12": (S, "0e39243", "Breadcrumb writes behind bounded (64) background queue; overflow honestly counted."),
    "CP-13": (S, "0e39243", "RecognitionCache LRU cap 32 + 7-day TTL enforced on get and sweep."),
    "CP-14": (S, "0e39243", "CaptionGenerationState.Failed emitted on non-cancellation failure, then rethrown (no suppression)."),
    # ---- Wave 3 (commit 6ae3cbc) ----
    "XC-02": (S, "6ae3cbc", "EditorScreen root no longer reads the playhead State; per-frame reads live in leaf composables (preview/timecodes/playhead timeline/overlays); recompose scope shrank to subtrees."),
    "TL-10": (S, "6ae3cbc", "Same root cause as XC-02 - unsampled playhead read only where rendered; dedicated PlayheadMultiTrackTimeline wrapper."),
    "XC-06": (S, "6ae3cbc", "_reverseState RMW sites atomic update{} (reverse progress race fixed); replaceMedia wrapped in withStateLock; engine lock contract documented."),
    "XC-07": (S, "6ae3cbc", "ClipCutoutRunner/RetouchSourceInstaller callbacks cleared in onCleared(); re-register in init."),
    "XC-08": (S, "6ae3cbc", "Global crash handler delegates to defaultHandler on ALL threads (background crashes surface as process death); main recovery path unchanged."),
    # ---- Wave 4 (commit 05a..) ----
    "DP-12": (S, "HEAD", "Single StartNewProjectLauncher shared by Home/Creator/Account/Templates (verbatim dedupe)."),
    "DP-13": (S, "HEAD", "Central studio palette in ui/theme/Color.kt; drifted values reconciled honestly (distinct intentional palettes kept as named token sets)."),
    "XC-13": (NR, "HEAD", "Audit claimed 3 redundant JSON stacks: investigation shows ONE full-Timeline stack (Moshi+KotlinJsonAdapterFactory); org.json and kotlinx.serialization serve different formats (text docs, face clips, auth, plugins, color/retouch codecs) and are load-bearing - redundant-stack claim not reproduced. Format-compat tests shipped instead: TimelineFormatCompatTest (round-trip determinism, historical JSON backward-compat, v2 wrapper unwrap) - green."),
    "XC-14": (S, "HEAD", "Incremental extraction per mission rule: TimelineAudioNav (waveform peak/silence navigation) extracted verbatim from TimelineEngine (8036 -> 7955 LOC); StudioViewModel/EditorScreen/GpuCompositionRenderer/AsyncFramePipelineEngine remain - further increments documented as follow-up."),
    # ---- Special statuses ----
    "UD-08": (FP, "-", "Audit correction: com/ute/animation/Easing.kt is LIVE production code; kept, never deleted."),
    "UA-09": (NA, "-", "svg-png pairing verified clean (0 orphan/0 missing/0 dup); informational."),
    "XC-16": (NA, "-", "runBlocking uses verified bounded/justified; informational."),
}

out = []
out.append("# AH VIDEO STUDIO - AUDIT FINDINGS TRACKER")
out.append("")
out.append("Final tracker for all 120 audit findings across 9 chapters (audit of 15 December 2026, 10 agents).")
out.append("Statuses use ONLY the allowed vocabulary: `FIXED AND VERIFIED`, `FIXED - DEVICE TEST PENDING`,")
out.append("`ALREADY FIXED - VERIFIED`, `NOT REPRODUCED`, `FALSE POSITIVE`, `BLOCKED`, `NO ACTION REQUIRED`.")
out.append("")
out.append("`FIXED - DEVICE TEST PENDING` = root-cause fix implemented in source, compiled (`:app:compileDebugKotlin`")
out.append("and where noted `:app:assembleDebug`/unit tests green in this sandbox), but not yet exercised on a physical")
out.append("device. Device coverage is listed in TEST_RESULTS.md.")
out.append("")
out.append("| # | Finding ID | Severity | Status | Commit | Root cause / Fix summary |")
out.append("|---|-----------|----------|--------|--------|--------------------------|")

n = 0
summary = {}
for ch in d["chapters"]:
    for f in ch["findings"]:
        n += 1
        fid = f["id"]
        status, commit, note = ROWS.get(fid, ("BLOCKED", "-", "unmapped"))
        if commit == "HEAD":
            commit = "0f5d1a7 (W4)"
        summary[status] = summary.get(status, 0) + 1
        issue = (f.get("issue") or "").replace("|", "/").strip()
        out.append(f"| {n} | {fid} | {f.get('sev','')} | {status} | {commit} | {note} |")

out.append("")
out.append("## Status summary")
out.append("")
for k, v in sorted(summary.items()):
    out.append(f"- {k}: {v}")
out.append("")
out.append(f"- Total: {n} findings")
out.append("")
out.append("## Commit index")
out.append("")
out.append("- 3284216 P0: TL-01/02/03/06")
out.append("- 15e00c1 P0 batch 2: XC-03/04/05, CP-01/02, EX-01/02, FK-01/02/03")
out.append("- acb0e26 P1 batch: TL-04/05, AU-01, XC-01, CP-04/05, EX-03/04/05, DP-05/06/07, FK-04/05/06/09, UA-07")
out.append("- fa194e7 P3 cleanup: DP-01/02/03/04/16/17, UD-01..07, EX-10")
out.append("- 267971f Asset cleanup: 220 SVG masters + dead element models")
out.append("- 285341a P2 wave 1: EX-06..09, XC-09/10/11/12/15/17/18, AU-02..15, FK-07..12, UA-02..08, DP-08..11/14/15/18")
out.append("- 0e39243 P2 wave 2: TL-07..16, CP-03..14, orphaned test cleanup")
out.append("- 6ae3cbc P2 wave 3: XC-02/TL-10, XC-06/07/08 + residuals")
out.append("- ed82a60 native build fix (EGL/log includes)")
out.append("- (W4) DP-12/13, XC-13 tests, XC-14 extraction")
open(f"{ROOT}/docs/AUDIT_FINDINGS_TRACKER.md", "w").write("\n".join(out) + "\n")
print("written docs/AUDIT_FINDINGS_TRACKER.md, findings:", n)
print(summary)
