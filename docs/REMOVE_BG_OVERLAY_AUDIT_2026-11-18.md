# Remove BG on Overlay — Audit of the Black-Background / Missing-Transparency Defects

**Scope:** the *Remove Background* tool of AH VIDEO STUDIO when applied to an **overlay** clip, and the consequent "main video preview black", "exported video has black background" and "overlay background is not removed" symptoms.
**Audit date:** 2026-11-18.
**Base commit:** `main` @ `5a13b5b` (after the `ggml-tiny-q5_1.bin` push).
**Fix #1 (defect P1):** implemented on `main` @ `1049cff`-follow-up (see §5.1 and §9). All offline verifiers (`verify_bg_remove_engine.py`, `verify_shader_parity.py`, `verify_render_contract.py`, `verify_black_frame_recovery.py`, `verify_gl_sampler_contract.py`, `verify_texture_units.py`, `verify_chroma_key.py`, `verify_effect_shaders.py`, `verify_export_orientation.py`, `verify_retouch_export_parity.py`, `verify_look_model.py`, `verify_compose_xml_resources.py`, `verify_aapt_attr_outlining.py`, `verify_body_warp_segmentation.py`) pass with zero failures after the change. The pre-existing `verify_workflow_shell.py` 2-failure result is unrelated to this fix (CI workflow shell files, present before the change).
**Fix #2 (defect P2):** implemented on `main` after `bb29399` (see §5.2 and §9). All offline verifiers pass with zero failures; `verify_bg_remove_engine.py` grew from 586 to 590 checks (4 new Fix #2 contract checks). The pre-existing `verify_workflow_shell.py` 2-failure result is unchanged and unrelated.
**Fix #3 (defect P3):** implemented on `main` after `0494212` (see §5.3 and §9). All offline verifiers pass with zero failures; `verify_bg_remove_engine.py` grew from 590 to 602 checks (12 new Fix #3 contract checks). Adds a `VP9_WEBM` codec option, switches the muxer to WebM and the audio encoder to Opus when the chosen plan's mime is VP9, falls back to AVC/HEVC+MP4+AAC silently when the device has no VP9 surface encoder, and surfaces a "VP9 surface encoder not found" warning via `ProfessionalCodecCapabilities`. The pre-existing `verify_workflow_shell.py` 2-failure result is unchanged and unrelated.
**Companion docs:** `docs/BACKGROUND_REMOVAL_ENGINE_ROOT_CAUSE_AND_FIX.md` (engine rewrite), `docs/CLIP_LEVEL_PERSISTENT_BACKGROUND_REMOVAL.md` (still-image persistence), `docs/PHASE1_EXPORT_AUDIT.md` (export-flatten acknowledgement).
**Method:** static read of every load-bearing source site; cross-checked against the existing audit docs, the verifier and the on-disk test names. The original audit (sections 1–8) was conducted without modifying any code. Sections 5.1, 5.2 and 5.3 were added when Fix #1, Fix #2 and Fix #3 were implemented; the implementations themselves were validated only by the offline Python verifiers (no JDK / Android SDK / GPU in this environment).

---

## 1. Executive summary

The `SubjectCutoutStage` is **mathematically correct** for overlays: it writes a proper straight-alpha `vec4(src, a)` to a per-clip FBO that is *separate* from the main compositor FBO. The matte alpha is correct in the cutout texture.

The user-visible symptoms are caused by **three independent defects downstream of the cutout stage**, plus several secondary defects in the lifecycle/undo paths. In priority order:

| # | Defect | Where | Symptom reproduced |
|---|---|---|---|
| **P1** | The downstream layer shader `program2D` unconditionally forces `color.a = 1.0` for any layer drawn with `uPremultiply < 0.5 && uChromaEnabled == 0`. That is exactly the configuration used for an overlay with the default `NORMAL` blend mode. The matte alpha the cutout wrote is destroyed at sample time, so the overlay is composited as a fully opaque quad over the main track. | `GpuShaders.kt:244-247`, driven by `GpuCompositionRenderer.kt:1565, 1599-1603` | Symptom #1, #3 |
| **P2** | The compositor destination (`fboA`) is cleared to **opaque black** `glClearColor(0,0,0,1)` before every frame, unless the *chroma-key* feature is set to `"Transparent"`. The Remove-BG `MODE_TRANSPARENT` setting on the AI Matting panel does NOT take that branch (the two background systems are separate). So even if P1 were fixed, the destination behind a transparent cutout is opaque black. | `GpuCompositionRenderer.kt:1170-1176` | Symptom #2 |
| **P3** | The export encoder is H.264/AVC or H.265/HEVC inside an MP4 container. Both YUV 4:2:0 codecs **structurally discard the alpha channel**. The EGL config does request `EGL_ALPHA_SIZE = 8` (`EglCore.kt:142`), the shader writes correct premultiplied `(0,0,0,0)` for removed pixels (`SubjectCutoutStage.kt:1610-1615`), and the final blit disables blend — but the encoder reads `RGB = 0` and emits `Y = 0`. This is acknowledged verbatim in `docs/PHASE1_EXPORT_AUDIT.md:96` and the panel even warns the user at `AiMattingToolPanel.kt:417-422`. | `AsyncFramePipelineEngine.kt:537-595, 1150`, `VideoExporter.kt:32-33`, `ExportEncoderPlanner.kt:103-108` | Symptom #2 (structural, not a regression) |
| **P4** | For an OVERLAY with `MODE_VIDEO` background, the `cutoutBackgroundFrame` parameter only carries the **MAIN clip's** decoded video background (`PreviewCompositor.kt:281-283`, `AsyncFramePipelineEngine.kt:1879-1898`). The single synthetic `BACKGROUND_CLIP_ID = "cutout_background"` constant (`SubjectCutout.kt:343`) cannot describe more than one video background per frame. The overlay's cut shader falls back to `return original` (`SubjectCutoutStage.kt:1595`) and outputs `(src, 1)` — no cut at all. | `SubjectCutout.kt:343`, `PreviewCompositor.kt:281-283`, `AsyncFramePipelineEngine.kt:1879-1898` | Symptom #3 (video-background case) |
| **P5** | `SubjectCutoutRegistry.epoch` is a **single global `Int`** bumped whenever the *set* of cut-out clips changes (`SubjectCutout.kt:249-256`). Undo/toggle on overlay A bumps the global epoch, which clears overlay B's per-frame mask cache and discards any in-flight worker result for B via `maintainSlotEpoch` (`SubjectCutoutStage.kt:446-467`). B's perfectly good mask is dropped and re-segmented unnecessarily. | `SubjectCutout.kt:249-256`, `SubjectCutoutStage.kt:446-467` | Multiple-overlays + undo/redo symptoms |
| **P6** | `gpuRenderer.onContextLost()` is **never called from production code**. The SubjectCutoutStage's `onContextLost()` (which forgets GL handles without `glDelete*` because the context is dead) only runs if the renderer's `onContextLost()` runs, and that has zero call sites in `app/src/main`. On EGL context loss the slot handles stay in the Java-side `HashMap` pointing at GL names that no longer exist. | `GpuCompositionRenderer.kt:2891-2932` (defined, never called) | Memory leak symptom |
| **P7** | `ClipCutoutStore.prune`, `clearFiles`, `forgetClip` and `ClipCutoutRunner.forget` / `clear` are **dead code from production** — they are defined but no `app/src/main` code calls them. Matte files in `filesDir/clip_cutouts/` accumulate forever across clip deletes, toggle-offs, project closes and app upgrades. | `ClipCutoutStore.kt:143, 268, 275`; `ClipCutoutRunner.kt:238, 244` | Memory leak symptom (disk) |
| **P8** | The "reset" UX is just the main switch (`setClipBgRemoval(clipId, false, encoded)`). It only writes `isBackgroundRemoved = false`; it does NOT clear brush strokes, does NOT clear `clip.cutoutClip`, does NOT free the matte file. The "Clear" brush button has the additional side effect of **re-enabling** Remove BG if it was off. | `TimelineEngine.kt:2916-2929`, `AiMattingToolPanel.kt:107-109, 293`, `StudioViewModel.kt:4662-4667` | Undo/redo/reset symptom |
| **P9** | `mapBlendMode` collapses six distinct Photoshop blend modes (`Overlay`, `Darken`, `Color Burn`, `Soft Light`, `Hard Light`, `Color Dodge`) all onto `MULTIPLY`. `MULTIPLY` is `glBlendFuncSeparate(GL_DST_COLOR, GL_ZERO, GL_DST_ALPHA, GL_ZERO)`, which computes `out_rgb = dst.rgb * src.rgb` **regardless of `src.a`**. A full-bleed overlay with dark un-cut RGB (which is what the cutout wrote to its RGB channel for `MODE_TRANSPARENT` overlays — `vec4(src, a)` keeps straight RGB) would multiply the main toward black across the overlay's quad. | `GpuCompositionRenderer.kt:2599-2606`, `NextGenGpuCompositionEngine.cpp:299-318` | Symptom #1 if the user has chosen any of those 6 blend modes |
| **P10** | The base-layer (main clip) premultiplied branch is mis-blended by default. The cut shader writes `(src*a, a)` for the main track in `MODE_TRANSPARENT` (`uPremul = 1`), but `GpuCompositionRenderer.kt:873` composites the base layer with `mapBlendMode(frame.activeClip?.blendMode)`, which defaults to `NORMAL` (straight alpha). The matte edges are double-premultiplied. The existing audit doc claims this is "fixed by an explicit panel hint", but the renderer does not force `PREMULTIPLIED` blend for the base layer in transparent mode. | `SubjectCutoutStage.kt:1112, 1610-1615`, `GpuCompositionRenderer.kt:873` | Symptom #2 for the main-track-transparent case |

The most important conclusion: **P1, P2 and P4 are regressions or unfinished work in the overlay path**; **P3 is a structural encoder limitation** that cannot be fixed in the renderer; **P5-P8 are lifecycle/state-management bugs** that affect both main and overlay paths but are most visible when the user operates on multiple clips.

---

## 2. The pipeline (user action → encoded pixel), revisited for overlays

