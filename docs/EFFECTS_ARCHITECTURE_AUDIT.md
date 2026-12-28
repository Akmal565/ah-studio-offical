# AH VIDEO STUDIO — EFFECTS ENGINE UNIVERSAL COMPATIBILITY ARCHITECTURE AUDIT

**Mission:** 8-agent engineering audit of why Effects (Video Effects / Photo Effects presets)
work on Main Video Track video clips but fail on images and overlay clips, and the architectural
repair that makes the existing Effects Engine compatible with **every** supported visual clip type.
**Report date:** 28 Dec 2026. **Repo:** Akmal565/ah-studio-offical, branch `main`.
**Code state audited:** `main` @ `54756af` (after the black-preview round, commit `c4bd550`).
**Team:** Agents 1–8 per the master prompt (architecture, image, overlay video, overlay image,
GPU preview, export, UI/state, QA), each performing a read-only deep audit with file:line
evidence before the integrated fix was implemented.

---

## 1. Executive summary

The Effects Engine was **not** a video-only engine at the state layer — `EffectClip` rows attach
to any clip by `targetClipId`, the commit path (`EffectsEngine.commit`) accepts video and photo
categories on any media clip, and the GPU compositor is media-agnostic (bitmap textures and video
textures ride the same frame pipeline). Effects failed on images and overlays because of **three
dispatch seams and a set of state-integrity gaps**:

1. **Draft merge (tap-preview) resolved only the main track.** `PreviewCompositor.mergeVideoEffectDraft`
   looked the draft up with `frame.activeClip.id` — the MAIN clip — so an overlay draft (video or
   image) never merged, tap-preview showed nothing, and None never restored the committed effect.
2. **Committed post-process shader effects were frame-scoped, not clip-scoped.**
   `GpuCompositionRenderer` filtered `frame.activeEffects` by effect *kind* only — an effect
   committed on an overlay repainted the **whole composite** (bleeding onto the main video and
   every other layer), and the per-layer pass that should have owned it did not exist.
3. **Motion-transform effects (SHAKE / ZOOM / SPIN / …) were main-pass-only.** Overlays never
   received them, so a motion effect committed on an overlay did nothing.
4. **Canvas fallback cross-contamination.** `TimelineEvaluator` concatenated *overlay-targeted*
   colour matrices into the **main** bitmap's colour filter, while the overlay itself got none.
5. **State integrity gaps:** effect re-commits were not undoable; deleting a clip left orphaned
   `EffectClip`s that persist in saved projects forever; duplicating a clip silently lost its
   effects; the BODY panel targeted an unrelated main clip when an overlay was selected; the
   export silently dropped a visible overlay image whose bitmap failed to load.

All are fixed at the architectural layer (§7). After the fix, one rule governs the whole engine:
**`EffectTargetScoping`** — frame-wide passes draw only untargeted (project-wide) and
active-main-clip effects; a layer-targeted effect renders on ITS layer only, in preview and in
export, on the GPU path and on the canvas fallback path.

## 2. Architecture map (the components that own effects)

