# Retouch Tool — Full Audit (3-Agent) + Functional Fixes

**Audit date:** 2026-11-19.
**Base commit:** `main` @ `ffb0ad9` (first green CI run).
**Method:** three parallel exploration agents audited the three retouch layers — (1) engine/state/ViewModel, (2) UI components/screens, (3) GPU/shader/render — reading every file under `engine/retouch/**` (47 files), the retouch surface of `StudioViewModel.kt` + `TimelineEngine.kt`, every file under `ui/components/retouch/**`, the retouch call-sites of the GPU pipeline, the native bridge and the offline verifier suite. All 10 prior retouch audit docs were read first; every finding below was verified against the code (file:line + quoted evidence). **Comparison reference:** CapCut (Retouch/Beauty: Smooth, Skin Tone, Whitening, White Teeth, Enhance HD, Even, Plump, Clear Blemishes, Sparkly Skin, face reshape) and Picsart (Retouch: Blemish Fix, Smooth, Face reshape/contour, Eye bag remover, Wrinkle reducer, Teeth whitening, Red-eye, AI presets) — grounded against the public feature lists of both apps.

**Outcome:** ~40 verified findings (2 CRITICAL, 6 HIGH, 12 MEDIUM, 20 LOW/hygiene). The **10 most user-visible defects are FIXED in this commit** (below). The remainder are documented in the agent reports and in §4 (follow-ups), ordered by priority.

---

## 1. Critical defects fixed (painted tools were one-frame ghosts)

### FIX-1 [CRITICAL, GPU A1] Painted masks died after exactly ONE rendered frame

`RetouchRenderEngine.brushFor(key, mask, edge)` checked `if (mask == null) return 0` BEFORE the cache lookup, while the stage's fast path (`RetouchStage.kt:1062`) calls `brushFor(key, null, 0)` whenever `brushMaskReady(key)` is true. Frame 1: mask not ready → no effect. Frame 2: mask bytes arrive → upload → **effect renders**. Frame 3+: fast path → **0** → `uUseBrush = 0` in SKIN_FS (painted Localized Correct collapses to the auto mask), the hair pass early-outs (`painted * key = 0`), and the makeup custom-mask channel goes black. In export the same cache persists, so only the FIRST export frame carried painted content. Cleanup was immune only because it passes fresh bytes every frame — which is exactly what pinned the guard ORDER as the bug. Every current verifier missed it because it lives in GL-thread caching logic no static check or CPU mirror executes.

**Fix:** reorder the guards — cache lookup first, null check second — plus a doc comment explaining the frame-by-frame failure.

### FIX-2 [CRITICAL, UI] Cleanup-brush multi-stroke painting erased every previous stroke

`ContextualControls` committed strokes UI-side with `viewModel.setRetouchCleanupStrokes(clipId, state.cleanup.strokes + stroke)`, but `BrushCanvas` captures `onStrokeFinished` inside `pointerInput(Unit)` — the lambda captured the FIRST composition's `state` forever. Stroke 2 therefore committed `[stroke2]`, erasing stroke 1 from engine state, project JSON, undo history and the canvas. Affected all 9 brush CLEANUP tools (Remove Objects, Object Eraser, AI Inpainting, Content Fill, …). The face-stroke path was safe because `addRetouchStroke` appends VM-side; the cutout brush follows the same correct pattern.

**Fix:** new `StudioViewModel.addRetouchCleanupStroke(clipId, stroke)` — appends against CURRENT state VM-side (mirrors `addRetouchStroke`), called from the stroke handler. `setRetouchCleanupStrokes` stays for the Clear-all path.

---

## 2. High defects fixed (sliders that snapped back; dead built features)

### FIX-3 [HIGH, B1] Manual light sliders snapped back to their defaults

`RetouchLightingState.isIdentity()` compared only `intensities` and positional `lights` — the six manual scalars the Relighting workspace's "Light Softness" / "Light Range" sliders write (`softness`, `elevation`, plus `azimuth` / `temperature` / `shadow` / `highlight`) were invisible to it. Chain: `setRetouchLight("softness", 0.9)` → `withFaceState` sees an "identity" face and REMOVES it → whole state identity → `encode()` returns null → mirror dropped → `retouchStateOf` returns DEFAULT → **slider snaps back**. Reachable from the shipped UI with nothing else applied.

**Fix:** `isIdentity()` now compares every scalar against its default, so a face carrying ONLY manual light scalars survives as a real edited face. Plus a JVM regression test (`RetouchEngineTest.manualLightScalarsKeepTheFaceAlive`) asserting all six scalars keep the state non-identity AND survive a `RetouchStateCodec.encode` round trip, while the exact-default face still counts as identity (no zombie faces).