```
User toggles Remove BG on an overlay clip
  └─ AiMattingToolPanel → StudioViewModel.setBackgroundRemoval(clipId, true, params)
       ├─ TimelineEngine.setClipBgRemoval (coalesced "bg_remove:clipId" undo step)
       └─ hydrateBgRemoval(timeline) → SubjectCutoutRegistry.update(params) ← global epoch bump
  ↓ next frame
CompositionRenderGraph.present(frame, chromaBackgroundFrame, cutoutBackgroundFrame)
  └─ GpuCompositionRenderer.render()
       ├─ fboA.clear() ← glClearColor(0,0,0,1)         [P2]
       ├─ main clip: process → SubjectCutoutStage.apply(isBaseLayer=true) → NativeLayer
       ├─ for each overlay:
       │    ├─ resolveOverlayClipCutout()               ← only returns a record for still images
       │    ├─ resolveCutoutBackground(params, cutoutBackgroundFrame)
       │    │     └─ cutoutBackgroundFrame only carries MAIN's video bg → MODE_VIDEO overlay gets NONE  [P4]
       │    ├─ SubjectCutoutStage.apply(isBaseLayer=false)
       │    │     └─ cut() writes vec4(src, a) to slot.out FBO   ← correct straight alpha
       │    └─ NativeLayer(overlay, blendMode = mapBlendMode(overlay.blendMode))   [P9 if MULTIPLY-class]
       └─ renderNativeLayersKotlin:
            ├─ program2D shader:  if (uPremultiply < 0.5 && uChromaEnabled == 0) color.a = 1.0;  ← P1
            └─ glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)   ← straight alpha, but src.a is now 1
                  ⇒ out = src.rgb * 1 + dst.rgb * 0 = src.rgb      ← overlay fully replaces main!
  ↓ blit to framebuffer 0 (encoder surface)
  ↓ MediaCodec H.264/HEVC → MP4                            [P3: encoder strips alpha]
```

Three load-bearing details:

1. The cutout stage writes to its **own per-clip FBO** (`slot.out`), never to `fboA`. The main track's pixels in `fboMain2D` are not overwritten by an overlay's cut pass. The bug is **not** a buffer collision.
2. The cutout stage writes the **correct** alpha for an overlay (`vec4(src, a)` straight, so the track below is multiplied by `a`). The bug is **not** in the cut shader.
3. The bug is in the **layer shader that samples the cutout texture** (`program2D` in `GpuShaders.kt:244-247`) and in the **encoder that flattens the alpha** (H.264/HEVC in MP4). These are downstream of the cutout stage and have nothing to do with mask correctness.

---

## 3. Symptom-by-symptom root-cause analysis

### 3.1 Symptom #1 — Main video preview turns BLACK when Remove BG is applied to an overlay

**Reproduced by reading the code.** Three code paths can produce it; they are not mutually exclusive.

#### 3.1.1 P1 — The `program2D` shader destroys the cutout alpha (primary)

`GpuShaders.kt:243-247`:

```glsl
// Video / OES frames often arrive with A=0. Keep chroma-key free to
// rewrite alpha; otherwise force opaque so filters cannot export black.
if (uPremultiply < 0.5 && uChromaEnabled == 0) {
  color.a = 1.0;
}
```

The comment reveals the original intent: video textures from `SurfaceTexture` arrive with `a=0`, and the shader was patched to force `a=1` to prevent the (then-broken) export of black frames. The patch is unconditional for any non-premultiplied, non-chroma-keyed layer.

`GpuCompositionRenderer.kt:1565` sets `uChromaEnabled = 0` for every layer (the chroma key has its own dedicated path). `GpuCompositionRenderer.kt:1599-1603` sets `uPremultiply = 0` for any overlay whose blend mode is not `PREMULTIPLIED` and which is not text/sticker. The default overlay blend mode is `NORMAL` (`GpuCompositionRenderer.kt:2599-2606`). So an overlay with Remove BG MODE_TRANSPARENT hits both conditions:

- The cutout wrote `vec4(src, a)` to `slot.out` — correct straight alpha.
- The layer shader samples `slot.out`, reads `a`, then overwrites `color.a = 1.0` — the matte is discarded.
- The blend is `glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)` (`GpuCompositionRenderer.kt:1594`), with `src.a = 1` → `out = src.rgb * 1 + dst.rgb * 0 = src.rgb`.
- The overlay's RGB at "background" pixels is the un-cut overlay RGB (the cut shader put `src` into RGB and `a` into alpha at `SubjectCutoutStage.kt:1614`). The compositor paints that RGB opaquely over the main track.

For a full-bleed overlay, the entire main track is replaced by the uncut overlay RGB. For a PIP overlay, only the PIP area is replaced. If the overlay source's cleared/letterboxed regions are 0, the user sees black. Otherwise the user sees the overlay's original (uncut) frame.

**This is the most direct explanation of symptom #1.**

#### 3.1.2 P9 — MULTIPLY-class blend modes ignore the matte alpha

`GpuCompositionRenderer.kt:2599-2606`:

```kotlin
private fun mapBlendMode(mode: String?): NativeBlendMode = when (mode?.lowercase()) {
  "normal" -> NativeBlendMode.NORMAL
  "additive", "add" -> NativeBlendMode.ADDITIVE
  "screen" -> NativeBlendMode.SCREEN
  "multiply" -> NativeBlendMode.MULTIPLY
  "overlay", "darken", "color burn", "soft light", "hard light", "color dodge" -> NativeBlendMode.MULTIPLY
  "premultiplied" -> NativeBlendMode.PREMULTIPLIED
  else -> NativeBlendMode.NORMAL
}
```

Six distinct Photoshop blend modes all collapse onto `MULTIPLY`. `NextGenGpuCompositionEngine.cpp:299-318` implements `MULTIPLY` as:

```cpp
case BlendMode::MULTIPLY:
  glBlendFuncSeparate(GL_DST_COLOR, GL_ZERO, GL_DST_ALPHA, GL_ZERO);
  break;
```

`out_rgb = dst.rgb * src.rgb` regardless of `src.a`. The matte alpha is bypassed entirely. A full-bleed overlay carrying dark RGB (which is exactly what the cutout writes for `MODE_TRANSPARENT` — straight RGB is the uncut overlay picture) multiplies the main toward black across the overlay's quad.

If the user has chosen one of the six collapsed modes for the overlay, this is the most plausible code-level explanation of symptom #1 that does not require the cut shader to be broken.

#### 3.1.3 P10 — Base-layer premultiply mismatch (when the main clip itself has MODE_TRANSPARENT)

The main track with `MODE_TRANSPARENT` writes `(src*a, a)` (premultiplied) because `uPremul = 1` for `isBaseLayer = true` (`SubjectCutoutStage.kt:1112, 1610-1615`). But `GpuCompositionRenderer.kt:873` composites the base layer with `mapBlendMode(frame.activeClip?.blendMode)`, defaulting to `NORMAL` (straight-alpha blend). The compositor then computes:

```
out = src.rgb * src.a + dst.rgb * (1 - src.a)
    = (src*a) * a + dst * (1-a)
    = src*a² + dst*(1-a)
```

The matte edges are **double-premultiplied**: the cutout RGB is already premultiplied by `a`, then the compositor multiplies by `a` again. The matte fringe turns black, and where `a=0` the RGB was `(0,0,0)` anyway, so the entire background region is `(0,0,0)`.

This explains a "main track looks dark at the edges / black in the background" report, which the user might describe as "main video black". It is not exactly the user's symptom (the user's report is overlay-on-main), but it is in the same family and is currently unmitigated by code.

---

### 3.2 Symptom #2 — Exported video has BLACK background instead of transparency

**Reproduced by reading the code.** Three contributing causes; P3 is structural and dominant.

#### 3.2.1 P3 — H.264/HEVC in MP4 cannot carry alpha (structural)

`AsyncFramePipelineEngine.kt:537-595` configures the encoder with `KEY_COLOR_FORMAT = COLOR_FormatSurface` and a MIME of `video/avc` or `video/hevc`. `VideoExporter.kt:32-33`:

```kotlin
H264_AVC("H.264 / AVC (Universal)", MediaFormat.MIMETYPE_VIDEO_AVC),
H265_HEVC("H.265 / HEVC (High Efficiency 4K)", MediaFormat.MIMETYPE_VIDEO_HEVC)
```

`AsyncFramePipelineEngine.kt:1150`:

```kotlin
MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
```

No `MUXER_OUTPUT_WEBM` / `MIMETYPE_VIDEO_VP9` / `MIMETYPE_VIDEO_VP8` / HEVC-alpha profile is offered anywhere in the repo. Android's HW H.264/HEVC encoders convert RGB→YUV 4:2:0 and discard alpha by definition. Where the renderer wrote `(0,0,0,0)` premultiplied, the encoder reads `RGB=0` and emits `Y=0`.

`docs/PHASE1_EXPORT_AUDIT.md:96` already acknowledges this verbatim: *"Transparent holes therefore read as **black** in the final MP4 — which is the reported symptom."*

`AiMattingToolPanel.kt:417-422` even warns the user in the UI that `MODE_TRANSPARENT` on the main track will export as black. The warning is asymmetric: the same warning is not shown for an overlay clip.

#### 3.2.2 P2 — The intermediate FBO is cleared to opaque black

`GpuCompositionRenderer.kt:1170-1176`:

```kotlin
if (chromaKey.enabled && chromaKey.backgroundType == "Transparent") {
  GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f)
} else {
  GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
}
GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
```

The Remove-BG `MODE_TRANSPARENT` setting on the AI Matting panel is **not** the same as `chromaKey.backgroundType == "Transparent"` (the two background systems are separate — see `ChromaKeyResolver.kt:32-55`). So for a Remove-BG clip with no chroma key, `fboA` is cleared to opaque black. Even if P1 were fixed and the cutout alpha were preserved through the layer shader, the destination behind the cutout is opaque black, so the composited output is `(0,0,0,1)` — exactly the symptom.

The final blit at `GpuCompositionRenderer.kt:1241-1247` does the same thing on framebuffer 0 (the encoder input surface):

```kotlin
GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)          // opaque black
GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
GLES20.glDisable(GLES20.GL_BLEND)
blitToSurface(currentInputTex, flipY = flipYForEncoder, flipX = flipXForEncoder)
```

The blit runs with `glDisable(GL_BLEND)`, so the source REPLACES the destination. If `fboA` had `(0,0,0,0)` somewhere, framebuffer 0 ends up `(0,0,0,0)`. The encoder still emits black because it ignores alpha. So P2 is currently masked by P3, but P2 would also produce black even on a hypothetical alpha-preserving encoder.

#### 3.2.3 P4 — Overlay's MODE_VIDEO background is never decoded

`PreviewCompositor.kt:281-283`:

```kotlin
val cutoutParams = SubjectCutoutRegistry.paramsFor(evaluated.activeClip?.id)
val cutoutBackgroundClip = BgRemoveResolver.backgroundClip(cutoutParams)
val cutoutBackgroundVideoId = cutoutBackgroundClip?.takeIf { it.isVideo }?.id
```

Only `evaluated.activeClip?.id` (the MAIN) is queried. Overlays are never iterated.

`AsyncFramePipelineEngine.kt:1879-1898` does the same for export — only the main's video background is decoded.

`BgRemoveResolver.BACKGROUND_CLIP_ID = "cutout_background"` (`SubjectCutout.kt:343`) is a single, fixed synthetic clip id. The system literally cannot describe more than one cutout video background at a time.

