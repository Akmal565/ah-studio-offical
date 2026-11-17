# Background Removal Engine — Root Cause, Repair & Validation

**Scope:** the *Remove Background* tool of AH VIDEO STUDIO (AI Matting panel).
**Branch:** `arena/0bc74ae3-mycode2` (based on `main` @ `b51f0c1`).
**Status:** implementation complete in source. Static + CPU-reference verification executed and green.
**Android compilation, unit tests and device tests were NOT executed in this environment — see §9.**

---

## 1. What the feature is now

`out = mix(background(uv), foreground, matte)` — one GPU pass, run by the **preview and the export
through the same call** (`CompositionRenderGraph.present` → `GpuCompositionRenderer.render` →
`SubjectCutoutStage.apply`):

* **matte** — the on-device segmenter's confidence, refined on the GPU into a continuous 0..1 alpha
  (cut point, feather, expand/contract, hair/detail recovery, edge decontamination, temporal
  smoothing) plus the user's painted **restore / erase** corrections;
* **foreground** — the clip's own pixels, never copied, never overwritten;
* **background** — transparent, the blurred original, a solid colour, a gradient, an imported image
  or an imported video, placed with fit / zoom / position / rotation / opacity.

The settings live on the clip (`VideoClip.isBackgroundRemoved` + `VideoClip.bgRemove`), so they save,
reopen, undo, redo, split, trim and export with the timeline.

---

## 2. Pipeline (user action → encoded pixel)

```
AiMattingToolPanel (any slider / chip / picker)
  └─ StudioViewModel.setBackgroundRemoval(clipId, enabled, params)
       ├─ TimelineEngine.setClipBgRemoval  → VideoClip.bgRemove (codec v2), coalesced undo step
       ├─ hydrateBgRemoval(timeline)        → SubjectCutoutRegistry.update(map)   [epoch]
       ├─ engineController.invalidateClip   → caches dropped for that clip
       └─ playbackEngine.repaintPausedPreview()  → a paused frame repaints immediately
  ↓ one frame
CompositionRenderGraph.present(frame, chromaBackgroundFrame, cutoutBackgroundFrame)
  └─ GpuCompositionRenderer.render()
       ├─ prepareChromaBackground()                       (unchanged, other feature)
       ├─ main clip: grade → FX → beauty → body → retouch
       ├─ resolveCutoutBackground(params, cutoutBackgroundFrame)   ← NEW: image texture / video FBO
       ├─ SubjectCutoutStage.apply(main clip, …, bgTextureId, bgW, bgH)
       │     ├─ maintainMask(): pick up finished worker mask, or cached bucket, or request one
       │     │     preview: async, ~15/s, keeps the last mask (≤400 ms old)
       │     │     export : blocking, one segmentation per FRAME, no temporal blend
       │     ├─ readBack(): the pre-grade clip texture at ≤384 px → SubjectMaskWorker.analyse()
       │     └─ cut(): CUT_FS → out FBO  (premultiplied for the base layer, straight for overlays)
       ├─ overlays (each: same stage if the clip has a cutout)
       ├─ text / stickers / AR
       └─ present (flip for the encoder on export)
```

**Mask identity** — `MaskAnalysisCadence.bucketFor(frameKeyUs, 8 ms)`. The bucket is *finer than a
frame* at any rate up to 125 fps, so two frames can never share a mask. Preview and export use the
same function; they differ only in the freshness policy (preview may show a mask up to 400 ms old
while a new one is computed; the export demands the exact bucket).

**Mask cache** — per clip, per bucket, LRU of 64 masks holding the *final* (smoothed) bytes. A slider
drag on a paused frame re-renders the same bucket → cache hit → no new segmentation. Scrubbing back
over ~0.5 s of timeline hits the cache as well.

---

## 3. Root causes of the reported symptoms

