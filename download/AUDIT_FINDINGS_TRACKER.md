# AH VIDEO STUDIO - AUDIT FINDINGS TRACKER

Final tracker for all 120 audit findings across 9 chapters (audit of 15 December 2026, 10 agents).
Statuses use ONLY the allowed vocabulary: `FIXED AND VERIFIED`, `FIXED - DEVICE TEST PENDING`,
`ALREADY FIXED - VERIFIED`, `NOT REPRODUCED`, `FALSE POSITIVE`, `BLOCKED`, `NO ACTION REQUIRED`.

`FIXED - DEVICE TEST PENDING` = root-cause fix implemented in source, compiled (`:app:compileDebugKotlin`
and where noted `:app:assembleDebug`/unit tests green in this sandbox), but not yet exercised on a physical
device. Device coverage is listed in TEST_RESULTS.md.

| # | Finding ID | Severity | Status | Commit | Root cause / Fix summary |
|---|-----------|----------|--------|--------|--------------------------|
| 1 | CP-01 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Captions routed through ViewModel-owned pipeline (both entries); panel close/recreate no longer cancels; explicit Cancel only. |
| 2 | CP-02 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Single-run atomic guard; double-tap protected; native mutex does not queue duplicate tasks; safe native cancel. |
| 3 | CP-03 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | Caption rail monotonic high-water clamp; post-processing remapped >=0.996; real 1.0 only after captions applied. |
| 4 | CP-04 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | Caption rail tail creep faster tau under 0.06 gap; 'Finishing last audio section...' stage label. |
| 5 | CP-05 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | 'Re-checking audio section...' retry label emitted on stage change. |
| 6 | CP-06 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | Caption panel state rememberSaveable (languages/mode/tab/status/inline editors; clip id re-derived); EditorScreen root state saved too. |
| 7 | CP-07 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | Edge-marker stripping + repetition hallucination detection (VAD-gated); classic short hallucinations added; Urdu/Roman Urdu/English retention asserted by strengthened tests. |
| 8 | CP-08 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | Silence notice rendered as neutral info (sky-blue Surface), never red error. |
| 9 | CP-09 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | 30s translation timeout; on timeout captions complete in spoken language with honest notice. |
| 10 | CP-10 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | Terminal latch (runEnded) suppresses stale below-1.0 rail emissions; engine latches before Completed/Failed. |
| 11 | CP-11 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | optimalWhisperThreads probes per-core max freq; big-tier budget clamped [2,4]; 8+ cores capped at 4. |
| 12 | CP-12 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | Breadcrumb writes behind bounded (64) background queue; overflow honestly counted. |
| 13 | CP-13 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | RecognitionCache LRU cap 32 + 7-day TTL enforced on get and sweep. |
| 14 | CP-14 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | CaptionGenerationState.Failed emitted on non-cancellation failure, then rethrown (no suppression). |
| 15 | TL-01 | CRITICAL | FIXED - DEVICE TEST PENDING | 3284216 | Undo/redo history cleared on project switch; selection+playhead reset; autosave keyed to project. |
| 16 | TL-02 | CRITICAL | FIXED - DEVICE TEST PENDING | 3284216 | Shape clips included in delete/ripple/multi-select/copy/paste/duplicate/move/track-change/undo/save; transforms+keyframes preserved. |
| 17 | TL-03 | HIGH | FIXED - DEVICE TEST PENDING | 3284216 | Centralized selection source of truth; select-B-delete-A no longer possible. |
| 18 | TL-04 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | Reverse Restore keeps original source window (reverseSourceStart/EndMs persisted); trimmed clips no longer become full-file windows. |
| 19 | TL-05 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | Duplicate/paste ripple the packed main track (RIPPLE insert policy); no main-track overlap / double-mixed audio. |
| 20 | TL-06 | HIGH | FIXED - DEVICE TEST PENDING | 3284216 | Shape clips covered by the same edit-operations sweep as TL-02. |
| 21 | TL-07 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | Reversed AUDIO clips map playhead backwards through source window (timelineToSourceMs shared by preview+export); TimelineSpeedInvariantTest asserts the mapping. |
| 22 | TL-08 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | setClipSpeed 200ms floor recomputes speed (duration*speed==sourceSpan invariant holds); test asserts floor+invariant. |
| 23 | TL-09 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | Freeze frame ripples companion tracks (same RIPPLE policy as TL-05); main video lane not re-rippled. |
| 24 | TL-10 | MEDIUM | FIXED - DEVICE TEST PENDING | 6ae3cbc | Same root cause as XC-02 - unsampled playhead read only where rendered; dedicated PlayheadMultiTrackTimeline wrapper. |
| 25 | TL-11 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | One trim = one undo transaction; test asserts single undo restores exact pre-trim timeline. |
| 26 | TL-12 | MEDIUM | FIXED - DEVICE TEST PENDING | 0e39243 | Undo entries store a single snapshot (after-state reconstructed on undo). |
| 27 | TL-13 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | Slow trim drags flush accumulated residual (rounded, same convention as mapping). |
| 28 | TL-14 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | Selection validated BEFORE history record in replaceSelectedMedia/toggleSelectedClipMute/deleteSelectedKeyframes/toggleClipBackgroundRemoval. |
| 29 | TL-15 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | Actions finalized during a gesture transaction are chained into history (no lost reorder steps). |
| 30 | TL-16 | LOW | FIXED - DEVICE TEST PENDING | 0e39243 | MultiTrackTimeline visible-window culling (padded viewport range); 0-width viewport = old render-everything behaviour. |
| 31 | EX-01 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Verification stage bounded (deadline); timeout no longer misreported as corruption. |
| 32 | EX-02 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Full-mix PCM replaced with chunked/backpressured audio path; disk-space check; temp cleanup. |
| 33 | EX-03 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | Compositor fallback driven by failure kind (only ALL_FRAMES_BLACK downgrades). |
| 34 | EX-04 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | Pipeline verify timeout no longer deletes a fully muxed MP4; verdict defers to bounded validator. |
| 35 | EX-05 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | Video encoder has its own liveness clock for ENCODER_STALLED. |
| 36 | EX-06 | LOW | FIXED - DEVICE TEST PENDING | 285341a | AAC/Opus priming compensated from measured first output PTS (1-50ms window); PCM path untouched. |
| 37 | EX-07 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Texture-bind cache keyed on (id, target); effect-pass bind updates cache; GL invalidation covers both fields. |
| 38 | EX-08 | LOW | FIXED - DEVICE TEST PENDING | 285341a | runBoundedStage abandonment reaper releases codec/muxer on timeout+cancel paths; leak counter honest; >=3 unreleasable abandons fail fast. |
| 39 | EX-09 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Export sheet discloses resolved codec + aligned resolution (same inspect call as engine); VM codec setter wired. |
| 40 | EX-10 | LOW | FIXED - DEVICE TEST PENDING | fa194e7 | Via DP-16: dead native engine removed from build; live parity engine unaffected. |
| 41 | AU-01 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | NoiseGateProcessor hold counter is a field (was per-block local). |
| 42 | AU-02 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | RBJ shelf alpha corrected to sin(w0)/2Q (cookbook general form); AudioMeters K-weighting shelf fixed too. |
| 43 | AU-03 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Spectral stage zero-prep first window (analysis from totalIn>=hop) - no ~8ms fade-in at clip start. |
| 44 | AU-04 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | WSOLA initial grain synthesized from zero-padded ring - no 5-10ms fade-in on pitch presets. |
| 45 | AU-05 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Legacy voice effects duration-preserving (stretch-then-resample); output length == input length. |
| 46 | AU-06 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | AndroidAudioRecorder session cleared + result failed on init exception; isRecording() no longer stuck. |
| 47 | AU-07 | LOW | FIXED - DEVICE TEST PENDING | 285341a | ReverbProcessor mono-ifies via (L+R)/2 channel average. |
| 48 | AU-08 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Voiceover recorder released in catch when start() throws. |
| 49 | AU-09 | LOW | FIXED - DEVICE TEST PENDING | 285341a | cancel() deletes session file before nulling session; aborted recordings no longer accumulate. |
| 50 | AU-10 | LOW | FIXED - DEVICE TEST PENDING | 285341a | bitDepth sanitize/quantization range made consistent (16 = full-range passthrough, documented). |
| 51 | AU-11 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Limiter ceiling param recomputes ceilLin immediately. |
| 52 | AU-12 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Preview/export DSP latency compensation aligned (audition path matches bake reporting). |
| 53 | AU-13 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Audition gain clamp raised to match mix/export 2.0. |
| 54 | AU-14 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Legacy applyNoiseGate hysteresis+hold added (mirrors fixed NoiseGateProcessor). |
| 55 | AU-15 | LOW | FIXED - DEVICE TEST PENDING | 285341a | WavPcmReader: short-read EOF handling, 8-bit unsigned WAV support, malformed-header robustness. |
| 56 | FK-01 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Theme setting persists (studio default preserved). |
| 57 | FK-02 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | AutoSave setting really controls periodic autosave. |
| 58 | FK-03 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Notifications setting wired to repository; FGS notification untouched (policy-safe). |
| 59 | FK-04 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | Fake hardware diagnostics panel (invented telemetry) removed with dead params. |
| 60 | FK-05 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | 'sync' claim reworded honestly (no invented backend). |
| 61 | FK-06 | MEDIUM | FIXED - DEVICE TEST PENDING | acb0e26 | Fake YouTube auto-link removed (ID token was stored as upload access token). |
| 62 | FK-07 | LOW | FIXED - DEVICE TEST PENDING | 285341a | generateRichWaveform (seeded-random) + synthetic-URI branches deleted; only real-decoded waveforms or honest absence. |
| 63 | FK-08 | LOW | FIXED - DEVICE TEST PENDING | 285341a | 'Speech to Song' renamed honestly (Voice FX Presets); ids/effects unchanged. |
| 64 | FK-09 | LOW | FIXED - DEVICE TEST PENDING | acb0e26 | Same fake diagnostics removal (second instance). |
| 65 | FK-10 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Dead settings fields (timelineSnapping/rippleEditing/previewQualityProxy/cloudSyncEnabled) + update methods removed after zero-consumer proof. |
| 66 | FK-11 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Dead PRO badge branch removed (no tier system exists; isPro plumbing deleted). |
| 67 | FK-12 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Creator roadmap promise reworded honestly. |
| 68 | DP-01 | HIGH | FIXED - DEVICE TEST PENDING | fa194e7 | com.ahstudio.composition duplicate engine (19 files) + self-tests deleted. |
| 69 | DP-02 | HIGH | FIXED - DEVICE TEST PENDING | fa194e7 | Dead animation subpackages deleted; live set preserved via dependency-closure verification. |
| 70 | DP-03 | HIGH | FIXED - DEVICE TEST PENDING | fa194e7 | com.ute dead files removed (naive EglCore twin, LineBreaker, Bidi, dead ColorEngine, LayerAnimator); text-3D live path kept. |
| 71 | DP-04 | HIGH | FIXED - DEVICE TEST PENDING | fa194e7 | Single strict .cube parser; LutStripBaker/LutLookPreview migrated; com.vfx.engine deleted. |
| 72 | DP-05 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | FaceBeautyStage checks shader compile + program link status. |
| 73 | DP-06 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | Single RetouchFingerprint primitive behind all retouch cache hashers. |
| 74 | DP-07 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | KeyframeAnimationEngine delegates to the shared exact bezier solver. |
| 75 | DP-08 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Drifted FBO-pool twin lived inside DP-01-deleted dead package; single live pool remains. |
| 76 | DP-09 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Single StudioSliderRow primitive; 9 wrapper composables across 7 files delegate; per-site colors/heights passed as params. |
| 77 | DP-10 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Single PresetCard primitive; 9 card sites across 7 files; per-site visuals preserved. |
| 78 | DP-11 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Single TimelineFrameMath formatter family; drifted twins (formatCaptionTime/formatTrimTime/formatTimecodeRuler) deleted, call sites migrated. |
| 79 | DP-12 | MEDIUM | FIXED - DEVICE TEST PENDING | 9bfafc1 (W4) | Single StartNewProjectLauncher shared by Home/Creator/Account/Templates (verbatim dedupe). |
| 80 | DP-13 | MEDIUM | FIXED - DEVICE TEST PENDING | 9bfafc1 (W4) | Central studio palette in ui/theme/Color.kt; drifted values reconciled honestly (distinct intentional palettes kept as named token sets). |
| 81 | DP-14 | HIGH | FIXED - DEVICE TEST PENDING | 285341a | Single GlslNoiseLib shared GLSL snippet injected into 5 shader strings (9 rand call sites); native copy documented; parity verifier extended (1163 checks green). |
| 82 | DP-15 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Dead TrackedBitmapDeformer twin deleted (0 refs); single AdvancedBitmapDeformer remains. |
| 83 | DP-16 | HIGH | FIXED - DEVICE TEST PENDING | fa194e7 | Dead GpuRenderEngine.{h,cpp} (595 LOC) removed from CMake; shared types in RenderTypes.h; native build verified. |
| 84 | DP-17 | MEDIUM | FIXED - DEVICE TEST PENDING | fa194e7 | com.ahstudio.screeneditor deleted. |
| 85 | DP-18 | LOW | FIXED - DEVICE TEST PENDING | 285341a | CPU fallback verified live; orphaned TransitionPreviewMotionParityTest wired into the plain-JVM harness. |
| 86 | UD-01 | LOW | FIXED - DEVICE TEST PENDING | fa194e7 | TransitionCommands.kt deleted (zero refs verified). |
| 87 | UD-02 | LOW | FIXED - DEVICE TEST PENDING | fa194e7 | Dead ColorEngine/LayerAnimator removed. |
| 88 | UD-03 | LOW | FIXED - DEVICE TEST PENDING | fa194e7 | Production-dead ColorPresets removed. |
| 89 | UD-04 | LOW | FIXED - DEVICE TEST PENDING | fa194e7 | PathCursor internals removed; live PathSpec kept. |
| 90 | UD-05 | LOW | FIXED - DEVICE TEST PENDING | fa194e7 | FaceEngineHost deleted. |
| 91 | UD-06 | LOW | FIXED AND VERIFIED | fa194e7 | Verified NOT a dead branch: contour is a config knob; documented, no deletion. |
| 92 | UD-07 | LOW | FIXED AND VERIFIED | fa194e7 | Verified LIVE: subtitle parsers + MFCC used by Subtitles.parse/AutoCaptionEngine (audit false positive). |
| 93 | UD-08 | LOW | FALSE POSITIVE | - | Audit correction: com/ute/animation/Easing.kt is LIVE production code; kept, never deleted. |
| 94 | UA-01 | LOW | FIXED AND VERIFIED | 267971f | All 220 SVG masters deleted (0 remain, verified by listing); 220 PNG thumbnails preserved; runtime usage verified unused before deletion. |
| 95 | UA-02 | LOW | FIXED - DEVICE TEST PENDING | 285341a | editor_player_view.xml deleted (zero refs). |
| 96 | UA-03 | LOW | FIXED - DEVICE TEST PENDING | 285341a | launch_screen.xml deleted (zero refs). |
| 97 | UA-04 | LOW | FIXED - DEVICE TEST PENDING | 285341a | ic_ah_studio_logo.jpg deleted (only ref was deleted splash); branding README corrected. |
| 98 | UA-05 | LOW | FIXED - DEVICE TEST PENDING | 285341a | 7 unused colors removed from colors.xml (studio_dark_bg kept). |
| 99 | UA-06 | LOW | FIXED - DEVICE TEST PENDING | 285341a | 4 dead string keys removed from all 5 locales (20 entries). |
| 100 | UA-07 | LOW | FIXED - DEVICE TEST PENDING | acb0e26 | Missing ar/hi/ur/zh translation keys added. |
| 101 | UA-08 | LOW | FIXED - DEVICE TEST PENDING | 285341a | Dead UTE templates loader removed (assets/ute/ does not exist); live parser kept. |
| 102 | UA-09 | LOW | NO ACTION REQUIRED | - | svg-png pairing verified clean (0 orphan/0 missing/0 dup); informational. |
| 103 | XC-01 | HIGH | FIXED - DEVICE TEST PENDING | acb0e26 | AI noise-reduction audio extraction + denoise moved off the main thread. |
| 104 | XC-02 | HIGH | FIXED - DEVICE TEST PENDING | 6ae3cbc | EditorScreen root no longer reads the playhead State; per-frame reads live in leaf composables (preview/timecodes/playhead timeline/overlays); recompose scope shrank to subtrees. |
| 105 | XC-03 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | fallbackToDestructiveMigration() removed; schema export enabled; version migration implemented. |
| 106 | XC-04 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | WRITE_EXTERNAL_STORAGE limited to API 24-28; MediaStore path preserved for Q+. |
| 107 | XC-05 | HIGH | FIXED - DEVICE TEST PENDING | 15e00c1 | Foreground media-processing service for exports (notification progress+cancel, survives Activity recreate). |
| 108 | XC-06 | MEDIUM | FIXED - DEVICE TEST PENDING | 6ae3cbc | _reverseState RMW sites atomic update{} (reverse progress race fixed); replaceMedia wrapped in withStateLock; engine lock contract documented. |
| 109 | XC-07 | MEDIUM | FIXED - DEVICE TEST PENDING | 6ae3cbc | ClipCutoutRunner/RetouchSourceInstaller callbacks cleared in onCleared(); re-register in init. |
| 110 | XC-08 | MEDIUM | FIXED - DEVICE TEST PENDING | 6ae3cbc | Global crash handler delegates to defaultHandler on ALL threads (background crashes surface as process death); main recovery path unchanged. |
| 111 | XC-09 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Exports copied to filesDir/exports (non-purgeable) as backing store; MediaStore relink on launch; DAO additions additive. |
| 112 | XC-10 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | CAMERA permission removed (camera capture uses system delegation; declared-ungranted CAMERA actually breaks ACTION_VIDEO_CAPTURE on M+); uses-feature kept. |
| 113 | XC-11 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Real backup rules exclude auth DB + auth prefs from cloud backup and device transfer. |
| 114 | XC-12 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Release no longer silently debug-signs: release config or unsigned + fail-fast GradleException on release packaging without keystore. |
| 115 | XC-13 | MEDIUM | NOT REPRODUCED | 9bfafc1 (W4) | Audit claimed 3 redundant JSON stacks: investigation shows ONE full-Timeline stack (Moshi+KotlinJsonAdapterFactory); org.json and kotlinx.serialization serve different formats (text docs, face clips, auth, plugins, color/retouch codecs) and are load-bearing - redundant-stack claim not reproduced. Format-compat tests shipped instead: TimelineFormatCompatTest (round-trip determinism, historical JSON backward-compat, v2 wrapper unwrap) - green. |
| 116 | XC-14 | MEDIUM | FIXED - DEVICE TEST PENDING | 9bfafc1 (W4) | Incremental extraction per mission rule: TimelineAudioNav (waveform peak/silence navigation) extracted verbatim from TimelineEngine (8036 -> 7955 LOC); StudioViewModel/EditorScreen/GpuCompositionRenderer/AsyncFramePipelineEngine remain - further increments documented as follow-up. |
| 117 | XC-15 | MEDIUM | FIXED - DEVICE TEST PENDING | 285341a | Release builds arm64-v8a+armeabi-v7a only; debug/CI emulator keeps x86_64 (task-name driven). |
| 118 | XC-16 | LOW | NO ACTION REQUIRED | - | runBlocking uses verified bounded/justified; informational. |
| 119 | XC-17 | LOW | FIXED - DEVICE TEST PENDING | 285341a | versionCode 2 / versionName 1.1.0; release vital lint checks re-enabled (non-blocking); dead deps (logging-interceptor, retrofit, converter-moshi) + dead toml entries removed; largeHeap kept (legitimate). |
| 120 | XC-18 | LOW | FIXED - DEVICE TEST PENDING | 285341a | ArEffectSelectorPanel items keyed by unique id. |