When an OVERLAY has `MODE_VIDEO` and the MAIN has no Remove BG (or a different video), `cutoutBackgroundFrame` arrives null, `resolveCutoutBackground` returns `CutoutBackground.NONE`, the cut shader sees `uBgAvailable = 0` (`SubjectCutoutStage.kt:1101`) and falls back to `return original` (`SubjectCutoutStage.kt:1595`). The output is then `(mix(src, src, a), 1) = (src, 1)` — full opaque, **no cut at all**.

For an overlay with `MODE_IMAGE`, the cutout works because `chromaBackgroundTexture(uri)` is a per-URI cache, not a per-frame decoded texture.

This produces the "overlay's background is not actually removed" symptom for the `MODE_VIDEO` case, in both preview and export.

---

### 3.3 Symptom #3 — Overlay's background is not actually removed / no transparency generated

**Reproduced by reading the code.** Three cases; P1 is dominant, P4 covers video backgrounds, P5+P6 cover transient drops.

#### 3.3.1 P1 — Matte alpha destroyed by `program2D` (see §3.1.1)

The cut shader writes `vec4(src, a)` for the overlay, but the layer shader forces `color.a = 1.0` before blending. The matte is discarded at sample time. The overlay is composited as fully opaque. **This is the primary cause of "no transparency generated".**

#### 3.3.2 P4 — Overlay's MODE_VIDEO background never decoded (see §3.2.3)

The cut shader falls back to `return original` because `uBgAvailable = 0`. Output is `(src, 1)` — no cut at all.

#### 3.3.3 P5+P6 — Mask dropped on epoch bump / context loss (transient)

If the user toggles/undoes Remove BG on a *different* clip while the overlay is on screen, the global epoch bumps (`SubjectCutout.kt:249-256`), `maintainSlotEpoch` clears the overlay's mask cache and discards any in-flight worker result (`SubjectCutoutStage.kt:446-467`), and the next frame returns `srcTex` (pass-through) until a new mask is computed. The user sees the uncut overlay for a few frames.

If the EGL context is lost and recovered (P6 — `gpuRenderer.onContextLost()` is never called), the slot handles are stale; the next apply may GL-error and fall through to the exception handler at `SubjectCutoutStage.kt:357-359`, which also returns `srcTex`.

Both of these are *transient* pass-through paths, not "no transparency ever". They produce flicker, not a steady "background not removed".

---

### 3.4 Symptom #4 — Preview and exported video look different

**Reproduced by reading the code.** Two distinct sources; both are structural.

#### 3.4.1 The destination differs (preview honors alpha, export doesn't)

- **Preview's framebuffer 0** is a `SurfaceTexture` owned by a `TextureView` (`PreviewCompositor.kt:154`, `PreviewCompositorView.kt:21-36`). SurfaceFlinger composites the TextureView against the editor background using the buffer's alpha. Alpha=0 lets the editor view behind show through → user sees "transparency".
- **Export's framebuffer 0** is `MediaCodec.createInputSurface()` (`AsyncFramePipelineEngine.kt:669`). The H.264/HEVC encoder reads RGB and discards alpha → encoded as black.

Both EGL configs request `EGL_ALPHA_SIZE = 8` (`EglCore.kt:142`), so the FBO has alpha. The only structural difference is `EGL_RECORDABLE_ANDROID = 1` for export (`AsyncFramePipelineEngine.kt:1053`), which is the encoder-surface requirement and does not change alpha.

`CompositionRenderGraph.kt:50-53` confirms the only structural code difference between the two paths is `deterministicMasks` (and `flipY`):

```kotlin
val PREVIEW = FramePresentation(flipY = false, flipX = false, deterministicMasks = false)
fun export(flipY: Boolean) = FramePresentation(flipY = flipY, flipX = false, deterministicMasks = true)
```

The renderer's shader, FBO layout, blend state and clear color are identical between preview and export. The mismatch is **purely in the destination's interpretation of alpha**, which is downstream of the renderer.

#### 3.4.2 Mask freshness differs

- Preview: async mask, may show a mask up to ~400 ms old (`MaskAnalysisCadence.holdUs`), with inter-frame motion extrapolation via `maskShiftUv` (`SubjectCutoutStage.kt:700-717`).
- Export: `blocking = true`, one segmentation per frame, no temporal blend, no motion extrapolation.

This produces a small matte-freshness difference on fast pans (the preview's matte can trail the export's by a few frames), but the composition (order, background, colour) is identical. This is acknowledged at `docs/BACKGROUND_REMOVAL_ENGINE_ROOT_CAUSE_AND_FIX.md:412-414` as a deliberate trade-off.

The combination of §3.4.1 + P1 makes the mismatch severe: the preview shows "track below visible through the overlay" (because SurfaceFlinger honors the cutout's alpha), and the export shows "opaque uncut overlay" (because the encoder strips the cutout's alpha AND the layer shader already destroyed it). Two completely different downstream interpretations of the same correct cutout texture.

---

### 3.5 Symptom #5 — WebGL/GPU texture handling / alpha channel

**WebGL is not in use.** The renderer is OpenGL ES 2.0/3.0 via EGL (no WebView, no WebGL). The relevant question is "GPU texture handling for the alpha channel", and the answer is **mostly correct, with one real leak and one asymmetry**.

#### 3.5.1 The cutout stage's GL state save/restore is correct in `apply()` (4 texture units)

`SubjectCutoutStage.kt:255-271` saves FBO, viewport, program, **all four texture units** (0, 1, 2, 3), VAO, array buffer, blend, depth, scissor. The restore block at `:361-377` restores all of them. `glPixelStorei(GL_UNPACK_ALIGNMENT, 1)` is set in `uploadMaskBytes` (`:1008`) before every `glTexImage2D` for the LUMINANCE mask. The shader uses 4 distinct sampler units (`uTex=0, uMask=1, uBg=2, uBrush=3` at `:1047-1105`) with no collision.

`SubjectCutoutStage` slots are keyed by `clipId` (`:142` `private val slots = HashMap<String, Slot>()`, `:290` `slots.getOrPut(clipId) { Slot() }`). Each slot owns its own `out` and `read` `GlFramebuffer`s (`:65-67`). Main and overlay clips have different `clipId`s, so they get different slots and different FBOs. The main track's pixels in `fboMain2D` are never overwritten by an overlay's cut pass.

#### 3.5.2 Real leak — `GL_UNPACK_ALIGNMENT`, `glClearColor`, `glBlendFunc` not restored

`SubjectCutoutStage.kt:1008` sets `GL_UNPACK_ALIGNMENT = 1` and never restores it. The save/restore block does not capture it. The compositor's RGBA uploads (4 bytes/pixel) are alignment-agnostic so this is currently benign, but a future RGB upload with non-4-aligned rows would misread.

`SubjectCutoutStage.kt:1043, 1190` set `glClearColor(0,0,0,0)` and `:1194` sets `glBlendFunc(GL_ONE, GL_ONE)` for the brush raster pass. Neither is restored. The save/restore block captures only the blend *enable* bit, not the blend *function* or the clear color. Both are currently masked because the compositor re-sets them at `GpuCompositionRenderer.kt:1172-1175` and `:1585-1597` before drawing, but they are real defects.

#### 3.5.3 Asymmetry — `ensureMask` only saves 2 texture units

`SubjectCutoutStage.kt:774-781` saves only units 0 and 1, and `:806-822` restores only those. `ensureMask` is the entry point for body-mask effects (`BodyMaskFxStage`, `RetouchStage`, `GpuCompositionRenderer.kt:730, 3056`). If a body-mask effect runs between two `apply()` calls, units 2 and 3 may carry stale bindings from a previous pass. In practice the body-mask path does not touch units 2/3, but the asymmetry is a latent risk.

#### 3.5.4 EGL config has alpha — the GPU pipeline is not the alpha-loss site

`EglCore.kt:138-147` requests `EGL_ALPHA_SIZE = 8` and (for export) `EGL_RECORDABLE_ANDROID = 1`. The intermediate `GlFramebuffer.setup()` allocates `GL_RGBA` / `GL_UNSIGNED_BYTE` (`GlFramebuffer.kt:40-44`), so the cutout FBO has a real, sampleable alpha channel. The shader writes correct premultiplied `(0,0,0,0)` for removed pixels on the base layer (`SubjectCutoutStage.kt:1610-1615`, pinned by `toolchain/verify/verify_bg_remove_engine.py:692`).

The alpha is **not lost in the GPU pipeline**. It is lost in the encoder (P3) and in the `program2D` shader (P1).

---

### 3.6 Symptom #6 — Undo/redo/reset

**Reproduced by reading the code.** The undo framework itself is sound; the perceived failures are caused by P5 (global epoch) and P8 (reset semantics).

#### 3.6.1 The undo framework

Two distinct undoable mutations:

- `setClipBgRemoval(clipId, enabled, encoded)` — toggling + slider/brush look. Coalesced with an 800 ms same-key window (`TimelineEngine.kt:2916-2929`, `:645-654`). The coalesce key is `"bg_remove:$clipId"`, so a slider burst on one clip = one undo step; two different clips get separate steps.
- `setClipCutoutRecord(clipId, encoded)` — the persistent matte result. Deliberately NOT coalesced, recorded as a single atomic `TimelineActionType.BG_REMOVAL` step (`TimelineEngine.kt:2872-2892`, `TimelineActionManager.kt:50-51`).

Undo restores the whole `Timeline` snapshot (`action.beforeState`). The GL side is fed back via `StudioViewModel.hydrateBgRemoval(timeline)` (`:4728-4753`), which calls `SubjectCutoutRegistry.update` and `ClipCutoutStore.update`.

#### 3.6.2 P5 — Global epoch invalidates B when A is undone

`SubjectCutout.kt:249-256`:

```kotlin
fun update(newParams: Map<String, BgRemoveParams>) {
  if (newParams.keys != params.keys) {
    epoch++
    _status.value = CutoutStatus.IDLE
  }
  params = newParams
}
```

The epoch is a single process-wide `Int`. Undo on overlay A removes it from `fromTimeline` → `newParams.keys != params.keys` → `epoch++`. The next frame, `SubjectCutoutStage.apply()` for overlay B reads the bumped epoch and runs `maintainSlotEpoch` (`:446-467`):

```kotlin
private fun maintainSlotEpoch(slot: Slot, epoch: Int, clipId: String) {
  if (slot.epoch == epoch) return
  SubjectMaskFrameCache.clearClip(clipId)
  slot.epoch = epoch
  slot.hasMask = false
  slot.maskBucket = Long.MIN_VALUE
  slot.maskKeyUs = Long.MIN_VALUE
  slot.lastAlpha = null
  slot.pending.set(null)
  ...
  slot.maskCache.clear()    // LRU per-bucket mask pixels dropped
  slot.analysed = 0
  slot.cacheHits = 0
}
```