| Component | Role |
|---|---|
| `ui/components/effects/EffectsPanels.kt` | Effects panel UI; per-category target resolution; tap-preview lifecycle; commit button |
| `ui/StudioViewModel.kt` | `targetClipForEffects()` (selected overlay / selected main / playhead main); `previewVideoEffectDraft()`; draft cancel |
| `engine/effects/master/EffectsEngine.kt` | Transactional commit per category; EffectClip window management; 3-second body rule |
| `engine/effects/master/VideoEffectsDraftRegistry.kt` | Preview-only draft + None-suppression registry (drafts never reach export) |
| `engine/effects/master/MasterEffectRegistry.kt` | Effect catalogue (VIDEO / PHOTO / BODY / AI), processor kinds, media compatibility flags |
| `engine/timeline/TimelineEvaluator.kt` | Evaluates a position into a `ComposedFrame`: active main clip, active overlays, **active effects** (half-open windows, overlay targets), canvas colour matrix |
| `engine/preview/PreviewCompositor.kt` | The live preview driver: evaluates frames, decodes video layers, uploads image textures, **merges the draft**, drives `GpuCompositionRenderer` per frame |
| `engine/preview/PreviewFramePlan.kt` / `PreviewLayerPlanner.kt` | Decoder budget + per-frame media plan (video → OES decoders; stills → bitmap URIs) |
| `engine/composition/CompositionRenderGraph.kt` | Assembles `ResolvedLayer`s (video textures, bitmap textures) and presents through the renderer |
| `engine/composition/gpu/GpuCompositionRenderer.kt` | THE shared render spine (preview **and** export): main pass, overlay passes, tracked ML stages, procedural layers, post-process shader passes, blit |
| `engine/composition/VideoEffectRenderer.kt` | Effect maths shared by every path: colour matrices, motion transforms |
| `engine/composition/VideoCompositionEngine.kt` | Canvas fallback compositor (no-GL devices, bitmap pipelines) |
| `engine/export/AsyncFramePipelineEngine.kt` | The one export pipeline (there is no secondary renderer): evaluates the same frames through `SharedCompositionGraph`, renders through the same `GpuCompositionRenderer`, encodes |
| `engine/TimelineEngine.kt` | Timeline mutations: `addEffectClip` / `updateEffectClip` / `deleteEffectClip`, duplicate, delete, undo/redo history |
| `engine/timeline/edit/TimelineClipEdits.kt` | Pure normal/ripple delete semantics |
| `engine/media/MediaKindClassifier.kt` | Import-time media kind (`isVideo`) — images are ordinary `VideoClip`s with `isVideo=false` |

## 3. The WORKING chain (main-track video) — the reference trace

1. UI: `EffectsPanels.kt:287-299` resolves the target (`targetClipForEffects()`); card tap
   `:549-559` → `beginEffectTapPreview`; commit `:397-451` → `EffectsEngine.commit`.
2. ViewModel: `StudioViewModel.kt:3482-3491` `targetClipForEffects()` (already track-agnostic);
   `:3732-3755` `previewVideoEffectDraft()` writes `VideoEffectsDraftRegistry.set(...)` and sets
   `engine.draftVideoEffectActive = true`.
3. Render-mode gate: `VideoPlaybackEngine.kt:337-350` → `refreshCompositorMode()`; composition is
   required by `PreviewCompositionPolicy.requiresCompositor` **or** an active draft;
   `PreviewCoveragePolicy.kt:61` forces the compositor whenever **any** `effectClips` exist —
   including effects targeting images and overlays (this already worked).
4. Evaluation: `PreviewCompositor.kt:329` → `VideoCompositionEngine.evaluateFrame` →
   `TimelineEvaluator.evaluate` — main clip via `mainAt` (images included, `TimelineClipVisibility.kt:31-34`),
   overlays `:41-65`, effect windows `:131-171` with the overlay-target branch `:144-157` (fixed in
   `c4bd550`).
5. Draft merge: `PreviewCompositor.mergeVideoEffectDraft` — **the first seam (RC1)**.
6. Plan/assemble: `PreviewFramePlan.of` (video → decodes; images → `imageUris`), decode loop,
   `CompositionRenderGraph.assemble` (image fallback `picture()` — media-agnostic).
7. Render: `GpuCompositionRenderer.render` — per-clip colour matrices via `effectClipsFor`,
   motion transforms **in the main pass only** (RC3), procedural overlay textures, layer
   composition, **whole-frame post-process passes** (RC2), blit, `RenderReport`.
8. Export: `AsyncFramePipelineEngine.kt:2562-2601` runs the same assemble/present; drafts never
   reach it (`draftFor(blocking=true)` → null).

## 4. Failing-chain analysis (per combination)

### Main-track image + effect
State attaches fine (`EffectsEngine.commit` is permissive; `mainAt` includes images). The image
rides the same `processMainVideoTo2D` conversion (`isOes=false`) and the composite-wide
post-process pass — so a committed effect rendered **once the compositor was running** (which
`PreviewCoveragePolicy.kt:61` guarantees for any committed effect). Residual defects: a failed
image decode presented "canvas + effect" as a valid frame (`mainInputMissing` gated on
`isVideo == true`), and the plain player path (compositor off, no effects) has no pixel pipeline
for images — correct, since images without effects legitimately preview via `AsyncImage`.

### Overlay video + effect
- **Tap-preview died at the draft merge (RC1):** the draft was stored under the overlay's id but
  looked up with the main clip's id → miss → frame returned untouched.