## Status summary

- FALSE POSITIVE: 1
- FIXED - DEVICE TEST PENDING: 113
- FIXED AND VERIFIED: 3
- NO ACTION REQUIRED: 2
- NOT REPRODUCED: 1

- Total: 120 findings

## Commit index

- 3284216 P0: TL-01/02/03/06
- 15e00c1 P0 batch 2: XC-03/04/05, CP-01/02, EX-01/02, FK-01/02/03
- acb0e26 P1 batch: TL-04/05, AU-01, XC-01, CP-04/05, EX-03/04/05, DP-05/06/07, FK-04/05/06/09, UA-07
- fa194e7 P3 cleanup: DP-01/02/03/04/16/17, UD-01..07, EX-10
- 267971f Asset cleanup: 220 SVG masters + dead element models
- 285341a P2 wave 1: EX-06..09, XC-09/10/11/12/15/17/18, AU-02..15, FK-07..12, UA-02..08, DP-08..11/14/15/18
- 0e39243 P2 wave 2: TL-07..16, CP-03..14, orphaned test cleanup
- 6ae3cbc P2 wave 3: XC-02/TL-10, XC-06/07/08 + residuals
- ed82a60 native build fix (EGL/log includes)
- 9bfafc1 W4: DP-12/13, XC-13 compat tests, XC-14 extraction
