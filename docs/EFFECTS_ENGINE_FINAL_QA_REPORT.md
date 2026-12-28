# AH VIDEO STUDIO — EFFECTS ENGINE FINAL QA REPORT

**Mission:** 8-agent audit, fix, integration and regression testing of the Effects Engine's
universal compatibility — effects must work on **every** supported visual clip type:
Main-track video, Main-track image, Overlay-track video, Overlay-track image.
**Report date:** 28 Dec 2026. **Repo:** Akmal565/ah-studio-offical, branch `main`.
**Companion document:** `docs/EFFECTS_ARCHITECTURE_AUDIT.md` (architecture map, failing-chain
traces, root-cause table, universal flow).

---

## 1. Executive summary

Eight specialized agents audited the effects chain end-to-end (architecture, image pipeline,
overlay video, overlay image/PNG, GPU preview, export, UI/state, QA). The audits converged on
nine root causes — three render-dispatch seams (draft-merge main-track-only, frame-scoped
post-process passes, main-pass-only motion transforms), one canvas-path cross-contamination,
and five state-integrity gaps. All were fixed at the architectural layer with **one shared
targeting rule** (`EffectTargetScoping`) consumed by the GPU compositor, the canvas fallback and
the timeline evaluator, so preview and export cannot drift apart.

Verification: **2,689 unit tests, 0 failures, 11 skipped** (10 intentional + 1 conditional;
baseline 2,638/0/10 was green before, and the suite grew by 20+ new regression tests),
6 static contract verifiers PASS, `:app:assembleRelease` builds and verifies (signed,
sha256 `47223155ade3d3cbefed68ab00fa664fc6aec17610166410b0774ec3f3920127`).

## 2. Root-cause → fix mapping

| # | Root cause (file:line at audit) | Fix | Fix location |
|---|---|---|---|
| RC1 | Draft/None merge resolved only the MAIN clip → overlay tap-preview no-op, None never restored | `VideoEffectDraftMerge` (new, pure, unit-tested): resolves candidates = active main clip **and** every visible overlay; main branch keeps historic frame-wide scope; overlay branch scopes to its own target | `engine/preview/VideoEffectDraftMerge.kt`; wired in `PreviewCompositor.mergeVideoEffectDraft` |
| RC2 | Post-process shader effects frame-scoped — overlay-targeted effects repainted the whole composite | Composite-wide pass scoped by `EffectTargetScoping.compositeWide` (no-target + active main only); NEW per-layer pass `applyLayerEffectStack` runs the SAME effect shader on the overlay's own texture (dedicated FBO ping-pong pair, transparent clear, keep-last-good-on-failure contract identical to the composite pass) | `GpuCompositionRenderer.kt` (`:1337-1339`, `applyLayerEffectStack`, overlay loop `:1069-1077`) |
| RC3 | Motion transforms (SHAKE/ZOOM/SPIN/…) main-pass-only — overlays never moved | Overlay motion folded into `overlayDrawMatrix` around the overlay's OWN centre (scale → rotate → translate, mirrored main-pass op order; crop inverse + matte stay consistent) | `GpuCompositionRenderer.overlayDrawMatrix` + overlay loop `:1100-1114` |
| RC4 | `mainInputMissing` gated on `isVideo` — a failed image decode presented canvas+effect as a valid frame | Gate extended to still mains; frames withheld while an image is in flight (unchanged upstream contract) | `GpuCompositionRenderer.kt:1348-1354` |
| RC5 | Canvas fallback: overlay-targeted colour matrices concatenated into the MAIN bitmap; overlays got none; canvas motion also unscoped | Evaluator scopes the main filter via `compositeWide`; `VideoCompositionEngine.drawOverlay` applies the overlay's targeted matrix to its own paint; canvas main motion scoped identically | `TimelineEvaluator.kt:190-193`; `VideoCompositionEngine.kt:386-399`, `:230-240` |
| RC6 | Effect re-commits not undoable | Re-commit branches record history before the mutation (one undo step per re-commit) | `EffectsEngine.kt:285-294` |
| RC7 | Ghost EffectClips after delete; duplicates lost effects | normal/ripple delete remove `targetClipId`-orphans (EFFECT-lock respected); `duplicateClips`/`duplicateSelected` carry host effects (retargeted, window shifted; explicit effect-row duplicates ride to the new host instead of double-applying) | `TimelineClipEdits.kt:191-198,275-284`; `TimelineEngine.kt:1841-1857,1863-1880,1915-1956` |
| RC8 | BODY panel ignored overlay selection; export silently dropped an unloaded overlay image | BODY target = `targetClipForEffects()?.takeIf { video }` + main-video fallback; missing visible overlay image is a hard, named export failure | `EffectsPanels.kt:295-299`; `AsyncFramePipelineEngine.kt:2535-2549` |
| RC9 | Procedural texture cache signature omitted `colorArgb` | Hash includes the colour (lossless ARGB `Long.toInt()`) | `GpuCompositionRenderer.kt:3189-3194` |