### FIX-4 [HIGH, UI A1] Before/After split-face compare was a fully built dead feature

The engine (`RetouchEngineHost.setSplitPreview` + the overlay's split line, draggable handle with double-tap reset, Before/After labels in `RetouchPreviewOverlay`) and the ViewModel plumbing (`setRetouchSplitPreview` / `setRetouchSplitPosition`) all existed — but NO UI element ever called `setRetouchSplitPreview(..., true)`. Every call site in the UI turned it OFF. CapCut/Picsart both ship a compare toggle; this app had built one and never wired the switch.

**Fix:** a "Split" toggle pill next to "Hold to compare" in the retouch bottom bar. The existing `DisposableEffect(currentClipId)` and `LaunchedEffect(clip?.id)` already turn split off on panel close and clip change.

---

## 3. Medium defects fixed (visible-but-wrong behavior)

### FIX-5 [MEDIUM, GPU G1] Cleanup fill texture re-uploaded and LEAKED every frame

The cleanup path called `renderEngine.uploadRgba(...)` on EVERY frame (`glGenTextures` + full `texImage2D`, up to 640×640×4 ≈ 1.6 MB) with nothing ever deleting the previous texture — ≈48 MB/s of leaked GPU allocations while any cleanup tool is active in preview, same churn in export.

**Fix:** the uploaded texture is now cached per `(clipId, bucket, fingerprint, size)` alongside the fill bitmap (which `ObjectCleanupEngine` already caches by the same fingerprint); the old texture is deleted on replacement, on `release()` and forgotten on `onContextLost()`.

### FIX-6 [MEDIUM, C1] Colour swatch tap wrote invisible state

A colour tap on a neutral colour tool wrote ONLY the ARGB, while every colour engine (Makeup/Hair/EyeLip) gates its render on intensity > 0 — persisted-but-invisible state: no pixels, no applied badge, and the user had to know to also drag the intensity slider. Style chips two lines up already auto-armed; colours now do the same (arm at `STYLE_ARM_INTENSITY` when neutral).

### FIX-7 [MEDIUM, B3] "Apply to all clips" skipped overlay clips

`setRetouchOnAllClips` mapped only main-track clips while the panel can edit an OVERLAY clip — applying from an overlay session wrote the overlay's state onto every MAIN clip and onto NO overlay (including the source) while the UI showed "Applied all ✓". Both lanes (`videoClips` + `overlayClips`) are now updated, matching `updateClipFields`.

### FIX-8 [MEDIUM, B2] Selected face survived clip switches → orphan edits

`_retouchSelectedFace` is a singleton StateFlow never reset on clip switch; a stale key (e.g. `face_3`) matched no detected face on the new clip, and the single-face alias only rescues exactly-one-face frames — in 2+-face scenes every edit landed in an orphan `faces["face_3"]` entry that rendered nothing. The panel now resets to `FACE_PRIMARY` on clip change.

### FIX-9 [MEDIUM, D] Arming a brush committed invisible state with zero strokes

Tapping a brush card auto-armed painting and a `LaunchedEffect` committed `BRUSH_ARM_INTENSITY` (0.8) the moment the canvas opened; closing without painting left intensity 0.8 with ZERO strokes — an "applied" badge for a visibly no-op edit plus a spurious undo entry. The arm now rides the FIRST stroke commit in both paths (cleanup intensity / face tool), so state is only written when the user actually paints.

### FIX-10 [MEDIUM, UI] "Reset this tool" permanently disabled for positional-light looks

The redesigned Relighting workspace routes every look preset through `applyRelightLookToLight` — into a positional `RelightSource` — so face-level `lighting.intensities` never contains the look key and both `isToolEdited` and `isLightLookActive` returned false, keeping the bottom-bar reset permanently disabled exactly when its `deleteRelightLight` branch was written to fire. The bound-light existence now enables it.

### Also fixed in the same pass (audit low-severity items)

- **A7:** `EyeLipRetouchEngine`'s dead `lipParams["color"]` key — the catalog id is `lip_color`; the colour-only-lips branch could never trigger. Now `lipsActive = any intensity > 0 || lipColor != null`.
- **B4:** hair `maskEpoch` bump keyed on the nonexistent `"hair"` id — now also bumps for `"hair_color"` (legacy key kept for old projects).
- **UI hygiene:** the wrong comment on `appliedAllBanner` in SkinLookControls.kt (the commit that repaired the file) — superseded by FIX-2's architecture; the paint canvas header/copy updated for the first-stroke arm contract.

---

## 4. Verified findings NOT fixed in this commit (prioritized follow-ups)

From the three agent reports, ordered by user impact. Each is real (verified, file:line in the reports) but needs either a larger change or a device run to validate:

1. **[HIGH, GPU B1] Hair slider tools render nothing without painted hair strokes** while the badge shows "applied" — `hair_smooth / flyaway / volume / shine / density / frizz / detail_recovery / highlight / grey_coverage / root_color` write intensities the hair shader cannot render (`painted * key = 0` without strokes). Options: arm-brush presets (matches CapCut's brush-first hair tools), or a seed-color chroma-mask path in HAIR_FS, or drive the badge from plan renderability. Needs a product decision + shader change.
2. **[HIGH, UI D] Brush painting happens on a blind 110 dp box** instead of over the live preview (CapCut/Picsart paint on the face). The correct pattern exists in the app (`CutoutBrushOverlay` mounted over the preview rect in EditorScreen). Needs an overlay mount + stroke-coordinate mapping, best done with a device run.
3. **[MEDIUM, GPU C1] Export guard covers SKIN only** — a broken BEAUTY/MAKEUP/HAIR/LIGHT/CLEANUP program silently strips those effects from exports (preview-only per-program gating applied to the export path). Extend the plan-driven guard to all six programs.
4. **[MEDIUM, GPU F1] `RetouchRenderEngine.drawPass` leaks GL state** (blend disabled, active texture unit, unit 1–4 bindings) — same leak class fixed for SubjectCutoutStage; masked today because every downstream consumer re-sets state, but the next inserted pass inherits garbage.
5. **[MEDIUM, GPU C2] `skin_pipeline_audit.py` + `mask_scale_probe.py` drifted from the shipped SKIN_FS** (pre-fix mask band 0.35/0.9 vs shipped 0.14/0.76 clamped; face-height vs face-width vertical radii) — the offline evidence generators measure a shader that no longer ships. Update the scripts + add a constants-drift check.
6. **[MEDIUM, GPU F2] Cleanup/`sampleGrid`/`readBack` silently depend on `cleanupProgram`** — one broken `CLEANUP_BLEND_FS` blinds the honest-change measurement (`pixelDiff` → null) with no named cause. Decouple the copy path from the cleanup program.
7. **[MEDIUM, GPU G2] `fboWork` full-frame realloc per export frame** when warp ops are active (≈8 MB free+alloc per frame at 1080p) + two 96×96 readbacks per frame. Dedicated small FBO for `pixelDiff`.
8. **[MEDIUM, GPU E1] Mask re-bake runs on the GL thread** (~12 × 256² float arrays + 5 uploads) nearly every frame for a moving face (tolerance 0.004 frame-normalized ≈ 4 px at 1080). Move to a geometry-keyed background bake like `BrushMaskStore`.
9. **[MEDIUM, engine F1] Deleted clips leak their retouch detection stack** — `RetouchSourceInstaller.release(clipId)` has zero callers; `ClipMeshTracker` holds up to 4000 mesh entries per clip. Wire into the clip-deleted path + `onCleared`.
10. **[MEDIUM, engine A1] The documented low-RAM 128 px mask edge is dead config** — `RetouchDeviceCapability.detect().maskEdge` is never consumed; the stage hardcodes 256. Wire it or delete it + fix the doc claim.
11. **[MEDIUM, engine A2] Root Color / Grey Coverage collapse onto Hair Color's single ARGB** — `rootColorArgb` param at the only HairRetouchEngine.build call site is always null. Needs a per-tool hair colour store (`hair.colors: Map<String,Long>`).
12. **[MEDIUM, UI] No haptic feedback anywhere in the retouch UI** (CapCut ticks on preset taps, neutral crossings, confirm arming). Trivially addable via `LocalHapticFeedback`.
13. **[LOW, engine B6] Rapid preset taps coalesce into ONE undo step** (800 ms `"retouch:$clipId"` window shared with sliders) — record discrete actions uncoalesced.
14. **[LOW, engine E1] `RetouchState.enabled` has no writer** (the master ON/OFF switch does not exist; 4 consumers read it). Add `setRetouchEnabled` + panel toggle, or delete the field. Same class: `quality`, `order`.
15. **[LOW, UI] `rememberSaveable` panel state** — rotation dumps category/tool/sub-tab selection while the panel survives.
16. **[LOW, UI] Double-tap/tap-to-reset on slider readouts** — `RetouchSliderMapping.neutral(spec)` exists; CapCut resets on tap.
17. **[LOW, engine] Dead-code batch:** `RetouchPreviewController`/`RetouchExportController`, six detection facades, `RetouchManager`'s session/history/parameterStore, `RetouchModelManager.probe/report`, `RetouchResult`, `ANALYSIS_LONG_SIDE`, `RelightSource.ANIMATABLE_KEYS`, `RelightLights.differ`, `SkinRetouchEngine.describe`, `RetouchEngineHost.onStateChanged` (7 invokes, 0 assignments), the nine drifted `isActive` predicates.
18. **[LOW, GPU B2] `CleanupPlan.intensity` = max over all cleanup tool intensities** — one loud slider inflates another tool's fill strength (`detail_reconstruction` at 1.0 drives every fill to full).
19. **[LOW, UI] `faceCount` stale across clip switches / during playback** (not keyed by clip, 120 ms poll). Key the remember by `clip?.id`.
20. **[LOW, engine F2/F3/F4] Concurrency polish:** `@Synchronized` on `applyToEngine`; per-clip hair-seed fingerprint (`HashMap<String,Long>`); stop the pill poller when the panel closes.

### Feature wishlist (CapCut/Picsart parity — new work, not bugs)

1. **One-tap Auto-Retouch / AI Enhance** (engine pieces all exist; needs an orchestrating preset + button).
2. **Retouch strength presets (Light / Medium / Strong)** per look — CapCut offers 3-level chips on every card.
3. **Copy retouch settings / paste to face or clip** — state is per-face JSON; trivially serializable.
4. **Long-press-on-preview to compare** (hold-to-compare exists only as a panel-bar pill).
5. **Brush size/opacity slider** — engine consumes per-stroke `radius`; UI is missing (`STROKE_RADIUS` is a fixed constant).
6. **Per-card intensity readout in the gallery** (Picsart shows % on the card; `RetouchToolStores.intensityOf` already provides it).
7. **Recent/favorites tools strip** — 122 tools, no memory of most-used.

---

## 5. Verification

| Verifier | Result |
|---|---|
| `verify_workflow_shell.py` | 476 checks, 0 failures |
| `verify_bg_remove_engine.py` | 602 checks, 0 failures |
| `verify_shader_parity.py` | 56 checks, 0 failures |
| `verify_render_contract.py` | 52 checks, 0 failures |
| `verify_black_frame_recovery.py` | 60 checks, 0 failures |
| `verify_gl_sampler_contract.py` | 37 checks, 0 failures |
| `verify_texture_units.py` | 60 checks, 0 failures |
| `verify_chroma_key.py` | 52920 combos, 0 failures |
| `verify_effect_shaders.py` | 1154 checks, 0 failures |
| `verify_export_orientation.py` | 132 checks, 0 failures |
| `verify_retouch_export_parity.py` | 37 checks, 0 failures |
| `verify_look_model.py` | 50 checks, 0 failures |
| `verify_body_warp_segmentation.py` | OK |
| `verify_compose_xml_resources.py` | 0 failures |
| `verify_aapt_attr_outlining.py` | 0 failures |
| `skin_mask_reference.py` | 12 checks, 0 failures |

**New test:** `RetouchEngineTest.manualLightScalarsKeepTheFaceAlive` (JVM) — locks FIX-3: every one of the six manual light scalars keeps the state non-identity and survives a codec round trip; the exact-default face still counts as identity.

**What is NOT proven here:** no JDK/Android SDK/GPU in this sandbox — the Kotlin compile, the JVM tests and the device pixel suites must run in CI. The next CI run is the proof; the offline verifiers (which encode the shader/uniform/state contracts) are all green.

---

## 6. Honest limitations of this audit

1. **Static reading only.** Every finding is code-verified (file:line + quoted evidence), but no pixel-level or on-device validation was possible. The painted-mask one-frame bug (FIX-1) in particular was invisible to every existing verifier precisely because no test executes the GL-thread caching path — the recommended instrumented regression test (render 3 consecutive frames with painted strokes, assert the diff stays non-zero) is written up in the GPU agent report but NOT added here (no device to run it).
2. **The two agents' "verified-correct" lists are as valuable as the bug lists** — the preset round-trip, undo/redo, split/duplicate preservation, per-face uniform sets, mask affine conventions, JNI defensiveness and the badge contracts were each traced end-to-end and confirmed correct, so future audits should not re-litigate them.
3. **The comparison with CapCut/Picsart is grounded in their public feature lists** (web tool pages + store listings), not in byte-level behavior analysis of their renders. Where their exact shader approach is unknown, the gaps are listed as parity targets, not as identical implementations to copy.
