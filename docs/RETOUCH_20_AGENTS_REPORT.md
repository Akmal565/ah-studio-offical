# RETOUCH 20 AGENTS REPORT

**Mission:** 20-agent Retouch audit & repair, 28 Dec 2026. All twenty agents performed
read-only deep audits with file:line evidence BEFORE any code was written; the integrator
implemented the QA-lead's consolidated plan; Agent 20's plan was verified against source and
the full suite. Findings below are condensed to each agent's verified conclusions (full
file:line detail lives in the audit working notes and the code comments of every fix).

---

**Agent 1 — Retouch Architecture Auditor.** Mapped the complete chain preset-tap →
`StudioViewModel.applySkinPreset` → `SkinLookPresets/RetouchPresets` → `RetouchStateCodec` →
`RetouchEngineHost` → `RetouchStage` (the ONE shared evaluation for preview+export) →
`SkinRetouchEngine` → `RetouchMaskBaker` → `SKIN_FS`. Identified the duplicated systems: two
skin smoothers (`RetouchStage` vs legacy `FaceBeautyStage`), two face-tracking stacks, two skin
preset catalogs that ADD together. Root-cause candidates for both critical bugs (ranked,
later verified): LF-layer chroma re-adding (BUG-A) and the 400ms stale-mesh hold (BUG-B).

**Agent 2 — Skin Retouch Engine Specialist.** PROVED the flood: `hfRe = ... + localChroma*w`
while `lf = blurL` already carries that chroma → chroma ×(1+w), all 18 presets toneEven>0
(×1.11…×1.45). Quantified uSmooth stacking (manual+look → 1.0; ×master → 2.0 = pure blur).
Verified the CPU/canvas path has no retouch code (defect is GPU-only) and that blend/alpha and
fallback-mask hypotheses were NOT causes. Proposed the replace-semantics fix + fine floor +
clamps — implemented as specified (shader + both mirrors).

**Agent 3 — Face Detection Specialist.** Verified the engine actually driving retouch is ML Kit
FaceMesh 468 (`AdvancedHumanAnalysis`, FACES_ONLY per clip) with the box detector
(`MlKitFaceDetector` → `FaceTrackingEngine`) as fallback; version guard pinned ≥16.0.0-beta3.
Found: mesh confidence hardcoded 1.0; box fallback (800ms hold) flip-flops with real meshes at
play start; motion-keyframe synthetic boxes can feed retouch fallbacks; no euler/lighting gates.
Confirmed detection can never synthesize a full-frame mask (BUG-A's detector-side flood vector
is the identity-affine/labels path, handled by Agents 5/9).

