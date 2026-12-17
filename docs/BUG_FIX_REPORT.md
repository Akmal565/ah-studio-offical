# AH VIDEO STUDIO — BUG FIX REPORT

**Mission:** Complete Bug Fixing, Stability & Optimization (12 Phases)
**Audit reference:** AH-Studio-Full-Audit-Report.pdf (15 December 2026, 10-agent audit, 120 findings)
**Report date:** 16 December 2026
**Scope of source analyzed:** 687 Kotlin files / ~190k LOC main + 21 C++ files + 457 assets

---

## 1. Executive summary

All 120 audit findings have been individually investigated against the current source. 118 received a
code-level disposition (fix / verified-no-action / false-positive), 2 remain honestly open with reasons
(see §5). No finding was marked fixed without evidence. No feature was removed, no UI was redesigned,
no test assertion was weakened, and no fake/mock/placeholder code was introduced at any point.

| Disposition | Count |
|---|---|
| FIXED — DEVICE TEST PENDING | 113 |
| FIXED AND VERIFIED (verified by executed checks in this sandbox) | 3 |
| NOT REPRODUCED (with evidence) | 1 |
| FALSE POSITIVE (audit correction) | 1 |
| NO ACTION REQUIRED | 2 |
| **Total** | **120** |

Per-finding status, root cause and fix summary: see [AUDIT_FINDINGS_TRACKER.md](AUDIT_FINDINGS_TRACKER.md).

**Net source change across the mission:** 441 files changed, +6,570 / −9,877 lines; 292 files deleted
(all verified unused or fake before deletion); 20 files added (fixes + new tests).

---

## 2. Phase-by-phase summary

### Phase 1 — Data safety (TL-01/02/03/06, XC-03)
- **TL-01 (P0):** switching projects no longer inherits the previous project's undo/redo history;
  selection and playhead reset; autosave is bound to the project identity (no cross-project autosave corruption).
- **TL-02/TL-06 (P0):** shape clips are included in delete / ripple / multi-select / copy / paste /
  duplicate / move / track-change / undo / save, preserving their transforms and keyframes.
- **TL-03 (P0):** one centralized selection source of truth — the select-B-delete-A class of bugs is closed.
- **XC-03 (P0):** `fallbackToDestructiveMigration()` removed from AppDatabase; Room schema export enabled
  (`app/schemas/.../3.json` checked in); version migration implemented with `DatabaseMigrationTest`.

### Phase 2 — Auto captions (CP-01..CP-14)
- **CP-01 (P0, the "93 % auto-close"):** both caption entry points now route through the ViewModel-owned
  pipeline; closing the tool panel, back gesture or Activity recreation no longer silently cancels a run.
  Only an explicit Cancel or project teardown cancels. 100 % is reached only after captions are generated,
  processed and applied to the timeline — no artificial jumps.
- **CP-02 (P0):** single-run atomic guard; double-tap cannot start a second Whisper run; the native mutex
  does not queue duplicate tasks; cancel safely terminates the native worker.
- **CP-04/CP-05:** the last-slice slowdown is addressed where it was addressable (faster tail-creep tau,
  honest "Finishing last audio section…" / "Re-checking audio section…" stage labels instead of a fake
  percentage creep).
- **CP-03:** the progress rail is monotonic (high-water clamp; post-processing stages remapped ≥ 0.996);
  the ring can no longer jump backwards from 0.995 to 0.96.
- **CP-06:** caption panel state survives rotation / dark-mode toggle (`rememberSaveable`, clip re-derived
  by id — non-Parcelable models are never stored in the Bundle).
- **CP-07 (junk words):** `WhisperArtifactFilter` now strips edge-glued markers ("[Music] hey guys" →
  "hey guys"), detects single-token repetition hallucinations (VAD-gated) and classic short hallucinations.
  All rules remain VAD-gated so real Urdu / Roman Urdu / English survives; karaoke word timings of
  surviving words are untouched. The mixed-segment test was strengthened (asserts the cleaned text).
- **CP-08:** silence warning is an info notice, never a red error on a successful run.
- **CP-09:** Gemini translation has a bounded 30 s timeout; on timeout captions complete in the spoken
  language with an honest notice (no hang at 95 %).