- **Committed shader effects bled (RC2):** the post-process pass painted the whole composite —
  the overlay's GLITCH/VHS repainted the main video underneath.
- **Colour-matrix kinds worked** (`effectClipsFor(frame, overlay.clip.id)` → per-overlay
  `uColorMatrix`) — proof the per-layer mechanism was already half-built.
- **Motion kinds did nothing (RC3):** `calculateMotionTransform` ran only in the main pass.
- **Canvas fallback:** overlay-targeted matrices polluted the MAIN bitmap (RC5).

### Overlay image (incl. transparent PNG) + effect
Same seams as overlay video, plus: the PHOTO panel targets `!isVideo` clips (so the failing taps
were photo presets on overlay images); `EFFECT_FRAGMENT_SHADER` preserves sampled alpha in every
branch (verified — no branch writes `a=1`), so a per-layer pass in texture space keeps PNG
transparency intact as long as the destination FBO clears to transparent. Sticker clips
(`StickerClip`) are a separate model that the commit path does not accept (`EffectsEngine.findClip`
searches video/overlay clips only) — out of scope for this round (§9).

## 5. Root-cause table

| # | Root cause | Location | Effect on image/overlay effects |
|---|---|---|---|
| RC1 | Draft merge resolved only `frame.activeClip` (main track), for both draft lookup and None suppression | `PreviewCompositor.kt` `mergeVideoEffectDraft` (`:586,598,590`) | Overlay draft tap-preview no-op; None on overlay did not restore |
| RC2 | Post-process shader set filtered by kind only — no `targetClipId` scoping | `GpuCompositionRenderer.kt:1302` (consumed `:1422-1462`) | Overlay-targeted shader effects repainted the whole composite |
| RC3 | Motion transforms applied only in the main pass | `GpuCompositionRenderer.kt:2251-2257` | SHAKE/ZOOM/SPIN on overlays did nothing |
| RC4 | `mainInputMissing` gated on `activeClip?.isVideo == true` | `GpuCompositionRenderer.kt:1311` | Failed image decode presented canvas+effect as a valid frame |
| RC5 | Canvas fallback concatenated overlay-targeted matrices into the main bitmap; overlays got none | `TimelineEvaluator.kt:184-189`, `VideoCompositionEngine.drawOverlay` | Overlay effects polluted the main picture on the fallback path |
| RC6 | Re-commit (`updateEffectClip`) recorded no history | `TimelineEngine.kt:4550`, `EffectsEngine.commitClipEffect` | Intensity/colour re-commits were not undoable |
| RC7 | `normalDelete`/`rippleDelete` kept `EffectClip`s whose host was deleted; duplicates lost effects | `TimelineClipEdits.kt:191`, `TimelineEngine.duplicateClips` | Ghost effects in saved projects; duplicates silently lost effects |
| RC8 | BODY panel target ignored overlay selection; export silently dropped unloaded overlay images | `EffectsPanels.kt:294`, `AsyncFramePipelineEngine.kt:2517,2532` | Wrong preview target; export ≠ preview without any error |
| RC9 | Procedural texture cache signature omitted `colorArgb` | `GpuCompositionRenderer.kt:3121-3125` | Colour-picker procedural presets reused the previous colour's canvas |

## 6. Duplicated / disconnected systems (finding, not defect)

Three effect-processing systems exist, by design:
1. **Media3 decoder-side GL effects** (`engine/effects/media3/*`) — colour looks on the ExoPlayer
   graph; video-only by construction; NOT the master-effect path.
2. **`GpuCompositionRenderer`** — the shared spine for master Video/Photo/Body effects in preview
   AND export (both call the same `CompositionRenderGraph.present`). This is the universal
   infrastructure and the only one extended in this round.
3. **`VideoEffectRenderer` canvas maths** — colour matrices/motion transforms consumed by both
   GPU and canvas paths; kept as the shared pure-math layer.

## 7. Universal processing flow (as implemented)