| Reported symptom | Actual cause in the code | Fix |
| --- | --- | --- |
| “Works only at import / appears at one timeline point / disappears in playback” | The stage latched **`MAX_FAILURES = 3`** → `CutoutStatus.UNAVAILABLE` for the rest of the session. The three failures happened routinely at start-up (the ML Kit probe was still loading when the first export buckets asked for masks). | Failure counter is per epoch and self-healing; `UNAVAILABLE` only short-circuits when the worker itself reports no model; `ensureMask` waits (bounded) for the probe on the blocking path; the panel shows the real reason and a working **Retry**. |
| “Returns on scrub” | Masks were not cached at all: every seek restarted from “no mask”, and the pass-through fallback drew the **original** frame until the next analysis landed. | Bucket-keyed LRU + preview holds the last mask **within a time window** (`HOLD_US = 400 ms`), so playback is continuous, while a real seek (>0.4 s) is correctly treated as “no mask for this position yet” instead of compositing a silhouette from another frame. |
| “Masks not reused” | No cache; the preview re-ran the model on every throttled tick, the export on every bucket. | Per-clip mask cache (mask bytes only, ~83 KB at 384 px) + `uploadCachedMask()` replay, which reproduces exactly what was shown (never a re-filtered variant). |
| “Wrong front/back order / original media shown / white-black background” | The old pass had **3 modes only** (transparent / colour / blur) and no notion of a background *media*. `MODE_TRANSPARENT` on the main track writes alpha over nothing → black, and `bgOpacity`-style fallbacks showed the original pixels. | Real background compositing inside the same pass: `background(uv)` for 6 modes; transparent writes premultiplied alpha on the base layer (so the track below shows through) and straight alpha on overlays; the panel spells out the main-track consequence. |
| “Not connected to the real compositor” | The panel only wrote strength/softness/colour; there was no media path, and the stage was **skipped entirely** when a chroma key replaced the background. | `BgRemoveResolver` + `bgUri` reach the compositor for real; the chroma-key skip is kept on purpose (two competing background systems on one clip) and documented. |
| “Preview ≠ export” | The export decimated masks to a **200 ms window** *and* blended each new mask with the previous window's (lags the subject), while the preview used per-frame buckets. | Both paths now use the per-frame bucket; the export analyses one mask per frame and **does not** temporally blend (`uploadMask(..., blocking = true)`), so the exported matte is that frame's model output. Preview keeps smoothing only where it cannot lag a single frame. |
| “Mask texture destroyed / resources freed early” | `pruneSlots(epoch)` released a clip's mask texture and FBOs when the clip was missing from the registry snapshot, which happens transiently during trim/split/undo. | Slots are pruned only when the clip has neither a cutout **nor** a recent external mask consumer (`EXTERNAL_MASK_HOLD_NS`); epoch changes invalidate the *mask*, never leave a dangling texture; `release()`/`onContextLost()` handle the two states separately. |
| “Empty masks” | The analysis read back the **composited** texture (overlays/text/dressing included) and could mis-match the model's native mask grid (e.g. bundled 256×256) against the input size. | Analysis runs on the **pre-grade clip texture** (uv-aligned with the source), and `SubjectMaskWorker` decodes the native confidence grid and resamples it to the input grid (`MaskDecoding.resampleNearest`) — real model output, interpolated, never invented. |
| “Stale textures / bleeding between clips” | Masks were uploaded without resetting `GL_UNPACK_ALIGNMENT`, and the pass left its own textures bound on units 0/1. | The pass saves and restores FBO, viewport, program, **all three texture units**, VAO, array buffer, blend/depth/scissor; `glPixelStorei(GL_UNPACK_ALIGNMENT, 1)` before every `glTexImage2D`. |
| “Project reopen loses settings” | The stored look was a 4-field legacy string (`strength,softness,mode,color`); everything else did not exist. | Codec **v2** (17 fields, URL-encoded URI, exact float round-trip) with **legacy decode** so old projects still load. |

---

## 4. What was implemented

### 4.1 Model / segmentation (no new runtime dependency)

The engine stays on the offline ML Kit pair already shipped by the app, and does **not** claim more
than those models support:

| Model | Asset | Role |
| --- | --- | --- |
| `com.google.mlkit:segmentation-selfie` (bundled in the APK) | `segmentation_selfie.tflite`, 256×256 input, raw-size confidence mask | primary, availability-independent fallback |
| Play-services `com.google.android.gms:play-services-mlkit-subject-segmentation` | model downloaded by Play Services at install time | preferred when present (better hair/edges) |

Both return a **person/subject confidence mask** (one dominant subject). That is exactly what the
feature advertises: *people*, not arbitrary objects, and not multiple independently tracked subjects.
No cloud call, no runtime download beyond Play Services' own install-time model, no fake masks.

Capability & memory handling kept from the verified worker: one-shot probe with a real verdict,
`awaitProbeVerified` (bounded) on the deterministic path, `enableRawSizeMask`, exceptions mapped to a
human-readable `statusDetail` shown by the panel.