- **CP-10:** terminal latch kills stale rail emissions (no 99.5 % flicker after completion).
- **CP-11:** `optimalWhisperThreads` is a real per-core frequency probe (big-tier budget, clamp 2..4);
  8+ core devices no longer schedule a 5th thread onto a LITTLE core.
- **CP-12:** crash-report breadcrumbs are written from a bounded background queue (inference thread never
  blocks on disk I/O; overflow honestly counted).
- **CP-13:** RecognitionCache is LRU-bounded (32) with a 7-day TTL.
- **CP-14:** `CaptionGenerationState.Failed` is emitted (and the exception still propagates — no suppression).

### Phase 3 — Export engine (EX-01..EX-10, XC-05, XC-09, XC-04)
- **EX-01/EX-04:** verification is bounded; a verify timeout is no longer misreported as corruption and
  never deletes a fully muxed MP4.
- **EX-02 (P0):** the full-mix PCM buffer is replaced by a chunked/backpressured audio path — long videos
  no longer spike RAM; disk-space check + temp cleanup.
- **XC-05 (P0):** exports run in a foreground media-processing service (notification with progress and
  cancel; survives Activity recreation).
- **XC-04 (P0):** gallery save path for Android 7–9 (`WRITE_EXTERNAL_STORAGE` limited to API 24–28) while
  MediaStore remains the Q+ path.
- **EX-03:** compositor fallback is driven by the concrete failure kind (only ALL_FRAMES_BLACK downgrades).
- **EX-05:** the video encoder has its own liveness clock (ENCODER_STALLED is real evidence, not a guess).
- **EX-06:** AAC/Opus encoder priming (~21 ms) is compensated from the measured first output PTS — decoded
  audio no longer starts ~21 ms after video. Encoders that already align are untouched.
- **EX-07:** the native texture-bind cache is keyed on (texture id, target); OES↔2D reuse can no longer
  sample the wrong texture; the effect-pass bind now updates the cache (was a live wrong-texture hole).
- **EX-08:** timed-out bounded stages release their codec/muxer via an abandonment reaper; the leak counter
  is honest; ≥ 3 unreleasable abandons fail the export fast with an honest message.
- **EX-09:** the export sheet discloses the real resolved codec and aligned resolution (same inspect call
  the engine uses); the VM owns a codec-profile setter. No invented UI.
- **EX-10/DP-16:** the dead native engine twin is out of the build; shared types live in `RenderTypes.h`.
- **XC-09:** exports are backed by `filesDir/exports` (non-purgeable) instead of cacheDir; the library
  relinks to surviving MediaStore entries on launch; DAO additions are additive (no schema change).

### Phase 4 — Timeline (TL-04/05, TL-07..TL-16)
- **TL-04:** Reverse Restore keeps the exact original source window (`reverseSourceStart/EndMs` persisted);
  a 10 s trimmed clip no longer restores as a 30 s full-file window.
- **TL-05:** duplicate/paste ripple the packed main track (RIPPLE insert policy) — no main-track overlap
  or double-mixed audio.
- **TL-07:** reversed audio clips map the playhead backwards through their source window in preview AND
  composition (one shared mapping, one rounding convention) — covered by `TimelineSpeedInvariantTest`.
- **TL-08:** the 200 ms duration floor recomputes speed; the speed/duration/source invariant always holds.
- **TL-09:** freeze-frame insertion ripples companion tracks (same policy as TL-05).
- **TL-11:** one trim = one undo transaction (a single Undo restores the exact pre-trim state — tested).
- **TL-12:** undo entries store one snapshot instead of two (after-state reconstructed on undo).
- **TL-13:** slow trim drags flush their accumulated residual instead of being dropped.
- **TL-14:** selection is validated before history is recorded in all four selection-based actions.
- **TL-15:** sub-actions finalized during a gesture transaction are chained into history.
- **TL-16:** MultiTrackTimeline renders only the visible window (padded viewport culling); visuals identical.

### Phase 5 — Audio DSP (AU-01..AU-15)
Root-cause fixes across the DSP chain: RBJ shelf-alpha correction (AU-02, incl. K-weighting shelf used by
the loudness meter), spectral zero-prep first window (AU-03, kills the ~8 ms fade-in), WSOLA initial grain
from a zero-padded ring (AU-04), duration-preserving legacy voice effects (AU-05), recorder session
robustness (AU-06/08/09), reverb channel average (AU-07), bit-depth consistency (AU-10), live limiter
ceiling (AU-11), preview/export latency parity (AU-12), audition gain parity (AU-13), legacy noise-gate
hysteresis+hold (AU-14), WAV parser hardening against malformed headers/short reads/8-bit (AU-15).