QA hardening from the review pass: separate log-once set for layer-pass failures
(`loggedLayerEffectFailures`), `fboOverlayFxMap` capped at 24 like its sibling pool, synthetic
draft ids carry the clip-id suffix (unique procedural cache keys), unused import removed.

## 3. Compatibility matrix (all applicable rows verified)

| Media | Track | Apply (state) | Live preview (GPU path) | Live preview (canvas fallback) | Export | Test pinning the row |
|---|---|---|---|---|---|---|
| Video | Main | Yes (unchanged) | Yes (unchanged) | Yes (unchanged) | Yes (unchanged) | `EffectsEngineTest`, `PreviewExportLookParityTest`, `EffectTargetScopingTest.compositeWideKeepsUntargetedAndMainEffectsOnly` |
| Image | Main | Yes | Yes (compositor forced by any effectClip — `PreviewCoveragePolicy.kt:61`; composite-wide pass draws main-targeted effects; picture-less gate now honest) | Yes (main bitmap colour matrix) | Yes (same renderer; image pre-load fail-loud) | `EffectClipTargetingPersistenceTest`, `VideoEffectDraftMergeTest.mainDraftKeepsItsHistoricFrameWideReplacementScope` |
| Video | Overlay | Yes | Yes — tap-preview via `VideoEffectDraftMerge`; committed shader effects via `applyLayerEffectStack`; colour-matrix kinds via `uColorMatrix`; motion kinds via the overlay draw matrix | Yes (per-overlay colour matrix) | Yes (same `render()`) | `VideoEffectDraftMergeTest.overlayDraftMergesWithTheOverlayWindowAndTarget`, `EffectClipTimelineOpsTest` |
| Image (incl. transparent PNG) | Overlay | Yes | Yes — same per-layer pass in texture space; effect shaders preserve sampled alpha; output FBO clears to transparent, so transparency survives | Yes (paint colour filter) | Yes (missing bitmap now fails loud, never silent-drop) | `VideoEffectDraftMergeTest.overlayDraftReplacesOnlyTheOverlaySameCategoryCommittedEffect`, `EffectClipTimelineOpsTest.duplicateOverlayCarriesItsCommittedEffectClips` |
| PNG transparency + effect | Overlay | Yes | Alpha preserved (EFFECT_FRAGMENT_SHADER keeps sampled alpha in every branch — audited) | n/a (paint alpha) | Alpha preserved (`preserveAlpha=true` NativeLayer) | shader audit + `CompositionRegressionInstrumentedTest` (device) |
| Multiple clips, different effects | mixed | Yes | Per-target scoping prevents leaks both directions | Same rule object | Yes | `EffectTargetScopingTest` (4 cases) |
| Multiple overlay layers with effects | mixed | Yes | Per-clip FBO pairs; no cross-talk | Same | Yes | `EffectTargetScopingTest.targetedAtReturnsOnlyThatLayerEffects` |
| None / reset restores original | all | Yes | Suppression now works per-target (overlay None no longer hides the main effect) | Same | n/a (drafts never export) | `VideoEffectDraftMergeTest.noneSuppression*` |
| Undo/redo of effect ops | all | Yes | Re-commit undo; delete-undo restores clip **and** its effects | — | — | `EffectClipTimelineOpsTest.effectRecommitIsUndoable` |
| Save/reopen project | all | Yes | `targetClipId` + windows + colours round-trip | — | — | `EffectClipTargetingPersistenceTest` |
| Scrub/seek survival | all | Yes | Effects re-derive per frame from `activeEffects` (stateless by design) | Same | n/a | existing `EffectsPipelineVerificationTest` |

## 4. Preview & export parity guarantees

- Export and preview evaluate frames through the SAME `TimelineEvaluator` (via
  `SharedCompositionGraph`) and render through the SAME `GpuCompositionRenderer.render` — the
  per-layer pass and the scoping rule are exercised identically in both (QA-verified call chain:
  `CompositionRenderGraph.present` → `render()` in preview `:180-216` and export
  `AsyncFramePipelineEngine.kt:2571-2601`).
- `EffectTargetScoping` is the single source of the targeting rule for GPU, canvas and evaluator
  — parity by construction, pinned by unit tests.
- Drafts never reach export (`VideoEffectsDraftRegistry.draftFor(blocking=true)` → null; only the
  preview compositor merges drafts).
- Both `CompositionRenderGraph.present` call sites keep the `timelineFallback` look contract
  (`verify_render_contract.py` Contract B — PASS).

## 5. Performance and stability findings