B's mask cache is cleared, B's pending worker result is dropped. B's next frame returns `srcTex` (pass-through) until a new mask is computed. The user sees the uncut overlay for a few frames after undoing a *different* clip's Remove BG.

For still-image overlays, `slot.clipMaskTex` and `slot.clipMaskKey` are NOT cleared by `maintainSlotEpoch`, so the persistent matte is reused via `ensureClipMask` and no re-segmentation happens. So P5 affects only video overlays.

#### 3.6.3 P8 — "Reset" semantics

There is no `resetBgRemoval` function. "Reset" is achieved by toggling the main switch off (`AiMattingToolPanel.kt:107-109`), which calls `setClipBgRemoval(clipId, false, params)`. This only writes `isBackgroundRemoved = false` and `bgRemove = encoded`. It does NOT:

- clear brush strokes (`params.brush` survives in `bgRemove` until the user explicitly taps "Clear");
- clear `clip.cutoutClip` (the encoded `ClipCutoutRecord` stays on the clip);
- free the matte file on disk (see P7).

`pruneSlots` does run on the next epoch and does `releaseSlot(slot, deleteGl = true)` which `glDeleteTextures` on `clipMaskTex`, `maskTex`, `brush.release()`, `out.release()`, `read.release()` (`SubjectCutoutStage.kt:1266-1296`). So the **GL resources are freed** on toggle-off, but the **disk file is not**.

The "Clear" brush button (`AiMattingToolPanel.kt:293`) calls `clearCutoutBrush(clipId)` (`StudioViewModel.kt:4662-4667`):

```kotlin
fun clearCutoutBrush(clipId: String) {
  val clip = clipForBrush(clipId) ?: return
  val params = BgRemoveCodec.decode(clip.bgRemove)
  if (params.brush.isEmpty()) return
  setBackgroundRemoval(clipId, true, params.copy(brush = emptyList()))
}
```

Note `setBackgroundRemoval(clipId, true, …)` — clearing the brush **re-enables** Remove BG if it was off. This is an undocumented UX side effect.

#### 3.6.4 Undo of the matte step orphans the GL texture temporarily

On undo of `setClipCutoutRecord`, `clip.cutoutClip` becomes `null`, `isBackgroundRemoved` stays `true`. `hydrateBgRemoval` skips the clip; `ClipCutoutStore.update(emptyForThisClip)` bumps its own epoch and removes the matte bytes from `memoryCache`; but `SubjectCutoutRegistry.update` does NOT bump the registry epoch (the clip is still in `fromTimeline` because `isBackgroundRemoved = true`). So `pruneSlots` does nothing and `slot.clipMaskTex` is NOT released — it is *temporarily orphaned* (allocated but unused). It is reused on the next matte via `uploadMaskBytes(..., texOverride = slot.clipMaskTex)`.

The on-disk matte file is also NOT deleted on undo — it sits in `filesDir/clip_cutouts/` and is reused if the user redoes (`cutoutClip` is restored). This is a deliberate "do not lose work on undo" choice, but it means undo does not free disk space.

---

### 3.7 Symptom #7 — Multiple overlays

**Reproduced by reading the code.** Storage isolation is correct; the perceived "state leakage" is P5 (global epoch) + the `SubjectMaskFrameCache` LRU of only 8 entries.

#### 3.7.1 Storage isolation is correct

`SubjectCutoutRegistry.params` is `Map<String, BgRemoveParams>` keyed by clip id (`SubjectCutout.kt:227`). `SubjectCutoutStage.slots` is `HashMap<String, Slot>` keyed by clip id (`:142`). Three overlays with Remove BG get three distinct entries in each. No slot is ever mutated by a different clipId — verified by reading every write site.

#### 3.7.2 `SubjectMaskFrameCache` is a process-wide LRU of 8

`SubjectMaskFrameCache.kt:9, 12-15`:

```kotlin
const val MAX_ENTRIES = 8
private val masks = object : LinkedHashMap<Key, SubjectMaskPixels>(16, 0.75f, true) {
  override fun removeEldestEntry(...): Boolean = size > MAX_ENTRIES
}
```

Only 8 mask frames are cached **across all clips**. Three overlays using body-mask effects (`BodyMaskFxStage.apply`, `RetouchStage.apply`) will thrash each other out of the cache within seconds of scrubbing. This produces a visible "the mask flickers / re-segments" symptom when more than ~2 overlays have Remove BG and at least one of them is also feeding a body-mask effect.

#### 3.7.3 P4 — Only one cutout video background per frame

The single `cutoutBackgroundFrame` parameter to `CompositionRenderGraph.present` only carries the MAIN's decoded video background. If two overlays both have `MODE_VIDEO`, only the main's video bg is decoded; the overlays fall back to "no cut". The `BACKGROUND_CLIP_ID = "cutout_background"` constant (`SubjectCutout.kt:343`) cannot describe per-overlay backgrounds.

#### 3.7.4 P5 — Global epoch (see §3.6.2)

Toggling/undoing Remove BG on overlay A bumps the global epoch, which invalidates overlay B's mask cache. The most likely explanation of "state leakage between overlays".

---

### 3.8 Symptom #8 — Memory leaks / failed state recovery

**Reproduced by reading the code.** Two real leaks (P6 GL, P7 disk) and one frame-cache thrash (see §3.7.2).

#### 3.8.1 P6 — GL textures leak on EGL context loss

`SubjectCutoutStage.release()` (`:1311-1322`) and `onContextLost()` (`:1299-1307`) both exist:

```kotlin
fun release() {
  slots.values.forEach { releaseSlot(it, deleteGl = true) }
  slots.clear()
  ...
}

fun onContextLost() {
  slots.values.forEach { releaseSlot(it, deleteGl = false) }   // no glDelete; handles are dead already
  slots.clear()
  ...
}
```

But `GpuCompositionRenderer.onContextLost()` (`:2891-2932`) — which is the only production caller of `subjectCutoutStage.onContextLost()` — **has zero call sites in `app/src/main`**. Verified by searching for every `onContextLost(` call in the production Kotlin tree.

What production DOES call:
- `VideoCompositionEngine.releaseGpu()` → `gpuRenderer.release()` → `subjectCutoutStage.release()` (`VideoCompositionEngine.kt:74-76`). Called from `StudioViewModel.onCleared()` (`:5941`).
- `PreviewCompositor.release()` → `renderer?.release()` (`PreviewCompositor.kt:188`).
- `AsyncFramePipelineEngine` export pipeline → `gpuRenderer?.release()` (`:2296`).

So `release()` is called on normal teardown. But `onContextLost()` is never called. If the EGL context is reclaimed while the editor is alive (app backgrounded, memory pressure, the OS revoking the context), the slot handles (`maskTex`, `clipMaskTex`, `brush`, `out`, `read`) remain in the Java-side `HashMap` pointing at GL names that no longer exist. The next `apply()` issues GL commands against stale names; the driver may silently no-op or reset the context. The textures are never `glDeleteTextures`'d (they don't exist anymore on the driver side, but the Java-side slot still thinks it owns them).

#### 3.8.2 P7 — Matte files on disk are never pruned

`ClipCutoutStore.prune(context, keep)` (`ClipCutoutStore.kt:275-276`) — never called from production.
`ClipCutoutStore.clearFiles(context)` (`ClipCutoutStore.kt:268`) — never called from production.
`ClipCutoutStore.forgetClip(clipId)` (`ClipCutoutStore.kt:143`) — only called from `ClipCutoutRunner.forget(clipId)` (`ClipCutoutRunner.kt:238-242`), which is **never called from production**.
`ClipCutoutStore.clear()` (`ClipCutoutStore.kt:150-154`) — only called from `ClipCutoutRunner.clear()` (`ClipCutoutRunner.kt:244-248`), which is **never called from production**.
`StudioViewModel.onCleared()` calls `SubjectCutoutRegistry.clear()` (`:5932`) but does NOT call `ClipCutoutStore.clear()` or `ClipCutoutRunner.clear()`.

So matte files in `filesDir/clip_cutouts/` accumulate forever — across clip deletes, toggle-offs, project closes, and app upgrades. The audit doc `CLIP_LEVEL_PERSISTENT_BACKGROUND_REMOVAL.md` admits this at §5.5, but actually the prune-on-hydrate mentioned there is not wired up either; only the in-memory record map is replaced.

#### 3.8.3 P — `SubjectMaskFrameCache` LRU of 8 (see §3.7.2)

Process-wide LRU; multiple overlays thrash.

#### 3.8.4 Failed-state recovery — per-frame latch appears fixed; clip-level latch is by design

Per-frame path: `MAX_FAILURES = 3` (`SubjectCutoutStage.kt:1380`). `noteFailure` (`:1318-1324`) sets `CutoutStatus.UNAVAILABLE` only after 3 consecutive failures. The latch is **reset on any epoch change** (`:284-286`), and the stage's UNAVAILABLE gate at `:253` allows the bundled model to keep running if it is verified available:

```kotlin
if (SubjectCutoutRegistry.status.value == CutoutStatus.UNAVAILABLE && !SubjectMaskWorker.isAvailable) return srcTex
```

So if the bundled model is working, the latch does NOT short-circuit. The "latched UNAVAILABLE for the session" bug from `BACKGROUND_REMOVAL_ENGINE_ROOT_CAUSE_AND_FIX.md:69` appears to be **fixed in the current source**.

Clip-level path (still images): `MAX_ATTEMPTS = 3` with backoff `{1500, 4000, 10000}` ms (`ClipCutoutRunner.kt:46, 48-49`). After 3 attempts, the runner stops and the record stays `UNAVAILABLE` until the user presses Retry. This is by design — silent retry inside the backoff window could spin in a loop.

`StudioViewModel.retryBackgroundRemoval()` (`:4678-4691`) bumps the global epoch (P5 side effect) and calls `SubjectMaskWorker.resetAvailability`. It does NOT reset `ClipCutoutRunner`'s per-clip attempts; for the clip-level latch the user has to press `retryClipCutout(clipId)` (`:5988-5995`).

#### 3.8.5 Brush raster GL state leak

`SubjectCutoutStage.kt:1190-1243` — the brush raster pass enables `GL_BLEND`, sets `glBlendFunc(GL_ONE, GL_ONE)` (additive), draws, then disables `GL_BLEND`. It does NOT restore the previous `glBlendFunc` — only the previous blend *enable* bit is restored in `apply()`'s finally block (`:375`). In practice the compositor re-sets `glBlendFunc` per layer (`GpuCompositionRenderer.kt:1585-1597`), so the leak is masked, but it is a real defect.

---

## 4. Code-location index