### Phase 6 — Fake / dummy features (FK-01..FK-12)
Every fake was either wired to real behaviour (FK-01 theme, FK-02 autosave, FK-03 notifications) or
removed/reworded honestly with zero-consumer verification: fake hardware diagnostics panel (FK-04/09),
"sync" claim (FK-05), fake YouTube auto-link that stored an ID token as an upload access token (FK-06),
seeded-random waveform for synthetic URIs (FK-07), "Speech to Song" naming (FK-08 — renamed Voice FX
Presets, effects unchanged), dead settings fields (FK-10), dead PRO badge (FK-11), roadmap promises for
non-existent gates (FK-12). No backend or OAuth was invented; product-level gaps are listed in §5.

### Phase 7 — Performance / threading (XC-01/02/06/07/08, TL-10, XC-13/14)
- **XC-01:** AI noise-reduction extraction + denoise off the main thread.
- **XC-02 + TL-10:** the 4,000-line EditorScreen no longer recomposes per millisecond during playback —
  the playhead State is read only in the leaf composables that render it; recomposition scope shrank from
  the whole screen to the preview/timeline subtrees. Visuals and update cadence unchanged.
- **XC-06:** the reverse-progress read-modify-write race is fixed with atomic `update{}`; `replaceMedia`
  (invoked from a Default-dispatcher coroutine) is under the state lock; the engine's lock contract is
  documented. ~83 remaining main-only `_timeline` write sites are documented as latent (not active) races
  with a concrete follow-up plan — deliberately not mechanically rewritten in one pass.
- **XC-07:** process-singleton callbacks (ClipCutoutRunner, RetouchSourceInstaller) are cleared in
  `onCleared()`; the ClipMeshTracker `uriFor` retention is documented as follow-up.
- **XC-08:** the global crash handler no longer swallows background-thread crashes — every uncaught
  exception is persisted then delegated to the platform handler (real process death); the known
  native-death recovery path is unchanged.
- **XC-13:** see §4 (NOT REPRODUCED as stated; format-compat tests shipped).
- **XC-14:** incremental per the mission rule — `TimelineAudioNav` extracted verbatim (TimelineEngine
  8,036 → 7,955 LOC); the remaining split points are documented in RELEASE_READINESS.md.

### Phase 8 — Duplicate code (DP-01..DP-18)
Dead duplicate engines/packages deleted (DP-01/02/03/04/16/17 — 292 files deleted across the mission, all
zero-reference verified before deletion, native build verified after). Shared primitives extracted with
per-site visuals preserved: FaceBeautyStage shader status (DP-05), RetouchFingerprint (DP-06), exact bezier
solver (DP-07), FBO pool (DP-08), StudioSliderRow (DP-09, 9 sites), PresetCard (DP-10, 9 sites),
TimelineFrameMath formatters (DP-11), GlslNoiseLib shared GLSL (DP-14 — 5 shader strings, 9 call sites,
shader parity verifier extended: 1,163 checks green), body-deform single engine (DP-15), StartNewProject
launcher (DP-12), central studio palette (DP-13 — drifted values reconciled honestly, intentional
palettes kept as named tokens), transition parity test wired (DP-18).
`com/ute/animation/Easing.kt` was verified LIVE and protected (UD-08) — never deleted.

### Phase 9 — Unused code / assets (UD-01..08, UA-01..09)
All UD deletions were zero-reference verified (Kotlin + JNI + C++ + reflection string searches).
UA-01: all 220 SVG masters removed (verified unused at runtime); the 220 working PNG thumbnails and all
fonts/LUTs/text templates are untouched. Unused layout/splash/logo/colors/strings deleted (UA-02..06);
dead UTE loader removed (UA-08); missing Urdu/Arabic/Hindi/Chinese keys added (UA-07).