### 4.2 Matte (`CUT_FS`)

| Control | Uniform | Maths |
| --- | --- | --- |
| Cut point | `uThreshold` | centre of the smoothstep ramp, `0.25 + 0.5·strength` |
| Feather | `uFeather` | half-width `0.03 + 0.27·softness` (anti-aliasing) |
| Expand / contract | `uExpand` | 8-tap max/min ring at `maskTexel·(1 + 5·|expand|)`, mixed by the slider |
| Hair detail | `uHair` | `mix(m, sqrt(m), 0.75·hair)` — lifts the uncertain band, keeps 0 and 1 fixed |
| Decontaminate | `uDecon` | 8-tap background estimate outside the matte, un-mix `(src − est·(1−a))/max(a,0.15)` weighted by edge-ness |
| Temporal | — | `MaskTemporalFilter` (steady 0.5 / motion 0.9), bounded to a **120 ms** time gap, preview only |

All of it produces a continuous 0..1 alpha; nothing thresholds to a bitmap, nothing touches the
source media (the mask is a separate `GL_LUMINANCE` texture owned by the stage).

### 4.3 Background

| Mode | Render |
| --- | --- |
| Transparent | premultiplied alpha on the base layer, straight alpha on overlays |
| Blur | subject-weighted 12-tap blur of the **original** pixels; the subject is excluded from its own background |
| Colour | `uBgColor` |
| Gradient | `mix(uBgColor, uBgColor2, clamp(uv.y·0.85 + uv.x·0.15, 0, 1))` — reaches both colours in the corners |
| Image | uploaded once per URI through the compositor's existing texture cache (shared with the chroma key), sampled with fit/zoom/offset/rotation |
| Video | decoded exactly like the chroma background (synthetic stand-in clip `cutout_background`, looped at its own duration, own FBO) and sampled the same way |

`fitScales` / `backgroundTransform` implement cover / contain / stretch + zoom, offsets and rotation;
the sampler convention (`p = (uv − 0.5 − offset)/scale + 0.5`, rotation last) is derived and pinned in
the verifier, and a contain-fit letterbox falls back to the original pixels instead of a black bar.

### 4.3b Painted corrections (restore / erase brush)

The model is not perfect: hair wisps, a chair leg, a hand in front of the body. The brush lets the
user correct the matte directly, and the correction is part of the document, not of the UI.