| Defect | File | Line |
|---|---|---|
| P1: `color.a = 1.0` override | `GpuShaders.kt` | 244-247 |
| P1 trigger: `uPremultiply = 0` for overlay | `GpuCompositionRenderer.kt` | 1599-1603 |
| P1 trigger: `uChromaEnabled = 0` for all layers | `GpuCompositionRenderer.kt` | 1565 |
| P2: compositor clear to opaque black | `GpuCompositionRenderer.kt` | 1170-1176 |
| P2: framebuffer 0 clear to opaque black | `GpuCompositionRenderer.kt` | 1241-1247 |
| P3: H.264/HEVC encoder config | `AsyncFramePipelineEngine.kt` | 537-595 |
| P3: MP4 muxer | `AsyncFramePipelineEngine.kt` | 1150 |
| P3: codec enum (only AVC/HEVC) | `VideoExporter.kt` | 32-33 |
| P3: encoder ladder | `ExportEncoderPlanner.kt` | 103-108 |
| P3: EGL alpha config (correct) | `EglCore.kt` | 138-147 |
| P3: shader writes correct (0,0,0,0) | `SubjectCutoutStage.kt` | 1610-1615 |
| P3: existing acknowledgement | `docs/PHASE1_EXPORT_AUDIT.md` | 96 |
| P4: only MAIN's video bg decoded (preview) | `PreviewCompositor.kt` | 281-283 |
| P4: only MAIN's video bg decoded (export) | `AsyncFramePipelineEngine.kt` | 1879-1898 |
| P4: single `BACKGROUND_CLIP_ID` | `SubjectCutout.kt` | 343 |
| P4: cut shader fallback to `original` | `SubjectCutoutStage.kt` | 1595 |
| P5: global epoch bump | `SubjectCutout.kt` | 249-256 |
| P5: `maintainSlotEpoch` clears cache | `SubjectCutoutStage.kt` | 446-467 |
| P6: `onContextLost` defined but unused | `GpuCompositionRenderer.kt` | 2891-2932 |
| P6: `subjectCutoutStage.onContextLost` | `SubjectCutoutStage.kt` | 1299-1307 |
| P7: `ClipCutoutStore.prune` unused | `ClipCutoutStore.kt` | 275 |
| P7: `ClipCutoutStore.clearFiles` unused | `ClipCutoutStore.kt` | 268 |
| P7: `ClipCutoutStore.forgetClip` unused from prod | `ClipCutoutStore.kt` | 143 |
| P7: `ClipCutoutRunner.forget` unused from prod | `ClipCutoutRunner.kt` | 238 |
| P8: `setClipBgRemoval` (no reset) | `TimelineEngine.kt` | 2916-2929 |
| P8: panel toggle (reset = switch off) | `AiMattingToolPanel.kt` | 107-109 |
| P8: "Clear" re-enables Remove BG | `StudioViewModel.kt` | 4662-4667 |
| P9: 6 blend modes collapse to MULTIPLY | `GpuCompositionRenderer.kt` | 2599-2606 |
| P9: MULTIPLY impl | `NextGenGpuCompositionEngine.cpp` | 299-318 |
| P10: base layer uses straight-alpha blend | `GpuCompositionRenderer.kt` | 873 |
| P10: cut shader premultiplies base layer | `SubjectCutoutStage.kt` | 1112, 1610-1615 |
| GL state leak: `GL_UNPACK_ALIGNMENT` | `SubjectCutoutStage.kt` | 1008 |
| GL state leak: `glClearColor` not restored | `SubjectCutoutStage.kt` | 1043, 1190 |
| GL state leak: `glBlendFunc` not restored | `SubjectCutoutStage.kt` | 1194 |
| `ensureMask` only saves 2 texture units | `SubjectCutoutStage.kt` | 774-822 |
| `SubjectMaskFrameCache` LRU of 8 | `SubjectMaskFrameCache.kt` | 9 |
| Compositor per-layer blend re-applied | `GpuCompositionRenderer.kt` | 1583-1597 |
| Slot map keyed by clipId | `SubjectCutoutStage.kt` | 142, 290 |
| Cut shader MODE_TRANSPARENT overlay branch | `SubjectCutoutStage.kt` | 1610-1616 |
| Cut shader MODE_TRANSPARENT base branch | `SubjectCutoutStage.kt` | 1610-1615 |
| Verifier pins `vec4(0,0,0,0)` for premul base | `toolchain/verify/verify_bg_remove_engine.py` | 692 |
| `release()` called from `onCleared` | `StudioViewModel.kt` | 5941 |
| `release()` chain | `VideoCompositionEngine.kt` | 74-76 |

---

## 5. Recommended fixes (audit only — no code changes were made)

In order of impact, with the smallest correct change in each case:

> **Implementation status:** Fix 1, Fix 2 and Fix 3 are implemented on `main` (commits after `1049cff`, `bb29399` and `0494212` respectively); see §5.1, §5.2 and §5.3 for the implementation logs. Fixes 4–11 remain unimplemented as of 2026-11-18.

### Fix 1 (P1) — Stop the `program2D` shader from forcing `color.a = 1.0` for cutout-fed overlay layers

The override at `GpuShaders.kt:244-247` exists to defend against `SurfaceTexture`-sourced video frames that arrive with `a=0`. For a layer whose source is a `SubjectCutoutStage` `slot.out` texture (which has correct alpha), the override destroys the matte. Two options:

