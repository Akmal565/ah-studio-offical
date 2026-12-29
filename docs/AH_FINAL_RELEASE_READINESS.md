# AH FINAL RELEASE READINESS — AH Video Studio (2026-12-29)

## 1. Overall status

| Dimension | Verdict |
|---|---|
| All modules inventoried | ✅ 650 main Kotlin files / 3 subpackage roots / native cpp / 6 CI workflows / 4 asset groups |
| All 16 agents submitted findings | ✅ (see `AH_COMPLETE_CODEBASE_AUDIT.md` §2) |
| Critical & major bugs addressed or documented | ✅ 30 register entries: 1×P0 + 14×P1 fixed, 13×P2 fixed, rest documented with reasons |
| Fixes passed relevant tests | ✅ 2,737 JVM tests / 0 failures / 11 skips (12-chunk full suite); 21 new/updated regression tests |
| Build-breaking regressions | ✅ none (debug + release compile clean) |
| Existing functionality regression-tested | ✅ full suite green; all recently-fixed feature suites (effects-on-overlays, retouch serve policy, audio import, FGS, body effects) verified intact |
| Project builds successfully | ✅ `assembleRelease` signed build SUCCESS |
| Audit reports generated | ✅ 7 documents in `docs/` |

**Release blocker: none.** The app builds, the full JVM suite is green, and the push CI gate
(shader gate + lint + all-variant tests + signed release + `verify_release_apk.py`) is the
remaining automated verdict for the exact diff (see commit/push section of the delivery notes).

## 2. Remaining known defects (open, none blocking release)

| ID | Severity | Summary | Why not fixed here |
|---|---|---|---|
| Split does not split/carry attached EffectClips to the tail segment (head keeps the original window; a silent auto-repair then snaps disjoint windows) | P2 | Behavioural change in `TimelineSplitEngine` + evaluator + repair pass; needs a designed window-semantic (intersect vs copy) and dedicated tests | Deferred with a concrete design note |
| `TimelineEvaluator` scopes targeted non-body effects to the HOST window, ignoring the effect row's own window (moving/trimming an effect row is a visual no-op; body effects honour theirs) | P2 | Changing the rule would alter shipped behaviour that a pinned test currently enshrines | Needs a product decision (intersect vs make rows non-movable) |
| Overlay FBO pools capped by count, not bytes (~600 MB GPU worst case at 1080p) | P2 | Byte-budgeting changes render allocation strategy | PERF-09 recommendation |
| Compositor rebuilt per mode flip; `detachSurface()` blocks up to 500 ms on Main | P2 | Instance pooling changes GL lifecycle ownership | PERF-07 recommendation |
| Effect-streaming for mono/44.1 kHz audio runs as a whole-clip bake (correct output, not streamed; > ~5 min audio bakes can hit the muxer backpressure abort) | P2 | Root fix re-rates the chain session and rewrites frame math pinned by the bit-parity harness | AH-01 residual; design note in register |
| Audio-only projects cannot export (deliberate validator policy with an honest message) | P2 | Allowing audio-only MP4 muxing touches the validation gate | Product decision |
| VP9/WebM plan writes WebM bytes into a `.mp4`-named file (latent: no UI exposes VP9) | P2 | Fix = propagate container out of the pipeline; latent until codec chips ship | Pre-exposure fix listed |
| Verified export is deleted when the Q+ gallery save fails (storage full) | P2 | Fix = keep file + honest notice path | Small, safe follow-up |
| POST_NOTIFICATIONS never requested (API 33+ export notification suppressed) | P2 | Runtime permission flow addition | SEC-03 |
| Timeline mute-icon desync (main-track + audio-lane buttons read dead/wrong state) | P2 UI | UI-state wiring change; mission kept UI design untouched | Follow-up with the panel recomposition work |
| Transition drag dead-end banner; Draw tool unreachable; main-track reorder UI unreachable; unwired grid/safe-area toggles | P2/P3 UI | Wiring decisions are product calls (implement vs remove) | Documented, not silently deleted |
| `FaceIdentityTracker` fixed-size slot gate; `MIN_REAL_MESH_POINTS` admits zero-filled vertex holes; `analyzeSuspending` lacks a timeout; `MultiFaceTracker` trackingId hard-lock | P3 | Detection-quality changes need device validation | Follow-up |
| Legacy Voice-Changer preview bake decodes whole clip; resampler is linear-interp; loudness ceiling parity > 2.0 | P3 | PERF-13 / quality items | Follow-up |
| Text: RTL tracking disabled; 3D-bounds projection mismatch; quadratic pinch-scale (enshrined by test); long single-line manual text never wraps | P3 | Interaction/UX decisions | Follow-up |
| Colour: pro-engine keyframes wired but dead (no reader/UI); CPU fallback unwired; secondaries CPU/GPU divergence; WhiteBalance cache key; canvas/thumbnail third math | P2/P3 | Engine-completion work | Follow-up |
| Proxy playback machinery never invoked (600 LOC); subtitle import unreachable; custom-template management dead; `AIToolsService` dead | P3 | Wire-or-delete product decisions | Cleanup backlog |
| Layering: 4 engine→ui imports, domain→ui import, engine package cycle, caption package/dir mismatch (32 files), god-object ViewModel | P2 (arch debt) | Mechanical moves; deferred to keep this diff behaviour-focused | Cleanup backlog |

## 3. Known limitations (documented honestly, not bugs)

- **Ear tools do not exist**: the 468-point face mesh carries no ear landmarks; a master-prompt
  "ear adjustment" item was not implementable and is NOT faked (consistent with
  `FakeAiToolsRemovedTest`).
- Sticker/shape/text layers are not effect targets; programmatic ambient effects apply to the
  full frame; overlay-video export logs-and-drops on single-frame decode failure (pre-existing,
  documented).
- Pose-canvas body effects are main-track only (now enforced by an honest commit guard — AH-10).
- Per-region retouch mask channels (tex4/tex5), hair-tool mask, brush radius-axis bug: recorded
  as out-of-scope for this audit round.
- Warp/mask stage ordering redesign: deferred (ordering itself verified correct; stacking of two
  warp stores is the open item).
- Instrumented/device verification of this exact diff runs in CI (emulator suite is a manual/PR
  gate, not a push gate) — see `AH_TEST_RESULTS.md` §5.

## 4. Artifact & CI

- Signed release APK: `app/build/outputs/apk/release/` (this sandbox's artifact is the local
  equivalent of CI's `verify_release_apk.py`-verified output; sha256 recorded in the delivery
  notes).
- Push CI run for this mission's commit will produce run #65+; gate contents per
  `AH_TEST_RESULTS.md` §3.

## 5. Final recommendations (ordered)

1. Promote a fast device smoke subset (FGS + ExportValidator + one chroma export) onto the push
   gate (Agent 16 gap #3).
2. Ship the timeline follow-ups (split-carries-effect-rows, effect-window semantics, mute-icon
   wiring) — highest user-visible value remaining.
3. Execute the cleanup backlog as one standalone hygiene commit (dead code, 2 unused deps,
   node_modules out of git, caption package move, layering moves).
4. Security hardening pass: POST_NOTIFICATIONS request, token→Keystore, idToken persistence,
   KDF upgrade (SEC-03…SEC-06).
5. Continue the XC-14 StudioViewModel extraction; adopt one ordering helper and one decode
   helper.