* **Capture** — `CutoutBrushOverlay` is mounted over the real preview frame while a brush mode is
  armed, and captures strokes in full-frame normalised coordinates (origin top-left, exactly like the
  retouch panel's brush). While disarmed there is no overlay, so the preview keeps its normal
  gestures.
* **Storage** — `CutoutBrushStroke(points, radius, erase)` vectors inside `BgRemoveParams.brush`,
  serialised by `CutoutBrushCodec` into the clip's own `bgRemove` string, so strokes save, reopen,
  undo, redo, split and export with the clip. No bitmap ever enters the project file.
* **Rasterisation** — `SubjectCutoutStage.ensureBrushTexture()` draws the strokes with `BRUSH_FS` into
  a texture the size of the matte, additively, in 32-point chunks (a chunked polyline is exactly the
  same capsule distance as the whole line - proven numerically below). The texture is rebuilt only
  when the strokes, the hardness/opacity or the target size change, so painting costs one
  rasterisation per pointer event and playback costs nothing.
* **Application** — `CUT_FS` samples it on texture unit 3: red forces subject
  (`a = mix(a, 1.0, b.r)`), green forces background (`a = mix(a, 0.0, b.g)`). Erase is applied last,
  so it wins where the two overlap - deterministic instead of order-dependent.
* **Controls** — Restore / Erase / Off, brush size (radius, persisted per stroke), brush hardness
  and brush strength (how strongly a stroke overrides the model), plus Undo and Clear with a live
  stroke count.
* **Hardness direction (fixed in this pass)** — the slider was wired as *softness*: `BRUSH_FS` used
  `inner = r · mix(1.0, 0.15, uSoft)`, so 0 produced a razor edge and 100 produced a feather, the
  opposite of the label. The uniform is now `uHardness` with `inner = r · mix(0.15, 1.0, uHardness)`:
  **0 = soft** (the feather starts at 15 % of the radius and ramps to the rim), **1 = hard** (no
  feather, a crisp disc). The radius is never computed from hardness, so size and hardness stay
  independent — pinned numerically (`hardness N never paints outside the radius and never leaves the
  core transparent`) and by a JVM-side contract. `smoothstep(inner, radius, d)` is undefined when both
  edges are equal (which is exactly hardness 1), so the same Hermite curve is written out with a
  guarded edge width.
* **Parity** — the same vectors are rasterised by the export's own GL context through the same code
  path, so a painted correction appears identically in the preview and in the encoded file.

### 4.4 Preview vs export parity

* same `present()` call, same renderer, same shader, same uniforms;
* both decode the replacement video themselves at the same looped source time;
* the export pre-loads every replacement **image** (`BgRemoveResolver.imageBackgroundUris`) — the
  preview loads lazily, an exporter cannot;
* the export requests a deterministic mask for every frame and never blends.


### 4.5 Preview mask latency (adaptive cadence + inter-frame propagation)

The reported defect: the preview analysed the subject ~15 times a second on a fixed 66 ms throttle
and then held that mask for up to 400 ms, so during playback the matte trailed the subject and, on a
seek, a mask from an unrelated timeline position could be shown. Three changes, all in the preview
path; the export still segments **one mask per frame** and never blends or extrapolates.

1. **Adaptive cadence** (`MaskAnalysisCadence.adaptiveIntervalUs`). The stage measures the interval
   between rendered frames and the wall time of a segmentation (exponential moving averages) and asks
   `max(2 × frameInterval, 2.5 × inferenceUs)` clamped to **33…250 ms**. A slow phone is no longer
   asked for masks it cannot finish (which is what made it stutter), a fast one is no longer limited
   to 15/s, and the value is per device instead of a constant.
2. **Latency first** (`shouldRequestMask`). The throttle now applies *only while a usable mask is on
   screen*. If the mask does not cover the requested position (first frame after a seek/scrub) or the
   hold window has expired, the analysis starts on that frame — one inference instead of up to one
   interval of dead time. The hold window itself follows the cadence
   (`holdUs = 2.5 × interval`, clamped 180…400 ms) instead of being the fixed 400 ms.
3. **Inter-frame mask propagation** (`MaskMotionEstimator` + `uMaskShift`). Between analyses the mask
   is *reprojected*, not recomputed: a 64×36 luma grid of the two most recent analysed frames is
   searched (±3 cells, mean absolute difference) for the subject's translation, and `CUT_FS` samples
   `mask(uv - shift)` with `shift = motion × (frameKeyUs - maskKeyUs)`. Rules that keep it honest:
   * the estimate is only used while **that** mask is the one on the GPU (the pair is stored
     together, and both are cleared on an epoch change and on slot release);
   * it is **clamped** to 5 % of the frame and to 150 ms of age, and returns zero when the estimate is
     non-finite, stale, or when the analysis is a 90°/270° rotation (the axes would be swapped);
   * it is **disabled for the export**, which segments every frame anyway;
   * it is a *translation*, not per-frame segmentation and not optical flow: a deforming, rotating or
     self-occluding subject is still bounded by the cadence above. This is stated as a limitation, not
     claimed as accuracy.

Memory/CPU cost: one 64×36 grid per analysis (~2.3 KB) plus ~100 k byte comparisons per estimate,
reused from a buffer the worker already read back; no extra allocations on the GL thread.

---

## 5. Files

**Created**

| File | Why |
| --- | --- |
| `engine/ai/cutout/CutoutBrush.kt` | brush stroke model, sanitising/caps, `CutoutBrushCodec` (nested-safe `~` sub-format), `CutoutBrushTool` |
| `ui/components/CutoutBrushOverlay.kt` | paint surface mounted over the preview while a brush mode is armed |
| `app/src/test/java/com/example/engine/ai/cutout/BgRemoveContractTest.kt` | JVM contract: codec (all 19 fields, legacy, NaN/garbage), brush codec/caps/signature, resolver, fit/zoom geometry, progress/status plumbing |
| `toolchain/verify/verify_bg_remove_engine.py` | 268 checks: GLSL/Kotlin contract, ES2 legality, uniform binding + usage, texture units, GL state save/restore, mode coverage, preview/export plumbing, and a Python port of `CUT_FS` executed over fixtures |
| `docs/BACKGROUND_REMOVAL_ENGINE_ROOT_CAUSE_AND_FIX.md` | this report |

**Rewritten**

| File | Change |
| --- | --- |
| `engine/ai/cutout/SubjectCutout.kt` | `BgRemoveParams` (19 fields + brush strokes, 6 modes, 3 fits), codec v2 + legacy decode, `CutoutStatus`/`CutoutProgress`, registry with real progress, `BgRemoveResolver` (media resolution, looping, export pre-load list, fit/transform maths) |
| `engine/composition/gpu/SubjectCutoutStage.kt` | new pass: mask cache + cadence, time-based freshness, blocking/non-blocking paths, matte + background + brush shaders, background texture on unit 2, brush texture on unit 3, brush rasteriser (`BRUSH_FS`), full GL state save/restore, epoch-safe slots |
| `ui/components/AiMattingToolPanel.kt` | real panel: switch, status/progress/retry, 5 matte sliders, brush modes/size/hardness/strength/undo/clear, 6 background modes, colour/gradient palettes, image/video picker with persistence, fit chips, opacity/zoom/position/rotation, blur strength |

**Modified**

| File | Change |
| --- | --- |
| `composition/gpu/GpuCompositionRenderer.kt` | `cutoutBackgroundFrame` parameter, `resolveCutoutBackground()` (image cache / video FBO), own `fboCutoutBackground`, `videoFrameTo2D(target = …)`, both apply call sites pass the background |
| `composition/CompositionRenderGraph.kt` | forwards `cutoutBackgroundFrame` |
| `preview/PreviewCompositor.kt` | resolves + decodes the replacement video, keeps its decoder in the plan, passes it on |
| `export/AsyncFramePipelineEngine.kt` | same for the export, plus replacement-image pre-load |
| `ui/StudioViewModel.kt` | `setBackgroundRemoval` evicts the clip and repaints the paused frame; brush tool state + `add/undo/clear` stroke mutations |
| `ui/screens/EditorScreen.kt` | mounts `CutoutBrushOverlay` over the preview while a brush mode is armed |
| `ai/cutout/MaskAnalysisCadence.kt` | per-frame buckets (8 ms) instead of a decimated export window |
| `test/.../MaskAnalysisCadenceTest.kt` | rewritten to the per-frame contract (24/25/30/50/60/120 fps) |
| `androidTest/.../BodyEffectsPipelineInstrumentedTest.kt` | two new device tests: colour composite (corners red, subject untouched) and transparent/premultiplied background |

---

## 6. Performance & memory

* Analysis is decimated in **space** (≤384 px long side, one readback) and **time** (preview ≤15/s).
* The mask is a single-channel 8-bit texture, e.g. 384×216 ≈ 83 KB; the LRU holds ≤64 per clip and is
  cleared on any epoch change (enable/disable/undo), so masks never outlive their contract.
* One segmentation per **frame** on export was chosen deliberately over the previous 200 ms window:
  it costs more time and buys a matte that belongs to the frame it is drawn on. The mask cache makes
  a 2-pass/re-render cheap; the preview is unaffected.
* The blur branch weights 12 taps with the raw confidence (`maskAt`) instead of the refined matte —
  the refined matte with an expand ring would have cost ~108 texture fetches per pixel.
* No allocation inside the draw path: mask bytes are recycled per slot, `readBuf` is reused, the
  source bitmap is never re-read.
* GL objects are per slot and released with a genuine GL context (`release()`), or forgotten without
  deletion after a context loss (`onContextLost()`).

---

## 7. Bugs fixed (summary)

1. Effect vanishing mid-session (failure latch) — fixed, with a real Retry.
2. Effect blinking off during playback / vanishing on scrub — fixed by caching + a time-based hold.
3. A mask from another frame after a seek — fixed by the freshness window and per-frame buckets.
4. Export matte stepping/lagging (200 ms windows, blended across windows) — fixed.
5. Replacement background impossible (no media path) — implemented for images and video.
6. Background *in front of* the subject / black background on the main track — fixed by the premultiply
   contract and the explicit panel hint.
7. Settings lost on reopen (4-field legacy codec) — v2 codec with legacy read.
8. Stale textures bleeding across clips — full GL state save/restore, per-clip FBOs, own FBO for the
   replacement video.
9. Panel had dead/inert controls (colour chips that only re-encoded a colour while the pass ignored it) —
   every control now maps to a uniform or to a real media reference, and the verifier fails if a
   `BgRemoveParams` field loses its UI control or its shader reader.
10. A slider move not repainting the paused preview (timeline edit alone does not reach the render gate).

---

## 8. Tests executed in this environment

| Command | Result |
| --- | --- |
| `python3 toolchain/verify/verify_bg_remove_engine.py` | **OK — 461 checks**, 0 failures |
| `python3 toolchain/verify/verify_effect_shaders.py` | OK — 1020 checks, 0 failures |
| `python3 toolchain/verify/verify_chroma_key.py` | OK — 52 920 combinations |
| `python3 toolchain/verify/verify_gl_sampler_contract.py`, `verify_texture_units.py`, `verify_render_contract.py`, `verify_shader_parity.py`, `verify_look_model.py`, `verify_retouch_export_parity.py`, `verify_black_frame_recovery.py`, `verify_export_orientation.py` | OK |

What the new verifier actually proves:

1. every uniform in `CUT_FS` is declared, bound **and read** (a dead uniform = a dead slider);
2. samplers sit on units 0/1/2 and those units are activated;
3. the shader is legal GLSL ES 1.00 (no `texture()`, no bit ops, constant loop bounds, balanced);
4. every `MODE_*` value has a branch;
5. `apply()` saves and restores FBO, viewport, program, three texture units, VAO, array buffer,
   blend/depth/scissor, and passes the frame through on any exception;
6. preview **and** export pass the replacement video frame and the replacement image list; the main
   layer and overlays both hand over their background texture; the two backgrounds use different FBOs
   and both are released;
7. mask caching, per-bucket identity, freshness in time, and the export's no-blend rule;
8. a **Python port of the shader** (with every load-bearing expression asserted verbatim against the
   GLSL) is executed: alpha-0 → background colour exactly, alpha-1 → subject exactly, 50 % confidence →
   partial matte, expand/contract monotonic, hair lifts the band but keeps 0/1, decontamination reduces
   the edge error, opacity 0 keeps the original, gradient reaches both colours, zoom/offset/rotation
   move the sample as advertised, contain-fit letterbox falls back to the original, and a blurred
   background never contains the subject;
9. the fit/zoom maths is re-derived independently and compared with the numbers the JVM test asserts;
10. the **brush**: the paint surface is mounted only while armed, pockets nothing when disarmed,
    strokes reach the clip through `setBackgroundRemoval`, the nested sub-format cannot contain the
    `v2` separator (a data-destroying bug found and fixed while writing this check), `BRUSH_FS` is
    ES 1.00-legal with a literal loop bound matching `BRUSH_CHUNK`, texture unit 3 is saved/restored,
    and the brush maths is executed: a dot is a screen-circular disc, 70-point strokes rasterised in
    32-point chunks are bit-identical to a single-pass polyline, erase beats restore where they
    overlap, a stroke painted at the top never lands at the bottom, strength scales the correction
    and hardness feathers the rim without moving the centre — with the direction corrected in this
    pass: hardness 1 is the crisp disc, hardness 0 the feathered one, and neither changes the radius;
11. **preview latency**: the Python mirrors of `adaptiveIntervalUs`/`holdUs` and of
    `MaskMotionEstimator` are executed — the cadence is FPS-aware, device-aware, monotonic in the
    inference cost and always inside 33…250 ms; the hold window covers an in-flight analysis and never
    exceeds 400 ms; a synthetic subject that moved +2 cells is measured as (+2, 0), a +3 row move as
    (0, +3), identical/flat/unrelated frames report no motion, and the extrapolated shift — applied
    through `mask(uv - shift)` as in the GLSL — lands the mask lookup on the subject's **previous**
    position while the opposite sign demonstrably lands elsewhere.

---

## 9. Not executed here — stated plainly

This sandbox has **no JDK, no Android SDK, no Gradle cache and no GPU/emulator**:

* `./gradlew :app:compileDebugKotlin`, `:app:testDebugUnitTest` and
  `:app:connectedDebugAndroidTest` were **not run**. The new JVM tests
  (`BgRemoveContractTest`, `MaskAnalysisCadenceTest` incl. the cadence/hold cases,
  `MaskMotionEstimatorTest`) and the two new device tests are written but their results are
  **unknown**. The Kotlin in this pass (motion wiring, adaptive cadence, hardness rename) therefore has
  **no compiler evidence at all** — only the brace/paren balance audit, the verifier contract and a
  careful read of every changed site.
* No pixel-level evidence exists for this change beyond the CPU port and the static contract above.
  A device/emulator run of `BodyEffectsPipelineInstrumentedTest` (including the two new tests) and one
  export at 720p and 1080p are the outstanding validations.
* The signatures the new code calls were verified by reading the sources
  (`SubjectMaskWorker.analyse/submit/isAvailable/awaitProbeVerified/lastFailure`,
  `MaskTemporalFilter.canBlend/blend`, `GlFramebuffer`, `GlUtil`, `FullscreenQuad`, `chromaBackgroundTexture`,
  `videoFrameTo2D`, `PreviewCompositor.decoderFor`, `AsyncFramePipelineEngine.decodeClipFrame`), but a
  compiler is the only proof.

---

## 9b. Verification attempts in this environment (verbatim)

The brief asked for `./gradlew :app` (three times), an on-device playback test, real background-media
pixel tests, a mask-accuracy test and a 720p/1080p export comparison. **None of those can run here.**
What the sandbox actually printed:

```
$ which java javac kotlinc gradle
        (nothing - all four are absent)

$ java -version
bash: line 1: java: command not found

$ echo "${ANDROID_HOME:-unset} ${ANDROID_SDK_ROOT:-unset}"
unset unset

$ ls /usr/lib/jvm /opt/android*
ls: cannot access '/usr/lib/jvm': No such file or directory
ls: cannot access '/opt/android*': No such file or directory

$ ./gradlew :app
ERROR: JAVA_HOME is not set and no 'java' command could be found in your PATH.

Please set the JAVA_HOME variable in your environment to match the
location of your Java installation.

$ cat gradle/wrapper/gradle-wrapper.properties | grep distributionUrl
distributionUrl=https\://services.gradle.org/distributions/gradle-9.3.1-bin.zip
```

The wrapper would also need `services.gradle.org` plus the Google/Maven Central artifact hosts, and
this sandbox's egress allow-list does not include them, so a JDK alone would still not produce a
build. Consequently:

| Requested verification | Status |
| --- | --- |
| `./gradlew :app` ×3 (compilation) | **NOT RUN** - no JDK, no Android SDK, no artifact network |
| Playback test (image + video, seek 25/50/75/100 %) | **NOT RUN** - no emulator, no GPU |
| Real background-media pixel tests (6 modes) | **NOT RUN on device.** CPU reference of the compositing maths: executed (§8) |
| Mask accuracy (hair, hands, motion, multi-person) | **NOT RUN** - requires the ML Kit models on a device |
| Preview vs export parity at 720p/1080p | **NOT RUN** - requires a real encoder/decoder |
| Brush restore/erase on screen | **NOT RUN on device.** Contract + rasteriser maths: executed (§8, checks 10) |

Any statement in this document that reads as "verified" means "verified by the static contract
verifier and/or the CPU reference implementation", never "observed on a device".

## 10. Remaining limitations (honest list)

1. **Restore / erase brush: implemented, but only exercised by static + CPU-reference checks.** The
   vectors, persistence, rasteriser and shader composition are real and verified off-device; what is
   *not* verified is the on-screen result, because the y-flip convention (UI captures top-down, the
   FBO's v axis runs bottom-up) and the exact frame rect the overlay is mounted on can only be
   confirmed with a rendered frame. If the flip is wrong the stroke appears mirrored vertically -
   the first thing to check in a device run, and a one-line fix (`1f - pts[.. + 1]`).
2. **Model capability.** ML Kit subject/selfie segmentation returns one dominant-person confidence
   mask. Hair and fine edges are recovered by the shader, not by a temporal video model: there is no
   MODNet/RVM in the project and none was added (no runtime download, no new native dependency).
   Arbitrary objects, multiple independently tracked people and true per-frame temporal consistency
   are therefore **not** claimed.
3. **Export time.** One segmentation per frame is a deliberate cost (the previous 200 ms window was
   ~6× cheaper and wrong). A long export of a background-removal clip is dominated by segmentation.
4. **Preview vs export, fine detail.** The preview shows a mask up to 400 ms old while it computes the
   next one, so on a fast pan the preview matte can trail the export matte by a few frames. The
   composition (order, background, colour) is identical; only matte freshness differs.
5. **Video replacement background** is cover-fitted by the compositor (same as the chroma key), so
   contain/stretch apply to images; the user zoom/offset/rotation apply to both.
6. **Rotation direction** of the background is a visual convention (positive angles rotate the sample
   space); it is consistent between preview and export but not calibrated against any external tool.