### Phase 10 — Security / build (XC-10..XC-12, XC-15..XC-18)
CAMERA permission removed (capture uses system delegation; a declared-ungranted CAMERA actually breaks
`ACTION_VIDEO_CAPTURE` on M+) (XC-10); backup rules now exclude the auth DB and auth prefs from cloud
backup and device transfer (XC-11); release builds no longer silently debug-sign — they fail fast without
a keystore (XC-12); release ABIs are arm-only, debug/CI keeps x86_64 (XC-15); version 1.1.0 (2), release
vital lint re-enabled, dead dependencies and TOML entries removed, 16 KB page-size compatibility kept
(XC-17); AR panel stable keys (XC-18).

### Phase 11 — Regression testing
See [TEST_RESULTS.md](TEST_RESULTS.md). Everything that could be executed in this sandbox was executed;
everything else is marked NOT RUN with the reason. No test result is invented.

### Phase 12 — Final audit deliverables
This report + AUDIT_FINDINGS_TRACKER.md + TEST_RESULTS.md + PERFORMANCE_BEFORE_AFTER.md +
REMOVED_CODE_AND_ASSETS.md + RELEASE_READINESS.md + updated source (committed, per-batch commits) +
debug APK.

---

## 3. Verification evidence (executed in this sandbox)

| Check | Result |
|---|---|
| `:app:compileDebugKotlin` (every batch) | BUILD SUCCESSFUL (final state) |
| `:app:assembleDebug` (full APK incl. native C++/CMake, all 3 ABIs) | BUILD SUCCESSFUL — app-debug.apk (148,892,376 bytes; sha256 `4913bc59…316e8`) |
| `:app:testDebugUnitTest` targeted: TimelineFormatCompatTest, TimelineSpeedInvariantTest, WhisperArtifactFilterTest, TimelineActionManagerTest, ExpressionTest | BUILD SUCCESSFUL (tests executed, 0 failures) |
| Native shader parity verifier (`verify_effect_shaders.py`) | 1,163 checks, 0 failures |
| Dead-package verifier (`check_dead_packages.py`) | exit 0 |
| Full unit-test suite (rerun 17 Dec 2026 after sandbox recycle) | 2,638 tests / 0 failures / 10 intentional native-gated skips across 8 chunks — see TEST_RESULTS.md |
| Robolectric instrumentation on a device/emulator | NOT RUN (no device in sandbox) |

---

## 4. Findings that were NOT reproduced / corrected (honesty notes)

- **UD-08 — FALSE POSITIVE:** an audit agent claimed `com/ute/animation/Easing.kt` was dead. Dependency
  closure proved it is live production code. It was kept and protected; the mission brief's warning was honoured.
- **UD-06/UD-07 — verified live:** the "dead" face-contour branch is a config knob and the subtitle
  parsers/MFCC are used by `Subtitles.parse` / `AutoCaptionEngine`. Nothing was deleted.
- **XC-13 — NOT REPRODUCED (as stated):** the audit claimed three redundant JSON stacks. Investigation
  found exactly one full-Timeline stack (Moshi + KotlinJsonAdapterFactory). org.json and
  kotlinx.serialization serve different, load-bearing formats (text documents, face-effect clips, auth,
  plugins, colour/retouch codecs). Deleting them would change behaviour, so consolidation was withheld.
  Instead the Timeline format is now pinned by `TimelineFormatCompatTest` (round-trip determinism,
  historical-JSON backward compatibility, v2-wrapper unwrap) — green.
- **XC-10 — audit correction:** the audit said "zero camera code"; in fact a working Record-with-Camera
  button exists via `ACTION_VIDEO_CAPTURE`. The permission removal was done the correct way (delegation
  does not need the permission; keeping it declared-but-ungranted caused SecurityException).

---

## 5. Remaining blockers, product decisions and device-test requirements

**Open items (2 of 120)**
1. **XC-11 (partial):** tokens are excluded from backup, but they remain plaintext at rest in Room.
   At-rest encryption (EncryptedSharedPreferences / SQLCipher) is a schema-touching migration and was
   deliberately not rushed in this stability mission.
2. **XC-14 (incremental):** one extraction shipped; TimelineEngine (~7.9k), StudioViewModel (~6.7k),
   EditorScreen (~4.1k) still large. The ~83 main-only `_timeline` write sites should be wrapped in
   `withStateLock` in follow-up passes (lock-hold analysis per site), plus the ClipMeshTracker `uriFor`
   rebind hook.