- **Targeted**: add a per-layer `preserveAlpha` flag (set by `GpuCompositionRenderer` when the layer's source is a cutout texture in `MODE_TRANSPARENT`), and gate the override on `uPremultiply < 0.5 && uChromaEnabled == 0 && !preserveAlpha`. **← Implemented (see §5.1).**
- **Inversion**: for an overlay with active `MODE_TRANSPARENT` Remove BG, render its layer with `blendMode = NativeBlendMode.PREMULTIPLIED` and `uPremultiply = 1`, and have the cut shader write premultiplied `vec4(src*a, a)` for overlays in `MODE_TRANSPARENT` (i.e. invert the `isBaseLayer` branch in the shader). The layer shader's `color.a = 1.0` override is gated on `uPremultiply < 0.5`, so this also dodges the override.

Either fix requires touching `GpuShaders.kt`, `GpuCompositionRenderer.kt` and possibly `SubjectCutoutStage.kt`. The fix must be validated by `BodyEffectsPipelineInstrumentedTest`'s two device tests (color composite + transparent/premultiplied background).

### Fix 1 — Implementation log (5.1)

**Approach:** Targeted. A new per-layer `preserveAlpha: Boolean = false` field on `NativeLayer` (default `false` preserves the historical behaviour), a new `uniform float uPreserveAlpha;` in the Kotlin fallback's `program2D` fragment shader, and a per-layer `glUniform1f` call in `renderNativeLayersKotlin` that mirrors the existing `uPremultiply` plumbing. The override is now gated:

```glsl
if (uPremultiply < 0.5 && uChromaEnabled == 0 && uPreserveAlpha < 0.5) {
  color.a = 1.0;
}
```

The native C++ engine's `FS2D` (`NextGenGpuCompositionEngine.cpp:24-39`) does NOT have the override, so the native path is already correct for overlays and the new flag is ignored there.

**Activation rule (`GpuCompositionRenderer.kt` overlay layer construction):** `preserveAlpha = true` only when **all three** of the following hold:

1. The overlay has Remove BG enabled (`ovParams != null`).
2. The user picked `MODE_TRANSPARENT` (`ovParams.mode == BgRemoveParams.MODE_TRANSPARENT`). Non-transparent modes (color / blur / image / video) write `alpha = 1.0` in the cut shader anyway, so the override is a no-op for them.
3. The cutout stage actually produced a fresh texture this frame (`ovCutoutTexId != ovSettled`). Pass-through (mask not yet available, or stage UNAVAILABLE, or any other early-return path in `SubjectCutoutStage.apply`) leaves the source `SurfaceTexture` frame bound, whose alpha may legitimately be 0 — the override is correct there.

**Files touched:**

| File | Change |
|---|---|
| `app/src/main/java/com/example/engine/composition/gpu/NativeRenderBridge.kt` | New `preserveAlpha: Boolean = false` field on `NativeLayer`. Defaults to `false` so all existing call sites behave unchanged. |
| `app/src/main/java/com/example/engine/composition/gpu/GpuShaders.kt` | New `uniform float uPreserveAlpha;` declaration; the override at line ~249 is gated on `uPreserveAlpha < 0.5`. |
| `app/src/main/java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt` | `renderNativeLayersKotlin` looks up `uPreserveAlpha` and sets it per layer; the overlay layer construction hoists `ovParams` and computes `overlayPreserveAlpha`, passing it as the new `NativeLayer` field. |
| `toolchain/verify/verify_shader_parity.py` | The `export forces opaque alpha for non-chroma video` check is renamed to `export forces opaque alpha for non-chroma non-cutout video` and updated to match the new gated pattern; a new `export declares uPreserveAlpha uniform` check is added. |

**What this fix does NOT do (out of scope, tracked as separate fixes):**

- Does NOT touch the main-track base layer (`isBaseLayer = true`) — the main-track `MODE_TRANSPARENT` case suffers from a separate double-premultiply issue (P10) that requires also flipping the base layer's blend mode to `PREMULTIPLIED`. Touching only the override would make P10 worse, so it is left for Fix #10.
- Does NOT change the compositor destination clear (P2) — `fboA` is still cleared to opaque black. For an overlay cutout on a transparent-mode background, this means the now-preserved matte alpha blends the overlay's RGB over opaque black; the main track (rendered first into `fboA`) is what shows through the matte's `a=0` regions, not transparency. That is the **correct** outcome for an overlay over a main track, and the only remaining loss is for the *encoder* (P3, separate fix).
- Does NOT decode the overlay's own `MODE_VIDEO` background (P4) — that requires extending `CompositionRenderGraph.present` to accept a `Map<clipId, ChromaBackgroundFrame>`, which is a larger change.
- Does NOT add a device test for `OverlayRemoveBgMainTrackVisible` (recommended in §6) — this environment cannot compile/run Android tests, so the test would be written but unverified.

**Verification (offline, this environment):**

| Verifier | Baseline | After Fix #1 |
|---|---|---|
| `verify_bg_remove_engine.py` | 586 checks, 0 failures | 586 checks, 0 failures |
| `verify_shader_parity.py` | 55 checks, 0 failures | 56 checks, 0 failures (the new `uPreserveAlpha` check is added; the old check is updated to the new pattern) |
| `verify_render_contract.py` | 52 checks, 0 failures | 52 checks, 0 failures |
| `verify_black_frame_recovery.py` | 60 checks, 0 failures | 60 checks, 0 failures |
| `verify_gl_sampler_contract.py` | 37 checks, 0 failures | 37 checks, 0 failures |
| `verify_texture_units.py` | 60 checks, 0 failures | 60 checks, 0 failures |
| `verify_chroma_key.py` | 52 920 combos | 52 920 combos |
| `verify_effect_shaders.py` | 1154 checks, 0 failures | 1154 checks, 0 failures |
| `verify_export_orientation.py` | 132 checks, 0 failures | 132 checks, 0 failures |
| `verify_retouch_export_parity.py` | 37 checks, 0 failures | 37 checks, 0 failures |
| `verify_look_model.py` | 50 checks, 0 failures | 50 checks, 0 failures |
| `verify_body_warp_segmentation.py` | OK | OK |
| `verify_compose_xml_resources.py` | 0 failures | 0 failures |
| `verify_aapt_attr_outlining.py` | 0 failures | 0 failures |
| `verify_workflow_shell.py` | 476 checks, **2 failures** | 476 checks, **2 failures** (pre-existing, unrelated — CI workflow shell files; identical before and after) |

**What is NOT proven by these verifiers:** the verifier is a static contract on the source; it does not compile the Kotlin or run a renderer. The on-device proof (the test matrix in §6, especially the new `OverlayRemoveBgMainTrackVisible` test) is still outstanding and must be run in Android Studio / CI before this fix is considered validated.

### Fix 2 (P2) — Clear the compositor FBO to transparent when any layer below the topmost is a transparent-mode cutout

`GpuCompositionRenderer.kt:1170-1176` clears `fboA` to opaque black unless the *chroma-key* feature is set to `"Transparent"`. The Remove-BG `MODE_TRANSPARENT` setting should also take the transparent-clear branch. Concretely:

- Either expose a "the compositor destination needs alpha" flag that is set when any visible layer is a `MODE_TRANSPARENT` cutout (main or overlay); **← Implemented (see §5.2).**
- Or always clear to `(0,0,0,0)` when the export's EGL config has `EGL_ALPHA_SIZE = 8` and the encoder is one that preserves alpha (see Fix 3).

For MP4/H.264 exports, this fix alone does nothing (the encoder strips alpha anyway), but it is required for Fix 3 to produce real transparency.

### Fix 2 — Implementation log (5.2)

**Approach:** Targeted (audit's first option). A new `private fun frameHasTransparentCutout(frame: ComposedFrame): Boolean` on `GpuCompositionRenderer` returns `true` when the main clip OR any overlay has a `SubjectCutoutRegistry` entry whose `mode == BgRemoveParams.MODE_TRANSPARENT`. The result is computed once per frame, captured in a `val hasTransparentCutout` before `composeOnce()` is defined, and the `composeOnce()` local function (which the native attempt + the Kotlin fallback retry both run through) ORs it onto the existing chroma-key transparent clear branch:

```kotlin
val hasTransparentCutout = frameHasTransparentCutout(frame)
fun composeOnce(): Pair<Int, String?> {
  fboA.setup(viewportWidth, viewportHeight)
  fboA.bind()
  GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
  if ((chromaKey.enabled && chromaKey.backgroundType == "Transparent") || hasTransparentCutout) {
    GLES20.glClearColor(0.0f, 0.0f, 0.0f, 0.0f)
  } else {
    GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
  }
  GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
  ...
}
```

The helper itself:

```kotlin
private fun frameHasTransparentCutout(frame: ComposedFrame): Boolean {
  if (SubjectCutoutRegistry.paramsFor(frame.activeClip?.id)?.mode == BgRemoveParams.MODE_TRANSPARENT) {
    return true
  }
  return frame.activeOverlays.any { overlay ->
    SubjectCutoutRegistry.paramsFor(overlay.clip.id)?.mode == BgRemoveParams.MODE_TRANSPARENT
  }
}
```

`SubjectCutoutRegistry.paramsFor(clipId)` returns `null` when Remove BG is disabled for the clip (the clip is not in the registry's params map, populated by `hydrateBgRemoval` from the timeline), so the null-check doubles as the `isBackgroundRemoved` check.

**Why this is the smallest correct change:** the existing chroma-key transparent clear (`GpuCompositionRenderer.kt:1184-1188`) was the only branch that produced a transparent destination. Remove BG MODE_TRANSPARENT was an entirely separate feature but needed the same destination property; OR'ing the new condition onto the existing branch keeps the chroma-key behaviour identical and adds the new branch only when Remove BG MODE_TRANSPARENT is in play. The flag is computed once and captured because `composeOnce()` can run twice (native attempt + Kotlin retry on native failure); re-querying the registry inside the local function would be cheap, but capturing the value once matches the existing `var usedNativeCompositor = false` pattern and makes the per-frame contract obvious.

**Files touched:**

| File | Change |
|---|---|
| `app/src/main/java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt` | New `private fun frameHasTransparentCutout(frame)` after `resolveOverlayClipCutout`; `val hasTransparentCutout = ...` computed once before `composeOnce()`; the clear decision at `composeOnce()` entry ORs the new condition onto the existing chroma-key transparent branch. |
| `toolchain/verify/verify_bg_remove_engine.py` | 4 new contract checks in `check_static` §1j: the helper exists, the helper reads `MODE_TRANSPARENT` from `SubjectCutoutRegistry`, the clear's transparent branch ORs the chroma-key case with `hasTransparentCutout`, and the `val` capture is present. |

**Behaviour changes (and what does NOT change):**

| Case | Before Fix #2 | After Fix #2 |
|---|---|---|
| No Remove BG, no chroma key | Clear to `(0,0,0,1)`. Visible: opaque black where the picture does not cover the viewport (letterbox, gaps). Encoder: opaque black. | Unchanged (the new branch only fires when MODE_TRANSPARENT cutout is present). |
| No Remove BG, chroma key Transparent | Clear to `(0,0,0,0)`. Visible: transparency in keyed-out regions. Encoder: black. | Unchanged. |
| Main clip has `MODE_COLOR` / `MODE_BLUR` / `MODE_IMAGE` / `MODE_VIDEO` Remove BG | Clear to `(0,0,0,1)`. The cut shader writes `alpha = 1.0` for these modes (`SubjectCutoutStage.kt:1621`), so the matte's `a=0` region composites as `out = (0,0,0)*0 + (0,0,0,1)*1 = (0,0,0,1)` — opaque black or the chosen bg colour, depending on mode. Encoder: as rendered. | Unchanged (the new branch only fires for `MODE_TRANSPARENT`). |
| Main clip has `MODE_TRANSPARENT` Remove BG | Clear to `(0,0,0,1)`. The cut shader writes `(src*a, a)` premultiplied (`uPremul = 1`); compositor blends with `NORMAL` (straight-alpha). For matte `a=0`: `out = (0,0,0)*0 + (0,0,0,1)*1 = (0,0,0,1)` — opaque black, even though the user asked for transparency. **Symptom #2.** | Clear to `(0,0,0,0)`. For matte `a=0`: `out = (0,0,0)*0 + (0,0,0,0)*1 = (0,0,0,0)` — transparent. Preview: the editor view shows through. Encoder (MP4/H.264): the encoder strips alpha, so the visible result is still black — but the alpha is now correct for any future alpha-preserving encoder (Fix #3). **P10 (matte-edge double-premultiply) is unchanged.** |
| Overlay has `MODE_TRANSPARENT` Remove BG | Clear to `(0,0,0,1)`. The cut shader writes `(src, a)` straight (Fix #1 lets the matte through). With Fix #1 alone, the overlay's `a=0` region blends over the main track (`out = (0,0,0)*0 + main*1 = main`) — the main shows through correctly. So Fix #1 already produces the right visible result for the overlay-over-main case; Fix #2 here is only relevant when the overlay's `a=0` region falls outside the main's quad (PIP overflow, rotated overlay). | Clear to `(0,0,0,0)`. Same overlay-over-main behaviour inside the main's quad; outside, the destination is transparent instead of opaque black. Encoder (MP4): black outside, same as before. |

**What this fix does NOT do (out of scope, tracked as separate fixes):**

- Does NOT change the final blit's clear (line `GpuCompositionRenderer.kt:1257`, `glClearColor(0,0,0,1)`). The blit runs with `glDisable(GL_BLEND)` and replaces framebuffer 0 with the source texture, so the destination clear there is dead code for the visible region (covered by the full-screen blit quad); the source texture's alpha is what ends up in framebuffer 0. Touching that line would change nothing observable.
- Does NOT touch P10 (the main-track `MODE_TRANSPARENT` premultiply mismatch). Fix #2 only changes the destination's alpha; the matte edges remain double-premultiplied (`out = (src*a)*a + dst*(1-a) = src*a² + dst*(1-a)`). Fixing P10 requires also flipping the base layer's blend mode to `PREMULTIPLIED` so the compositor does not multiply by `a` twice.
- Does NOT change the encoder (P3). For MP4/H.264 exports the visible result is still black where alpha=0; the alpha is correct in the FBO but discarded by the YUV 4:2:0 encoder.
- Does NOT decode the overlay's own `MODE_VIDEO` background (P4).
- Does NOT add the recommended `OverlayRemoveBgMainTrackVisible` device test (still outstanding).

**Verification (offline, this environment):**

| Verifier | Baseline | After Fix #2 |
|---|---|---|
| `verify_bg_remove_engine.py` | 586 checks, 0 failures (after Fix #1) | 590 checks, 0 failures (4 new Fix #2 contract checks) |
| `verify_shader_parity.py` | 56 checks, 0 failures | 56 checks, 0 failures |
| `verify_render_contract.py` | 52 checks, 0 failures | 52 checks, 0 failures |
| `verify_black_frame_recovery.py` | 60 checks, 0 failures | 60 checks, 0 failures |
| `verify_gl_sampler_contract.py` | 37 checks, 0 failures | 37 checks, 0 failures |
| `verify_texture_units.py` | 60 checks, 0 failures | 60 checks, 0 failures |
| `verify_chroma_key.py` | 52 920 combos | 52 920 combos |
| `verify_effect_shaders.py` | 1154 checks, 0 failures | 1154 checks, 0 failures |
| `verify_export_orientation.py` | 132 checks, 0 failures | 132 checks, 0 failures |
| `verify_retouch_export_parity.py` | 37 checks, 0 failures | 37 checks, 0 failures |
| `verify_look_model.py` | 50 checks, 0 failures | 50 checks, 0 failures |
| `verify_body_warp_segmentation.py` | OK | OK |
| `verify_compose_xml_resources.py` | 0 failures | 0 failures |
| `verify_aapt_attr_outlining.py` | 0 failures | 0 failures |
| `verify_workflow_shell.py` | 476 checks, **2 failures** (pre-existing) | 476 checks, **2 failures** (pre-existing, unrelated) |

**What is NOT proven by these verifiers:** the verifier is a static contract on the source; it does not compile the Kotlin or run a renderer. The on-device proof (the test matrix in §6, especially `OverlayRemoveBgMainTrackVisible` and the `layersBelowShowThrough` case in `ClipCutoutPersistenceDeviceTest`) is still outstanding and must be run in Android Studio / CI before this fix is considered validated. In particular:

1. The fix assumes that `SubjectCutoutRegistry.paramsFor(clipId)` returns non-null only when Remove BG is enabled for that clip. If the registry's params map is ever populated for a clip whose `isBackgroundRemoved` is `false`, the clear would be transparent when it should not be. The registry's `update()` method (`SubjectCutout.kt:249-256`) is fed from `StudioViewModel.hydrateBgRemoval`, which filters on `clip.isBackgroundRemoved` (`StudioViewModel.kt:4762-4763`), so the invariant holds today — but a future change to the registry's population path could break this without the verifier catching it. A device test that toggles Remove BG off and asserts the compositor destination clear is opaque would catch a regression of this assumption.
2. The fix does NOT verify the on-screen preview actually shows transparency. The Python port of the shader proves the math; the device test must confirm the TextureView composites the alpha against the editor background correctly.

### Fix 3 (P3) — Offer an alpha-preserving export path

The MP4/H.264 path is structurally unable to carry alpha. Three options:

- **VP9 in WebM** with `MediaFormat.MIMETYPE_VIDEO_VP9` + `MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM`. VP9-in-WebM with alpha is the only widely-supported Android path. Gate on the device actually listing a VP9 encoder (`MediaCodecList(REGULAR_CODECS)`) and `colorFormats` including `COLOR_FormatSurface` + alpha-capable variant. **← Implemented (see §5.3).**
- **Pre-composite against a chosen replacement** (solid colour, image, video, blur) before the encoder. This is exactly what `MODE_COLOR` / `MODE_IMAGE` / `MODE_VIDEO` / `MODE_BLUR` already do. For `MODE_TRANSPARENT` on the main track, the panel already warns the user to pick a replacement; the engine could additionally make `MODE_TRANSPARENT`-on-main-track a project-level error rather than a silent black export.
- **Side-channel alpha**: write the alpha plane into a separate alpha-only WebM / alpha-PNG sequence and let the user composite downstream. Heavier; mostly for pro users.

The "preview vs export mismatch" cannot be fixed at the renderer layer at all — it is fundamental to "SurfaceTexture honors alpha, H.264 encoder doesn't". The minimum acceptable UX is to surface this in the export dialog.

### Fix 3 — Implementation log (5.3)

**Approach:** Option 1 (VP9 in WebM). Adds a `CodecProfile.VP9_WEBM` variant bound to `MediaFormat.MIMETYPE_VIDEO_VP9`, plumbs the VP9 mime through the encoder planner with an AVC-then-HEVC fallback ladder, switches the muxer to `MUXER_OUTPUT_WEBM` when the chosen plan's mime is VP9, switches the audio encoder to Opus (AAC is rejected by `MediaMuxer.addTrack` on a WebM muxer), and surfaces a "VP9 surface encoder not found" warning via `ProfessionalCodecCapabilities` so the export dialog can warn the user before they pick a codec their device cannot fulfil.

**Per-attempt vs per-user-pick:** the muxer/audio switch is keyed on the *chosen plan's* mime, not on the user's codec-pick enum. The export pipeline runs an attempt ladder (`AsyncFramePipelineEngine.buildAttempts`): the first attempt uses the user's pick, the second/third attempts fall back to AVC/HEVC if the first encoder fails to configure or produces a black output. Keying the muxer on the user's pick would mean attempt 2 (AVC) would write into a WebM container with an AVC bitstream, which `MediaMuxer.addTrack` would reject. Keying on the plan's mime means attempt 1 with VP9 gets a WebM muxer + Opus audio, and any fallback attempt with AVC/HEVC gets an MP4 muxer + AAC audio. Each attempt creates its own muxer file, so the fallback overwrites the WebM with the MP4 (the user's saved file is whatever the *successful* attempt produced).

**Files touched:**

| File | Change |
|---|---|
| `app/src/main/java/com/example/engine/export/VideoExporter.kt` | New `VP9_WEBM` variant on `CodecProfile`, bound to `MediaFormat.MIMETYPE_VIDEO_VP9`; the bitrate estimator's `codecMultiplier` now has a `VP9_WEBM -> 0.70f` branch (VP9 is ~30% more efficient than AVC at the same visual quality). |
| `app/src/main/java/com/example/engine/export/ExportEncoderPlanner.kt` | The `when (config.codecProfile)` mime ladder has a `VP9_WEBM -> listOf(VP9, AVC, HEVC)` branch (silent fallback when the device has no VP9 surface encoder; the alpha is lost but the export still works). The `bitrateFor` `codecMultiplier` switches from a check on the user's pick to a check on the chosen plan's mime (so `AUTO`+HEVC for 4K also gets the 0.75 multiplier; previously only `H265_HEVC` did), with a new `VP9 -> 0.70` branch. |
| `app/src/main/java/com/example/engine/export/AsyncFramePipelineEngine.kt` | `val isWebM = plan.mime.equals(VP9, ignoreCase = true)` computed once at the top of `runAttempt`. `val audioMime = if (isWebM) Opus else AAC`. The audio encoder setup builds the `MediaFormat` with the chosen mime and gates `KEY_AAC_PROFILE` on `audioMime == AAC` (Opus would either silently drop or reject the AAC-specific key, depending on the vendor). The audio encoder error message reflects the actual codec ("Opus" vs "AAC") and adds a "VP9/WebM exports require an Opus encoder; pick H.264 or H.265 (MP4) if your device lacks Opus." hint when WebM. The muxer format is picked per-plan: `val muxerFormat = if (isWebM) MUXER_OUTPUT_WEBM else MUXER_OUTPUT_MPEG_4`. The muxer creation's `label` reflects "WebM" vs "MP4" for log clarity. |
| `app/src/main/java/com/example/engine/export/ProfessionalExportEngine.kt` | `ProfessionalCodecCapabilities.inspect` now probes VP9 surface-encoder presence (`vp9 = true` only when a VP9 encoder lists `COLOR_FormatSurface`); the `effectiveMime` `when` block has a `VP9_WEBM -> VP9` branch (otherwise the report would say "no compatible encoder"); the `requested` flag is `... || (codecProfile == VP9_WEBM && vp9) || ...` so a VP9-capable device reports success; the `reason` field surfaces `"VP9 surface encoder not found on this device; the export will fall back to H.264/MP4 (alpha is lost). Pick H.264 or H.265 to silence this warning."` when the user picks VP9 but the device has no VP9 encoder. |
| `app/src/main/java/com/example/ui/screens/ExportScreen.kt` | The codec label `when (codec)` has a `CodecProfile.VP9_WEBM -> "VP9"` branch (otherwise the `when` is non-exhaustive and Kotlin refuses to compile). |
| `toolchain/verify/verify_bg_remove_engine.py` | 12 new contract checks in `check_static` §1k: the codec enum declares VP9_WEBM bound to `MIMETYPE_VIDEO_VP9`; the planner's `VP9_WEBM -> listOf(VP9, AVC, HEVC)` fallback ladder is present; the engine references both `MUXER_OUTPUT_WEBM` and `MUXER_OUTPUT_MPEG_4`; `val isWebM = plan.mime.equals(...)` is computed per-attempt; the muxer format is picked per-plan based on `isWebM`; the engine references both Opus and AAC mimes; the audio mime is Opus for WebM and AAC for MP4; `KEY_AAC_PROFILE` is gated on `audioMime == AAC`; the capability report probes VP9 and surfaces the "VP9 surface encoder not found" warning; the export screen labels the VP9 option. |

**Behaviour matrix:**

| User pick | Device has VP9? | Plan mime | Muxer | Audio | Visible alpha |
|---|---|---|---|---|---|
| `AUTO` | (irrelevant) | AVC or HEVC | MP4 | AAC | Lost (encoder strips alpha; P3 not applied) |
| `H264_AVC` | (irrelevant) | AVC | MP4 | AAC | Lost |
| `H265_HEVC` | (irrelevant) | HEVC | MP4 | AAC | Lost |
| `VP9_WEBM` | Yes | VP9 | **WebM** | **Opus** | **Preserved** (VP9 with alpha in WebM) |
| `VP9_WEBM` | No | AVC (fallback) | MP4 | AAC | Lost (silent downgrade; the capability report warns the user before they pick) |

The behaviour for `AUTO` / `H264_AVC` / `H265_HEVC` is unchanged from before this fix. Only the `VP9_WEBM` pick can produce a different file (WebM+Opus instead of MP4+AAC), and only on devices with a VP9 surface encoder.

**What this fix does NOT do (out of scope, tracked as separate fixes):**

- Does NOT switch the output file extension based on the codec. The `outputFile` is constructed from `outputFilePath` (a String the caller picks); the file may have a `.mp4` extension while actually containing WebM bytes (or vice versa). Most players sniff the container from the bytes and ignore the extension, but a strict UX would rename the file based on the chosen codec. Out of scope; tracked as a UI follow-up.
- Does NOT make `MODE_TRANSPARENT`-on-main-track a project-level error (audit option 2). The panel still warns the user via `AiMattingToolPanel.kt:417-422`, but the engine does not block the export. A user who picks `MODE_TRANSPARENT` for the main track with H.264/MP4 still gets a black-background export; with VP9/WebM they get a transparent-background export.
- Does NOT implement audit option 3 (side-channel alpha / alpha-PNG sequence). That's heavier and mostly for pro users; VP9/WebM is the universal path.
- Does NOT verify the VP9 encoder actually preserves alpha. The audit doc warns that "alpha-preserving VP9 is rare" — the encoder may produce a WebM file with alpha=1 everywhere even when the EGL config has `EGL_ALPHA_SIZE = 8`. The fix relies on the encoder honouring the alpha channel; on-device verification (the recommended `ExportAlphaPreservedVp9WebM` test) is still outstanding.
- Does NOT touch the audio mix thread. The existing PCM mix runs at 48000 Hz / 2 channels, which matches Opus's preferred config; the encoder's internal resampling (if any) handles minor mismatches. The mix thread is started independently of the audio encoder's mime.
- Does NOT add the recommended `ExportAlphaPreservedVp9WebM` device test (still outstanding - this environment has no JDK/Android SDK/GPU).

**Verification (offline, this environment):**

| Verifier | Baseline | After Fix #3 |
|---|---|---|
| `verify_bg_remove_engine.py` | 590 checks, 0 failures (after Fix #2) | 602 checks, 0 failures (12 new Fix #3 contract checks) |
| `verify_shader_parity.py` | 56 checks, 0 failures | 56 checks, 0 failures |
| `verify_render_contract.py` | 52 checks, 0 failures | 52 checks, 0 failures |
| `verify_black_frame_recovery.py` | 60 checks, 0 failures | 60 checks, 0 failures |
| `verify_gl_sampler_contract.py` | 37 checks, 0 failures | 37 checks, 0 failures |
| `verify_texture_units.py` | 60 checks, 0 failures | 60 checks, 0 failures |
| `verify_chroma_key.py` | 52 920 combos | 52 920 combos |
| `verify_effect_shaders.py` | 1154 checks, 0 failures | 1154 checks, 0 failures |
| `verify_export_orientation.py` | 132 checks, 0 failures | 132 checks, 0 failures |
| `verify_retouch_export_parity.py` | 37 checks, 0 failures | 37 checks, 0 failures |
| `verify_look_model.py` | 50 checks, 0 failures | 50 checks, 0 failures |
| `verify_body_warp_segmentation.py` | OK | OK |
| `verify_compose_xml_resources.py` | 0 failures | 0 failures |
| `verify_aapt_attr_outlining.py` | 0 failures | 0 failures |
| `verify_workflow_shell.py` | 476 checks, **2 failures** (pre-existing) | 476 checks, **2 failures** (pre-existing, unrelated) |

**What is NOT proven by these verifiers:** the verifier is a static contract on the source; it does not compile the Kotlin or run a renderer/encoder. In particular:

1. The fix does NOT verify the VP9 encoder actually preserves alpha. Some Android VP9 encoders may strip alpha even when the input EGL surface has `EGL_ALPHA_SIZE = 8`. The audit doc explicitly notes this. The on-device proof (the recommended `ExportAlphaPreservedVp9WebM` test in §6) is the only way to confirm; the verifier only checks the wiring is correct.
2. The fix does NOT verify Opus encoding works on the user's device. Opus has been part of AOSP since Android 5.0, so this should be a no-op on currently-supported devices, but a stripped build could omit it. The existing error path surfaces a clear "Opus audio encoder could not be started" message in that case.
3. The fix does NOT verify the WebM muxer accepts VP9 + Opus on the user's device. Android's MediaMuxer has officially supported this combo since API 21; if a vendor build is broken, the existing muxer-failure error path will surface it.
4. The fix does NOT verify the audio mix thread's 16-bit PCM output is compatible with Opus's input expectations. The existing setup uses 16-bit PCM at 48000 Hz / 2 channels, which matches what both AAC and Opus expect; the AAC path has been working for years, and Opus accepts the same input format, so this should be a no-op.
5. The fix does NOT change the output file extension. The user's `outputFilePath` is used as-is; the muxer bytes match the container format, but the file extension is whatever the caller chose. A user picking VP9/WebM but saving as `output.mp4` gets a WebM file with an `.mp4` extension — most players sniff the container from the bytes, but strict UX would rename. Out of scope; tracked as a UI follow-up.

### Fix 4 (P4) — Decode each overlay's own `MODE_VIDEO` background

Extend `PreviewCompositor.renderFrame` and `AsyncFramePipelineEngine`'s pre-render loop to iterate `evaluated.activeOverlays` (or `frame.activeOverlays`) and decode each overlay's own `BgRemoveResolver.backgroundClip` video. Either pass a `Map<clipId, ChromaBackgroundFrame>` through `CompositionRenderGraph.present`, or change `present` to accept a list. The single `BACKGROUND_CLIP_ID = "cutout_background"` constant in `BgRemoveResolver` needs to become per-clip.

### Fix 5 (P5) — Per-clip epoch instead of global

`SubjectCutoutRegistry.epoch` and `ClipCutoutStore.epoch` should be per-clip generation counters, bumped only when *that* clip's cutout state changes. This kills the "undo on A invalidates B's mask" problem (§3.6.2) and the "toggling one clip drops another's pending worker result" problem. It also fixes the latent race in `ClipCutoutStore.publish` (non-atomic `records = records + (clipId to record)` on a `@Volatile var`), because per-clip generation counters can be `AtomicInteger` instead of a shared `Int`.

### Fix 6 (P6) — Wire `gpuRenderer.onContextLost()` into the lifecycle

Either call it from the `SurfaceTexture`'s `onSurfaceTextureAvailable` / destroyed path, or from a GL error recovery site. Otherwise the SubjectCutoutStage's slot handles leak on EGL context loss. The `releaseSlot(deleteGl = false)` path in `onContextLost()` is already correct (no `glDelete*` because the context is dead); it just never runs.

### Fix 7 (P7) — Wire `ClipCutoutStore.prune` / `clearFiles` / `forgetClip` into production

Call sites belong in:
- `hydrateBgRemoval` after `ClipCutoutStore.update` (prune against the live clip ids);
- `setClipBgRemoval(clipId, false, …)` when the toggle goes off (forget this clip);
- the `deleteClips` path (forget deleted clips);
- `StudioViewModel.onCleared` (clear all).

Without this, matte files accumulate forever in `filesDir/clip_cutouts/`.

### Fix 8 (P8) — Define what "reset" should do

Decide whether toggling the switch off should also clear brush strokes, clear `cutoutClip`, and free the matte file. If yes, change `setClipBgRemoval(clipId, false, …)` to also clear `clip.cutoutClip` and call `ClipCutoutRunner.forget(clipId)`; if no, document it and rename the panel button. The "Clear" brush button's side effect of re-enabling Remove BG should also be reviewed.

### Fix 9 (P9) — Stop collapsing 6 blend modes onto MULTIPLY

Either implement the 6 Photoshop blend modes properly (per-mode `glBlendFuncSeparate` equations, e.g. Overlay is `mix(MULTIPLY, SCREEN, 0.5)`), or remove them from the UI. Collapsing them to `MULTIPLY` makes an overlay with `MODE_TRANSPARENT` Remove BG and one of those modes darken the main toward black, which is the user-visible symptom #1 for that case.

### Fix 10 (P10) — Force `PREMULTIPLIED` blend for the base layer when `MODE_TRANSPARENT`

`GpuCompositionRenderer.kt:873` picks the blend mode from `frame.activeClip?.blendMode`, defaulting to `NORMAL` (straight alpha). The cut shader already premultiplies the base layer (`SubjectCutoutStage.kt:1112, 1610-1615`). Either force `NativeBlendMode.PREMULTIPLIED` for the base layer when `MODE_TRANSPARENT` is selected, or stop premultiplying the base layer in the shader and let the compositor do it. Today the matte edges are double-premultiplied.

### Fix 11 — Bring `ensureMask`'s GL save/restore up to parity with `apply()`

`SubjectCutoutStage.kt:774-822` only saves units 0 and 1. Bring it to 4 units (and `glClearColor`, `glBlendFunc`, `GL_UNPACK_ALIGNMENT`) to eliminate the latent state-leak risk for body-mask effects.

---

## 6. Verification matrix (what to run after the fixes)

| Test | What it proves |
|---|---|
| `toolchain/verify/verify_bg_remove_engine.py` | Static + CPU-reference contract (already 580+ checks, but does NOT cover the `program2D` `color.a = 1.0` override — Fix 1 should add a check). |
| `toolchain/verify/verify_black_frame_recovery.py` | All-black-output guard. Does NOT cover the "some regions of every frame are black because the encoder strips alpha" failure (Fix 3 should add a probe). |
| `toolchain/verify/verify_export_orientation.py` | Orientation only; no alpha checks. |
| `BodyEffectsPipelineInstrumentedTest` (device) | Two tests: colour composite (corners red, subject untouched) and transparent/premultiplied background. **These are the on-device proof for Fix 1 and Fix 2.** |
| `ClipCutoutPersistenceDeviceTest` (device) | 9 tests A–I (full-duration, extend, scrub, playback, layers-below-show-through, save/reopen, exported-matches-preview, one-undoable-step, untouched-image). **Test E (`layersBelowShowThrough`) is the on-device proof for Fix 1 + Fix 4.** |
| New device test: `OverlayRemoveBgMainTrackVisible` | Apply Remove BG MODE_TRANSPARENT to an overlay, decode the main track's pixels at the overlay's center before and after, assert the main track is still visible (Fix 1 regression guard). |
| New device test: `OverlayModeVideoBackgroundDecodesOwn` | Apply Remove BG MODE_VIDEO to an overlay with a chosen background video, export, decode the overlay's region, assert it shows the chosen background video frame (Fix 4 regression guard). |
| New device test: `ExportAlphaPreservedVp9WebM` | Export the same project to MP4/H.264 and WebM/VP9, decode both, assert the WebM file preserves transparency where the cutout removed the background (Fix 3 regression guard). |
| New JVM test: `PerClipEpochIsolation` | Toggle/undo on clip A does not bump clip B's epoch (Fix 5 regression guard). |

---

## 7. What this audit did NOT do

- **No code was modified.** The recommended fixes in §5 are analysis only.
- **No tests were executed.** This sandbox has no JDK, no Android SDK, no GPU. The audit is a static read of every load-bearing site, cross-checked against the existing audit docs and the verifier. Statements that read as "verified" mean "verified by reading the code", never "observed on a device or by running a test".
- **No device matrix.** The on-device test matrix in `docs/CLIP_LEVEL_PERSISTENT_BACKGROUND_REMOVAL.md` §4.3 was not run; it remains the outstanding validation for the clip-level path.
- **No encoder device probe.** Whether a specific device's HW encoder exposes a VP9-with-alpha or HEVC-alpha profile is a runtime question; this audit only checked that the code never *requests* such a profile.

---

## 8. Honest summary

The Remove BG feature was the subject of a substantial engine rewrite (`BACKGROUND_REMOVAL_ENGINE_ROOT_CAUSE_AND_FIX.md`, 419 lines) and a still-image persistence rewrite (`CLIP_LEVEL_PERSISTENT_BACKGROUND_REMOVAL.md`, 289 lines). The cutout stage itself is mathematically correct and well-tested by the offline verifier.

The user-visible symptoms are caused by **unfinished work downstream of the cutout stage**:

1. The layer shader that samples the cutout texture was patched to defend against `SurfaceTexture`'s `a=0` frames by forcing `color.a = 1.0`. That patch destroys the cutout's matte alpha for overlays (P1).
2. The compositor's destination is cleared to opaque black, not transparent, for the Remove-BG `MODE_TRANSPARENT` case (P2).
3. The export encoder is H.264/HEVC in MP4, which structurally discards alpha (P3 — acknowledged in `docs/PHASE1_EXPORT_AUDIT.md:96`).
4. The overlay's `MODE_VIDEO` background is never decoded because the system can only describe one cutout video background per frame (P4).

And by **lifecycle bugs**:

5. A global epoch invalidates other clips' masks when one clip is toggled/undone (P5).
6. `onContextLost()` is never called from production, leaking GL handles (P6).
7. Matte files on disk are never pruned (P7).
8. "Reset" semantics are underspecified — toggle-off does not clear brush, does not free the matte file (P8).

Plus **two edge-case blend bugs** (P9, P10) that produce black in specific blend-mode/premultiply combinations.

The recommended fixes in §5 are listed in impact order; the smallest correct change for the headline symptom (overlay cutout not visible / main track replaced) is Fix 1, but Fix 1 alone is not enough for a clean export — Fix 2 + Fix 3 are required for "exported video has transparency". Fix 4 is required for the `MODE_VIDEO` overlay case. Fixes 5–8 are required for a stable multi-clip editing experience.