```
Clip Selection (EffectsPanels target rules, per category)
  → Media Type Detection (MediaKindClassifier at import; clip.isVideo at render)
  → Effect Stack Retrieval (committed EffectClips via TimelineEvaluator + draft via
     VideoEffectDraftMerge — both resolve EVERY visible media layer)
  → Effect Target Scoping (EffectTargetScoping.compositeWide / targetedAt — ONE rule for every consumer)
  → Media Frame/Texture Processing (processMainVideoTo2D / processOverlayVideoTo2D — OES and
     bitmap textures through the same passes)
  → Effect Pipeline (per-layer: applyLayerEffectStack on the layer's own FBO pair, transparent
     clear, honest failure contract; composite-wide: the historic fboA/fboB ping-pong)
  → Layer Composition (NativeLayer transform/opacity/blend/crop matte — unchanged)
  → Playback Preview (PreviewCompositor + presentation gates)
  → Export Rendering (AsyncFramePipelineEngine — same evaluator, same renderer, same scoping;
     drafts never reach it)
```

## 8. Implemented fixes (file → change)

| File | Change |
|---|---|
| `engine/preview/VideoEffectDraftMerge.kt` (new) | The draft-merge rule extracted, pure and injectable; resolves the draft/suppression against the main clip **and** every visible overlay; main-clip semantics unchanged |
| `engine/preview/PreviewCompositor.kt` | `mergeVideoEffectDraft` delegates to `VideoEffectDraftMerge` with the real registry lookups |
| `engine/composition/EffectTargetScoping.kt` (new) | The universal targeting rule as a pure object used by the GPU renderer, canvas compositor and timeline evaluator |
| `engine/composition/gpu/GpuCompositionRenderer.kt` | Composite-wide pass scoped via `EffectTargetScoping`; new `applyLayerEffectStack` per-layer pass (dedicated FBO pair per overlay, transparent clear, keep-un-effected-on-failure contract); overlay motion transforms folded into `overlayDrawMatrix` (around the overlay's own centre, mirrored main-pass op order); `mainInputMissing` extended to still mains; procedural cache hash includes `colorArgb`; FX FBOs released in all three lifecycle sites |
| `engine/timeline/TimelineEvaluator.kt` | Canvas colour matrix scoped to main-clip/untargeted effects (overlay targets excluded) |
| `engine/composition/VideoCompositionEngine.kt` | `drawOverlay` applies the overlay-targeted colour matrix to the overlay paint (canvas parity) |
| `ui/components/effects/EffectsPanels.kt` | BODY target honours an overlay-video selection, falls back to main-track videos |
| `engine/TimelineEngine.kt` | `duplicateClips` + `duplicateSelected` carry the host's EffectClips (retargeted, window shifted) |
| `engine/timeline/edit/TimelineClipEdits.kt` | normal/ripple delete remove EffectClips targeting deleted clips (respecting the EFFECT track lock) |
| `engine/effects/master/EffectsEngine.kt` | Re-commits (window repair, intensity/colour) record undo history |
| `engine/export/AsyncFramePipelineEngine.kt` | Missing visible overlay image is a hard, named export failure (no silent layer drop) |

## 9. Scope boundary (declared honestly)

- **Sticker/shape/text layers** remain effect-untargetable this round: they are separate clip
  models (`StickerClip`, `ShapeClip`, `TextClip`) that the commit path and the shader pipeline do
  not address, and stickers additionally need a premultiplied-alpha round-trip. The master
  prompt's compatibility table (Video/Image × Main/Overlay/other layers) is fully covered;
  stickers are listed as a known limitation, not silently claimed.
- Procedural (ambient) effects (sparks/confetti/…) targeted at an overlay still render as a
  full-frame ambient layer — they are additive decorative layers by design and do not modify the
  main picture's pixels.
- Body effects on overlay images remain refused by the commit path (person-mask stages require
  video frames); the refusal is explicit, not silent.

## 10. Verification

- Static contracts (all PASS): `verify_render_contract.py`, `verify_texture_units.py`,
  `verify_gl_sampler_contract.py`, `verify_black_frame_recovery.py`, `verify_shader_parity.py`,
  `verify_effect_shaders.py`.
- New regression tests: `EffectTargetScopingTest`, `VideoEffectDraftMergeTest`,
  `EffectClipTimelineOpsTest`, `EffectClipTargetingPersistenceTest` (see the companion
  `EFFECTS_ENGINE_FINAL_QA_REPORT.md` for the full build/test results).