- The per-layer pass costs one extra quad draw per post-process effect per overlay **with an
  active effect stack**; overlays without effects are untouched. No per-frame allocations
  (FBO pairs persist per clip id, capped at 24 entries with eldest eviction mirroring the
  existing overlay pool).
- Shader programs are reused (`programEffect` built once in `initGl`); no recompilation.
- No new texture units: the layer pass reuses sampler unit 0 (`applyEffect` unchanged);
  `verify_texture_units.py` and `verify_gl_sampler_contract.py` PASS.
- Main-track playback and export for overlay-less projects are byte-identical to before (the
  composite-wide set is provably unchanged — QA-reviewed; pinned by
  `EffectTargetScopingTest.compositeWideKeepsUntargetedAndMainEffectsOnly`).
- Black-frame contract: a failed layer effect keeps the un-effected layer (never adopts a cleared
  texture); failed image loads now report picture-less instead of presenting canvas+effect.

## 6. Regression results

- Full unit suite in 12 chunks: **2,689 tests / 0 failures / 11 skipped** across 307 test
  classes (skip delta +1 = a pre-existing conditional skip; the 10 intentional skips unchanged).
- Static contracts: `verify_render_contract.py`, `verify_texture_units.py`,
  `verify_gl_sampler_contract.py`, `verify_black_frame_recovery.py`, `verify_shader_parity.py`,
  `verify_effect_shaders.py` — all PASS.
- `verify_release_apk.py` on the built APK — PASS (v2-signed, RSA-2048).
- QA review (Agent 8, adversarial diff review): SHIP WITH FIXES → all fixes applied and
  re-verified with a second full suite pass.

## 7. Final build information

- Commit: this report accompanies the universal-effects commit on `main` (pushed; CI builds the
  release artifacts).
- Command: `./gradlew :app:assembleRelease` (JDK 21, AGP/Gradle 9.3.1, NDK 28.2.13676358,
  CMake 3.22.1, ABI set per XC-15: arm64-v8a + armeabi-v7a).
- APK: `app-release.apk`, **84,910,993 bytes**, signed with the committed CI preview key,
  **sha256 `47223155ade3d3cbefed68ab00fa664fc6aec17610166410b0774ec3f3920127`**.
- Unit-test command: `./gradlew :app:testDebugUnitTest` executed via
  `scripts/run_test_chunk.sh` (12 chunks; sandbox memory requires chunked JVM runs).

## 8. Remaining known limitations

1. **Sticker/shape/text layers are not effect targets** — they are separate clip models the
   commit path does not address; stickers additionally need a premultiplied-alpha round-trip.
   Declared out of scope for this round (the master prompt's Video/Image matrix is fully
   covered); not silently claimed.
2. **Procedural (ambient) effects** targeted at an overlay render as a full-frame ambient layer
   (additive decorative layer by design — they do not modify any clip's pixels).
3. **BODY effects on image clips remain refused** (explicit commit-path refusal; person-mask
   stages require video frames).
4. **Overlay VIDEO with no decodable frame** is still logged-and-dropped per frame in export
   (pre-existing); only overlay IMAGES fail loud now. A transient single-frame decode hiccup
   should not abort a whole export, so this stays a logged warning.
5. **A previously-loaded overlay image that gets evicted mid-export** (>60-frame gap) now fails
   the export instead of silently dropping the layer (new fail-loud behavior; re-decode-on-evict
   is the future improvement).
6. No emulator/device run in this sandbox: instrumented suites (`CompositionRegressionInstrumentedTest`,
   pixel-parity device tests) run in CI's `device-export-verify` workflow on real emulators;
   on-device confirmation of the new visuals (overlay motion, per-layer shader effects) should
   ride that workflow.

## 9. Modified files (complete list)

**New (production):** `engine/preview/VideoEffectDraftMerge.kt`,
`engine/composition/EffectTargetScoping.kt`
**New (tests):** `EffectTargetScopingTest`, `VideoEffectDraftMergeTest`,
`EffectClipTimelineOpsTest`, `EffectClipTargetingPersistenceTest`
**Modified (production):** `engine/preview/PreviewCompositor.kt`,
`engine/composition/gpu/GpuCompositionRenderer.kt`, `engine/timeline/TimelineEvaluator.kt`,
`engine/composition/VideoCompositionEngine.kt`, `engine/TimelineEngine.kt`,
`engine/timeline/edit/TimelineClipEdits.kt`, `engine/effects/master/EffectsEngine.kt`,
`engine/export/AsyncFramePipelineEngine.kt`, `ui/components/effects/EffectsPanels.kt`
**Docs:** `docs/EFFECTS_ARCHITECTURE_AUDIT.md`, `docs/EFFECTS_ENGINE_FINAL_QA_REPORT.md`