**Product decisions for the owner (not inventions)**
- Cloud sync / Google / YouTube upload need real backends + OAuth consent — currently absent, so the fake
  UI was removed instead of being simulated.
- PRO tier / creator perks need a real tier system before any badge/gating UI returns.
- VP9/WebM alpha exports are engine-internal only (no UI selector); exposing them is a product choice.

**Device test requirements (physical or emulator; cannot be executed in this sandbox)**
- Auto captions end-to-end on a mid-range phone (progress monotonicity to real 100 %, no panel-close
  cancellation, no junk words, translation timeout path).
- Export end-to-end on low-RAM device with a 5+ minute 1080p timeline (RAM profile, no verify-stage stall,
  notification + cancel, backgrounding survival).
- Android 7–9 gallery save; Android 10+ MediaStore relink after cache clear.
- Project-switch + undo/redo fuzzing; reversed-clip audio sync in preview vs export.
- Rotation/state-restore in the caption panel and editor tool panels.
- Low-storage export abort path and crash-recovery session restore.

---

## 6. Post-mission field report (17 Dec 2026): effect applied → black playback preview

**User report:** applying an Effects-tool effect to a video turns the playback preview black; setting
the effect back to None brings the video back on the preview screen.

**Reproduction path in the code:** an Effects-tool effect (draft or committed) is rendered ONLY by the
GPU compositor (`PreviewCoveragePolicy` routes effect clips / tracked regions to it), so the first
effect tap switches the preview from the player path to the compositor. Inside the compositor's
post-process pass (`GpuCompositionRenderer.render`) each effect shader runs into a freshly CLEARED
output FBO, and the pass adopted that FBO's texture unconditionally. When the effect draw failed for
any reason (the effect shader program did not compile on the device, or the draw raised a GL error),
the composed picture was replaced by the cleared black texture — while the frame still counted as
"presented" (the compositor's stats kept advancing), so EVERY watchdog (activation probe, playback
stall watch) stayed silent and the preview stayed black for as long as any effect was active. Setting
None removed the effect clips, the compositor deactivated, and the player path showed the video again
— exactly the reported on/off pattern. The export pipeline had a black-frame guard for this defect
class; the live preview's effect pass never got one.

**Fix (root cause, no suppression):**
1. `applyEffect` now returns whether the effect quad was actually drawn (program exists AND the draw
   raised no GL error). A failed pass keeps the COMPOSED frame — the same honest identity fallback
   the player path uses (`Media3EffectPipeline.FALLBACK_IDENTITY`) — instead of swapping in black.
2. The ping-pong bookkeeping never draws into the texture the pass reads (GL feedback-loop guard),
   and the output slot advances on every pass so a failed output FBO is never reused as-is.
3. The skip is recorded in `RenderReport.effectPassFailure` (+ `describe()`), once-per-type logged,
   so the export validator and preview diagnostics can tell "effect draw failed" apart from a clean
   frame. The stale initGl log ("output will be black") now states the real behaviour.
4. `PreviewCompositor.renderFrame` refuses to present on a renderer whose mandatory shader programs
   did not compile (`glProgramsReady`, the same contract the thumbnail pipeline enforces): not
   presenting lets the engine's activation watchdog fall back to the player path and the bounded
   self-retry rebuild the GL session, instead of presenting identity frames forever with the failure
   hidden.
5. Drift guards: `verify_black_frame_recovery.py` gained a "the live preview's effect pass never
   swaps a black output for the composed frame" section (11 checks); two pre-existing stale checks
   in `verify_export_orientation.py` (exact-string drift from the crop tool's `includeCropDrafts`
   parameter) were repaired; new JVM test `RenderReportEffectPassContractTest` pins the report
   contract.

**Executed verification (sandbox, 17 Dec 2026):** `:app:compileDebugKotlin` + `:app:assembleDebug`
green; targeted JVM suite `com.example.engine.preview.*` + `com.example.engine.composition.*` +
`ExportBlackFrameGuardTest` = 209 tests / 0 failures; `RenderReportEffectPassContractTest` 4/4;
`MasterEffectRegistryTest` 13/13; static verifiers all green (effect shaders 1,163 / render contract
52 / shader parity 56 / sampler contract 37 / texture units 60 / black-frame recovery 71 /
export orientation 132 — 0 failures each). Device confirmation of the visual fix remains
device-test-pending.