**Agent 4 — Face Landmark Tracking Specialist.** Verified the 468-pt mesh, region labeling
(ML Kit subgroups + positional bands), and the coordinate chain (upright normalized → bake →
row-flip → inverse affine). KEY finding: `assignTrack`'s 0.35-PIXEL gate kills detector-level
smoothing (BUG-B #2) — fixed. Also documented: eye L/R split by global x-mid breaks on roll;
nose region = bridge strip only; jaw = band not contour; no ear labels; mask baked pre-warp /
sampled post-warp (deferred with design).

**Agent 5 — Skin Segmentation Specialist.** Mapped the mask bake (all-triangle foundation,
feature carve-outs 1-3px dilation, forehead arch, 3-pass feather). Ranked BUG-A mask causes:
(1) empty feature subgroups on degraded meshes → hole-less mask — FIXED at the real-ML boundary
this round; (2) box-fallback breadth (bounded, never full-frame); (3) aspect/stretch (LOW);
(4) brush masks (consistent affine); (5) channel mixups ruled out. Verified the eye/brow/lip
carve-outs are correct on healthy labels (leak==0 tests).

**Agent 6 — Eye Retouch Specialist.** Audited all 13 eye tools: 11 working, `eye_symmetry`
sign-inverted + flip-side mismatch, `size`/`eye_shape` roll-fragile; sclera masks lag ≤0.004
normalized behind per-frame iris discs; no blink gating; no dead/placeholder eye presets.
Fixes deferred with designs (BUG register L5); L/R mask swap ruled out.

**Agent 7 — Ear Retouch Specialist.** Exhaustive inventory: NO ear tool exists (no catalog
entry, no region, no engine); ML Kit 468 has no ear geometry; box detector provides at most one
point per ear (LOBE branch dead). Earring sticker presets + `FaceAnchor` ear anchors are
unreferenced dead code. Conclusion adopted: "ear presets follow detected ear regions" is
unsatisfiable with the current landmark source — DOCUMENTED LIMITATION, not invented.

**Agent 8 — Face Region Separation Specialist.** Built the full TOOL→REGION matrix (~110
tools): skin = whole-face union (by design), sculpt = geometric warps, eyes/lips/teeth = carved
channels, makeup = support channels, lighting face-gated = foundation (features NOT carved —
bleed documented), hair = brush-only. Found the under-eye band overreach, lid disc geometry,
the 16-op warp `prioritize()` silent drop, and the missing per-region channels (L2).

**Agent 9 — Mask Generation Specialist.** Audited raster→feather→upload→sample: 256²
normalized-space masks, mask-space box feather, shader ramp `smoothstep(0.14..0.76±feather)`.
BUG-A contributions: uniform mask interior at 1.0 + constant additive vectors = full-strength
tone to the rim (the painted look), forehead arch hairline bleed (deferred, L3-class), under-eye
band overreach. BUG-B: the staleness stack + GL-thread rebakes. Brush radius axis bug (L7).

**Agent 10 — Real-Time Face Tracking Specialist.** Produced the tracking-loop map (clock →
vsync loop → decode → stage → tracker → worker → cache → serve). Ranked BUG-B: (1) stage
consumes LATEST regardless of timestamp (dominant); (2) warm-grid degeneration on >48s clips;
(3) decode-deadline PTS gap (minor); (4) seek invalidation dead; (5) 40ms bucket mismatch
(sub-frame). Proposed the age-decay + prefetch + seek-invalidation + PTS-feedback set — age
decay and prefetch implemented this round; PTS plumbing designed (freeze/reverse caveats).

**Agent 11 — Temporal Stability Specialist.** Verified and refined: the units bug (refined:
the churn victim is the detector-internal centroid smoother; `faceKey` slots are normalized and
stable), stage EMA default-off + per-instance history (preview/export divergence), hold windows
confirmed, re-bake boundary-straddling confirmed as the flicker mechanism. Designed the
motion-adaptive alpha (deferred), default-ON (implemented), bake hysteresis (deferred),
slot stickiness (deferred). Acceptance metrics defined (jitter RMS, ≤1 frame lag).

**Agent 12 — Facial Animation Specialist.** Confirmed warp→mask ordering defect (quantified
20-60px at master 1); blink gating absent (iris radius floored, dark_circle lifts the closed
lid); per-channel re-derivation audit (all masks re-derive per frame under motion — no static
masks); roll robustness (X-only splits). Fix plan (retouch-then-warp ordering, blink proxy,
oriented bands) — deferred with cost analysis (L3/L5).

**Agent 13 — Preset Accuracy Specialist.** Full inventory: 9 categories, ~110 tools + 18 skin
looks — every tool wired to a rendered plan (RetouchCompletenessTest pins all); NO
broken/placeholder presets. Found: dual-skin-catalog stacking (FIXED), master>1 hazards
(FIXED), relight_3d double-contribution (L10), cleanup intensity shared knob (L6), dead
`RetouchSession`/`RetouchHistory` (L10), master-prompt example mapping (Ear = does not exist —
honest). Master Strength clamp policy implemented as specified.

**Agent 14 — GPU/OpenGL Rendering Specialist.** Audited all retouch passes: FBO formats,
ping-pong correctness (no reachable feedback loop via drawPass), sampler/unit map (no
collisions), mask affine derivation per rotation/mirror/crop (algebra verified; identity
fallback NOT a realistic flood vector — refuted Agent 5's candidate), shader hygiene
(clamps/div-guards present; BEAUTY zero-work gate missing; LIGHT normalize guard), found the
warp-pass FBO gap (latent), export pixelDiff FBO churn, and the stale-frame adoption class
(no post-draw gate — documented). Fixes: rendersSkin sign (implemented); others deferred.

**Agent 15 — Playback Pipeline Specialist.** Verified the parameter path (no draft split —
preview always renders committed params; mid-playback edits take effect next frame), the
stale-frame audit (nothing keys output by timelinePosMs — staleness lives only in the mesh
tracker), the playback-mode matrix (play/pause/seek/scrub/speed/reverse/step with missing
hooks), replay/loop audit. Located the exact BUG-B fix call sites (prefetch in renderFrame,
seek wiring in seekTo/stopScrubbing) — implemented as specified.

**Agent 16 — Export Pipeline Specialist.** Verified export parity is structural (same plan
builder, same renderer, prewarmed exact timestamps, blocking contract). Defects found: temporal
smoother chain vs preview re-seeding divergence (deferred — serve-time decay makes both paths
decay identically this round), 400/500ms hold asymmetry, 4K mask softening (L11), silent
`approximate_box`/`no_source` exports (L9), prewarm budget limits on long/multi-clip exports.
Verification plan for exported-frame mesh age documented.

**Agent 17 — Multi-Face Tracking Specialist.** Mapped face identity (area-sorted cap 4,
centroid slots 0.20 gate, 10s TTL, face chips UI, FACE_ALL binding) and found: state-bleed on
10s slot reuse by a NEW person, greedy-largest-first crossing swaps, preview/export identity
parity risk (first-analyzed frame assigns face_1), fallback key-space collision. Fixes
designed (size/velocity gates, anchor persistence, alias hysteresis) — deferred (L8); cap
unification implemented (B6).

**Agent 18 — Performance Optimization Specialist.** Cost model: 5-7 fullscreen + 2-4 half-res
GL passes per frame; GL-thread mask bake +5-15ms CPU + 4 uploads during motion (the single
biggest frame-time contributor — 20-40ms total vs 33ms budget = the dropped frames); mesh LRU
≈18KB/face × 20k entries; bitmap leak in `FaceTrackingEngine.detectRaw`; allocation sites
listed. Ranked candidates: async bake (P0, deferred by QA for blast radius), identity skips,
LF reuse, LRU budget, bitmap recycle, stack sharing (P2) — all documented in the performance
report with designs.

**Agent 19 — Regression & Automated Testing Specialist.** Mapped 25+ test classes and the
mirror contracts (SkinRetouchReference ↔ SKIN_FS lockstep; skin_look_reference.py;
skin_pipeline_audit.py; skin_mask_reference.py; stale mask_scale_probe.py flagged). Identified
the BUG-A gaps (no flat-frame flood test — the flood was INVISIBLE to the calibrated suite
because the fixture's noise masked it and the blotch assertion measured the flood itself) and
BUG-B gaps (no age/hold half-open pins). Proposed 8 tests — implemented: RetouchServePolicyTest,
SkinUniformClampTest, flat-frame flood + over-correction guard, degraded-label gate,
tone_even re-baseline with justification.

**Agent 20 — Independent QA & Integration Lead.** Spot-verified all wave-1 claims against
source; produced the integrated B1/B2/B3 plan; RESOLVED CONFLICTS (decay at serve layer, not
buildPlan; warp/mask reordering deferred vs Agent 4's request — GL-thread redesign rejected;
hold-window reduction rejected in favor of age decay); produced the re-baseline map
(one-commit policy, monotonic-floor rule), scope guard (in/out lists), verification ladder and
risk register. The integrator followed this plan; deviations (feature-label gate moved from
the sanitizer to the real-ML boundary after synthetic fixtures proved the sanitizer-level gate
wrong) are recorded in the changelog.
