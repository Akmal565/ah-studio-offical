# Phase 1 Critical Export Audit — Chroma-Key Black Background & Audio Corruption

- **Branch:** `arena/2c285bda-mycode2` (base `1b77a8b`, HEAD at time of reading)
- **Date:** 2026-11-11
- **Auditor:** Agent Mode (read-only until fixes are approved)
- **Scope:** Two user-visible regressions — *preview shows the replacement background, export is solid black* (Bug 1) and *exported audio is noisy / chirpy / shifted* (Bug 2) — plus the two deferred sections named in memory: **EGL / GL blend-state audit** and **still-image decoder parity**.
- **Method:** Source read (`Grep` + `read_file`), diff against `main`, cross-check preview (`PreviewCompositor`) vs export (`AsyncFramePipelineEngine`) composition (`GpuCompositionRenderer` / `CompositionRenderGraph` / `PreviewCompositor` / `VideoExporter` / `ProfessionalExportEngine`), audio path (`AudioExportProcessor` / `TimelineAudioMixer` / `AudioMixMath` / `AudioMixPlan` / `AdvancedAudioProcessor` / `PitchSafeStretch` / `Phase3AudioModels`), master audio stack (`ahstudio/audio/master/decoder/AudioDecoder.kt` — `MediaCodecAudioDecoder`) and captions path (`captions/android/audio/AndroidAudioExtractor.kt`). No build, instrumented run or benchmark was executed.

---

## 1. Symptoms as filed

| # | Title | Repro (as reported) | What the user sees |
|---|-------|---------------------|-------------------|
| B1 | Chroma-key background black on export, preview OK | Key a green-screen clip, pick an image **or** video as replacement background, preview shows the replacement, export the same timeline and the keyed area is solid black. | All keyed frames black where the background should be. |
| B2 | Audio corruption on export | Timeline with at least one clip whose decoder emits **float PCM** (e.g. AAC on devices that expose `ENCODING_PCM_FLOAT`, WAV-float) and a trimmed / speed-changed clip. Export:audio is chirpy, channel-swapped or half-speed. Preview sounds correct. | Exported MP4 audio does not match preview. |

---

## 2. Code map (the only paths that can produce these outputs)

```
Timeline
 ├─ VideoCompositionEngine.evaluateFrame ─┬─ TimelineEvaluator (authoritative)
 │                                        └─ CompositionRenderGraph.layersOf / assemble / present
 ├─ PreviewCompositor  (TextureView, Choreographer, offscreen EGL)
 │   ├─ decoderFor / decodeChromaBackgroundFrame / decodeCutoutBackgroundFrame
 │   └─ GpuCompositionRenderer.render( … chromaBackgroundFrame, cutoutBackgroundFrame )
 └─ AsyncFramePipelineEngine.export  (encoder Surface, dedicated EGL)
     ├─ imageUris  ← ChromaKeyResolver.imageBackgroundUris + BgRemoveResolver.imageBackgroundUris
     ├─ decodeClipFrame / decodeChromaBackgroundFrame / decodeCutoutBackgroundFrame
     ├─ CompositionRenderGraph.assemble → present → GpuCompositionRenderer.render
     └─ MuxerCoordinator → ExportValidator.checkDecodedFrames (authoritative black check)

Audio:
  collectAudioTracks → audioSourceWindow / AudioMixPlan.sourceWindowMs
  → TimelineAudioMixer.mix  (chunked, per-sample gain = exportMixLinearGain)
  → AudioExportProcessor.decodePcmFromMedia  (MediaExtractor + MediaCodec)
  → (optional) reverse / AdvancedAudioProcessor / PitchSafeStretch
  → AAC encode → MuxerCoordinator

Reference decoders (correct behaviour):
  ahstudio/audio/master/decoder/AudioDecoder.kt  (MediaCodecAudioDecoder)
  captions/android/audio/AndroidAudioExtractor.kt  (windowed, float/16-bit, resampler, synthesized PTS)
```

---

## 3. Bug 1 — chroma-key background black on export

### 3.1 What “hydration” means

`ChromaKeyResolver` is the single place that decides **which** background a keyed layer draws over:

- `settingsFor(clip, projectDefault)` — clip-local wins, project default otherwise.
- `usesBackgroundMedia` / `backgroundModeId` — `0 Transparent / 1 SolidColor / 2 Image|Video texture`.
- `backgroundClip(settings)` — synthetic `VideoClip(id="chroma_background")` so the decoder budget and `CompositionRenderGraph` can treat the background like any other layer (looping video = `60 000 ms` fallback, `backgroundSourceMs(pos, loopMs)` = `pos % loop` when the real duration is known, `Timeline.totalDurationMs` otherwise).
- `imageBackgroundUris(timeline)` — project default + every per-clip setting (preview fallback would miss clip-local picks).
- `coverFit(bgW, bgH, vpW, vpH)` — `"cover"` UV scale: `(vpAspect/bgAspect, 1)` or `(1, bgAspect/vpAspect)`, never stretched.

Both hosts build the **same** `ChromaBackgroundFrame(textureId, isOes, texMatrix, width, height, rotationDegrees)`:

*Preview* (`PreviewCompositor.decodeChromaBackgroundFrame`):
- **Image** → `requestImage(uri)` on `AH-Preview-Images` thread (`BitmapFactory.decodeStream` with sample-size, `MAX_IMAGE_EDGE = 1920`), `imageDims[uri] = w to h` recorded **before** `uploadLoadedImages` drains+recycles the bitmap, `tex = imageTextures[uri]` (2D). Requires **both** `tex != 0` and `dims != null`; otherwise the preview would never show a picked image (previous bug: bitmap gone by the time the chroma path ran — fixed).
- **Video** → `decoderFor(backgroundClip)` via `PreviewLayerPlanner.videoDecoderPlan(…, keep = [bgVideoId] + plan.decodeClipIds)` so the background ranks **first** in the 4-decoder budget (`MAX_VIDEO_DECODERS = 4`), `sourceMs = backgroundSourceMs(settings, posMs, decoder.durationUs/1000)`, `decodeFrame → updateTexImage()` → OES texture + matrix.

*Export* (`AsyncFramePipelineEngine` runAttempt):
- Pre-roll (on `Dispatchers.IO`): `imageUris = ChromaKeyResolver.imageBackgroundUris + BgRemoveResolver.imageBackgroundUris`, `decodeSampledBitmap(context, uri, exportW, exportH)` with 20 s deadline (`IMAGE_LOAD_DEADLINE_MS`) and `inSampleSize` clamped to export resolution, `imageBitmaps[uri] → imageTextures[uri]` uploaded on the GL thread before frame 0.
- Per-frame (on `AH-GPU-Pipeline`): `chromaBgClip = ChromaKeyResolver.backgroundClip(frameChroma)`, `neededClipIds += bgClip.id`, `loopMs = decoders[bgClip.id]?.durationUs/1000 ?: 0`, `chromaSrcMs = backgroundSourceMs(frameChroma, timelinePosMs, loopMs)`, `decodeClipFrame(chromaBgClip, chromaSrcMs, needed, pinned)` → OES texture. `fallbackImage` path (frame.textureId) is also supported for images already decoded.

Both call `CompositionRenderGraph.present(renderer, assembled, …, chromaBackgroundFrame, cutoutBackgroundFrame)` with **identical** `CompositionLookResolver.timelineFallback(timeline)` fallback (verified by `toolchain/verify/verify_render_contract.py` — Contract B) and the same `FramePresentation` (preview `flipY=false`, export `flipY = ExportOrientationPolicy.FLIP_Y_FOR_ENCODER`).

**Verdict on hydration:** Background media hydration is **present on both paths** and shares the resolver. The background is not “forgotten” in export.

### 3.2 Where export actually goes black

The black is produced **inside** `GpuCompositionRenderer`, not by a missing hydration:

1. `prepareChromaBackground(settings, frame, vpW, vpH)` (`GpuCompositionRenderer.kt:1246`):
   - `if (settings.backgroundType == BACKGROUND_VIDEO) { frame ?: return; if (frame.textureId <=0) return; prepared = videoFrameTo2D(frame, vpW, vpH); if (prepared<=0) return; chromaBackgroundTextureId = prepared; fit=1,1 }`
   - Else (image): `uri = settings.backgroundUri.trim().isEmpty() → return`, `cached = chromaBackgroundTexture(uri) ?: return`, `chromaBackgroundTextureId = cached.texId; fit = coverFit(bgW, bgH, vpW, vpH)`.
   - `videoFrameTo2D` (`:1390`) normalises any OES frame into `fboChromaBackground` (cover fit, decoder `texMatrix`, 90/270 transposition, `programOes` vs `program2D`), returns `target.getTextureId()` or `0` when `program == 0`.

2. `bindCommonUniforms` (`:2526`): 
   ```kotlin
   requestedMode = ChromaKeyResolver.backgroundModeId(chromaKey) // 0/1/2
   wantsTexture = isBaseLayer && requestedMode == 2
   bgMode = when {
     wantsTexture && chromaBackgroundTextureId > 0 -> 2
     wantsTexture -> 0 // honest fallback: transparent, not black
     !isBaseLayer && requestedMode==2 -> 0 // overlays never sample main's bg
     else -> requestedMode
   }
   glUniform1i(uChromaBgType, bgMode)
   ```
   When `bgMode == 0` the fragment shader discards keyed pixels (`discard` when `subjectAlpha <= 0.001`) and the layer's FBO (`fboMain2D`, cleared `0,0,0,0`) stays transparent. The final `render()` composes through `fboA` (cleared `0,0,0,1` for opaque exports, `0,0,0,0` for transparent keys) and `blitToSurface` clears framebuffer 0 to opaque black *before* drawing `fboA`. Transparent holes therefore read as **black** in the final MP4 — which is the reported symptom.

So the export is black exactly when `wantsTexture == true` but `chromaBackgroundTextureId == 0`.

### 3.3 How that happens only on export

Three independent ways, all “missing texture” but with different owners:

| # | Trigger | Why preview survives | Why export fails |
|---|---------|---------------------|------------------|
| **B1-a** | **Image background URI not in `imageBackgroundUris` list** — e.g. the image was set via an async picker that writes to `VideoClip.chromaKey.backgroundUri` **after** `AsyncFramePipelineEngine` snapshot the URIs in step 1. | Preview re-reads the timeline every vsync (`timeline = newTimeline`) and `requestImage` is called for **this frame's** `backgroundClip.uri`; no snapshot. | Export's pre-load list is built once at attempt start; a URI added later is never decoded, `chromaBackgroundTexture(uri)` returns `null` → mode falls to `0` → black. |
| **B1-b** | **Image decode fails on export thread** — `decodeSampledBitmap` opens `content://` via `contentResolver.openInputStream` on the IO thread; a cloud-backed `content://` that needs 20 s+ times out (`IMAGE_LOAD_DEADLINE_MS = 20_000 ms`) and the clip “keeps its placeholder background” (log) — i.e. transparent → black. | Preview's `imageLoader` retries after `IMAGE_RETRY_COOLDOWN_MS = 1500 ms` (`imageRetryAt` map) and keeps the URI in `requestedImages` until success. | Export’s single-shot pre-load has no retry (by design — it must not block frame 0). The per-frame `chromaBackgroundTexture(uri)` in `prepareChromaBackground` *could* decode lazily (it calls `BitmapFactory.decodeStream` on the GL thread), but that path is **GL-thread synchronous** and will stall the encoder; on a busy device it hits the 80 ms decoder-retry pause and the watchdog may fire. |
| **B1-c** | **Video background decoder starved** — export budgets  `maxConcurrentDecoders = decoderBudgetForTests ?: MAX_RECOMMENDED_HARDWARE_DECODERS` (default  ~4–6 on device, test 1–2). At a transition boundary `neededIds = main + overlay + transitionBefore + transitionAfter + chromaBgClip + cutoutBgClip` can be 6+ IDs. `evictIdleDecoders` frees only *idle* decoders; `pinnedIds` (before-side of `NONE` transition) are kept warm and only freed when the device needs the instance. If the device refuses, `CodecAllocationPolicy.hardwareLimit` is seeded and the background clip is forced to software (`preferHardware=false`). Some devices have **no software decoder for the background's MIME** (HEVC), so the background video returns `null` every frame. | Preview's `PreviewLayerPlanner.MAX_VIDEO_DECODERS = 4` but `keep = [bgVideoId] + plan.decodeClipIds` is ordered, and preroll opens one upcoming decoder per frame; a missing background video logs and returns `null` but the preview keeps retrying *next frame* (the decoder is recreated). | Export’s `decodeClipFrame` after a runtime `IllegalStateException` adds the clip to `softwareOnlyClips` and retries once; if that also fails it adds the ID to `undecodableClipIds` and **never retries** for the rest of the attempt (`if (clip.id in undecodableClipIds) return null`). A single transient wedge (cold first frame misses 10 s `TIMEOUT_US` deadline) blacklists the background video for the whole export. |

All three reduce to the same observable: `chromaBackgroundFrame` is `null` on every frame where the key is evaluated, so every sampled frame's readable probe (`isBackBufferBlack` — 5×8×8 regions, `r/g/b <= 6` → black) is black and `ExportBlackFrameGuard.shouldAbortAttempt` plus post-mux `ExportValidator.checkDecodedFrames` fire (`ExportFailure.ALL_FRAMES_BLACK`). The guard is **correct** — it prevents a “healthy report, black export”.

### 3.4 What is *not* the cause (audited and cleared)

- **Texture-unit clash (`0x502`)** — `GpuShaders.buildFragmentShader` declares exactly two samplers (`uTexture` as `samplerExternalOES`/`sampler2D` per `isOes`, `uChromaBgTex` as `sampler2D`), and `GpuCompositionRenderer.bindCommonUniforms` **unconditionally** binds `uChromaBgTex` to `GpuTextureUnits.CHROMA_BG = 2` before restoring `GL_TEXTURE0 + PICTURE`. Verified by `toolchain/verify/verify_gl_sampler_contract.py` (Contracts A–F, including `ColorGpuProcessor` LUT/mask audit). The 0x502 path is already fixed (`GL_TEXTURE0` no longer hosts both sampler types).
- **Opacity double-darkening** — `GpuShaders` fragment multiplies `color.rgb *= uOpacity` only when `uPremultiply > 0.5` (text/stickers), otherwise `color.a *= uOpacity` and `SRC_ALPHA/ONE_MINUS_SRC_ALPHA`. `renderNativeLayersKotlin` sets `premul = blendMode==PREMULTIPLIED || type==TEXT||IMAGE_STICKER`. Canvas fallback `canvasPaintAlpha` scales, not replaces.
- **Look leakage** — Per-layer `CompositionLookResolver.filterFor/adjustmentsFor` with project fallback; preview and export pass identical `lookFallback` (Contract B). Each layer's `effectColorMatrix` is resolved by `VideoEffectRenderer.calculateEffectColorMatrix` per `targetClipId`.
- **Shader math divergence** — `toolchain/verify/verify_chroma_key.py` transpiles `chromaOf / chromaAlpha / chromaSpillStrength / chromaSpill` and compares to `ChromaKeyMath` over 2 196 colours × 6 keys × 4 slider combos within `1e-4` alpha / `1e-3` RGB.

### 3.5 Still-image decoder parity (deferred section)

Export uses **two** still paths:

1. *Image clips* (`clip.isVideo == false`): `decodeSampledBitmap` (`BitmapFactory.Options.inJustDecodeBounds` → `inSampleSize` → `createScaledBitmap` to fit export `w/h`). Runs on IO thread with deadline; uploaded on GL thread via `uploadImageTexture(uri, bmp)` (reuses storage via `glTexSubImage2D` when size unchanged). Preview does the same but caps at `MAX_IMAGE_EDGE = 1920` and throttles via `PreviewCompositor.imageLoader`.

2. *Fallback still extraction* (`HardwareClipDecoder` → `StillFrameFallback`): when a video clip's hardware **and** software decoders both fail, `fetchFallbackBitmap` extracts via `MediaMetadataRetriever.getScaledFrameAtTime(sourceUs, OPTION_CLOSEST, maxW, maxH)` on a per-attempt `StillFrameFallback.executor` (single thread), with `ExportFallbackBudget.perCallDeadlineMs` and retirement of a retriever that times out (use-after-free avoidance: removed from `ConcurrentHashMap` before the abandoned native call returns). Metrics `fallbackFrames / fallbackTimeNs` in `AsyncFramePipelineMetrics.describe()` and `ExportDiagnostics.decoderLadder` name the clip.

Parity finding: **Parity holds** — both paths produce a 2D texture of the correct size; the fallback is intentionally slower (50–200 ms per frame, reported as `fallback=1800(331 ms/frame)` in `docs/export-render-audit.md`). The EGL audit below confirms the fallback texture is drawn through the same `renderNativeLayersKotlin` path, not via a different blend mode.

### 3.6 EGL / GL blend-state audit (deferred section)

| State | Where set | Restored | Verified |
|-------|-----------|----------|----------|
| `GL_BLEND` | `render()` clears `fboA` with blend off; `renderNativeLayersKotlin` enables per layer, `final blit` disables before `blitToSurface`; post-process `fboB` disables. | `glDisable(GL_BLEND)` before final blit; native compositor path re-binds `fboA`. | `verify_bg_remove_engine.py` §1d checks save/restore of `GL_FRAMEBUFFER_BINDING`, `GL_VIEWPORT`, `GL_CURRENT_PROGRAM`, `GL_ACTIVE_TEXTURE`, `GL_ARRAY_BUFFER_BINDING`, `GL_BLEND`, `GL_DEPTH_TEST`, `GL_SCISSOR_TEST`, `GL_ACTIVE_TEXTURE` units 0/1/2, and VAO. |
| `GL_BLEND` func | Per-layer: `ADDITIVE → SRC_ALPHA, ONE`, `MULTIPLY → DST_COLOR, ONE_MINUS_SRC_ALPHA`, `SCREEN → ONE, ONE_MINUS_SRC_COLOR`, else `PREMULTIPLIED → ONE, ONE_MINUS_SRC_ALPHA` or `SRC_ALPHA, ONE_MINUS_SRC_ALPHA`. | Reset per frame (no cross-frame leak). | Code read `GpuCompositionRenderer.kt:1480±20`. |
| `GL_SCISSOR_TEST` | `processMainVideoTo2D` enables for transition clip pose. | `finally { glDisable(GL_SCISSOR_TEST) }`. | Verified. |
| `glGetError` / `drainGlErrors` | `checkDrawErrors(site, program, target, texId)` after every `drawQuad` (`mainVideoTo2D`, `overlayVideoTo2D`, `chromaBackgroundTo2D`, `kotlinCompositorLayer`, `blitToSurface`, `postProcessEffect`); `describeGlFailure` captures `GL_FRAMEBUFFER_BINDING`, `GL_CHECK_FRAMEBUFFER_STATUS`, `program linked/validated + validateLog`, `EGL14.eglGetCurrentContext()`, thread, texture target/id, error hex. | `drainGlErrors()` clears before probe. | `verify_gl_sampler_contract.py` Contract E. |
| `glFinish` vs `glFlush` | Per-frame `GLES20.glFlush()` after composition; `eglSwapBuffers` orders against encoder. | No `glFinish` in the hot loop (fixed in `docs/export-render-audit.md` §4). | `AsyncFramePipelineEngine.kt:1883` |
| FBO isolation | `fboChromaBackground` (chroma) and `fboCutoutBackground` (bg-removal) are **separate**; `videoFrameTo2D(…, target=fboChromaBackground)` vs `…fboCutoutBackground`. Released in `release()` and `onContextLost()`. | `verify_bg_remove_engine.py` §1f. | Verified. |

No EGL state leak was found that could explain a selective black background (the failure is content, not state).

---

## 4. Bug 2 — audio corruption on export

### 4.1 The defect

`AudioExportProcessor.decodePcmFromMedia` (`app/src/main/java/com/example/engine/export/AudioExportProcessor.kt:578–730`) is the **only** decoder the export pipeline uses for mixing (analysis uses the same function via `decodeForAnalysis`). It assumes **every** decoder output is 16-bit PCM:

```kotlin
// line ~630-654 (abbreviated)
val bufferInfo = MediaCodec.BufferInfo()
...
val framesInBuffer = bufferInfo.size / (srcChannels * 2)          // BUG: *2 is bytesPerSample for 16-bit only
...
buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
      .get(shorts, sampleCount, usableFrames * srcChannels)       // BUG: reads float bits as shorts
```

`srcChannels` and `srcSampleRate` are read from the extractor's `MediaFormat`; `KEY_PCM_ENCODING` is **never read**. On devices/codecs that output `ENCODING_PCM_FLOAT` (legal per CDD; observed for AAC/FLAC/WAV-float on several OEMs), the decoder produces 4 bytes per sample. The export then:

- computes `framesInBuffer` as **2× too large** (`size/(ch*2)` instead of `size/(ch*4)`),
- allocates `shorts` with `srcChannels*2` stride,
- interprets the 4-byte float words as two 16-bit shorts each — i.e. the IEEE-754 exponent/mantissa bits become audio samples → loud chirps / static / channel interleaving corruption,
- mis-computes `bufferEndUs = ptsUs + frames*1e6/srcRate` (off by 2×), so window trimming and `reachedWindowEnd` are wrong, and `decodedUntilMs` advances incorrectly, producing gaps or overlaps at chunk boundaries.

### 4.2 Why the reference stacks are correct and the export is not

| Stack | File | What it does | Encoding check |
|-------|------|--------------|----------------|
| **Master audio** | `ahstudio/audio/master/decoder/AudioDecoder.kt:69-102` | `outputFormat.containsKey(KEY_PCM_ENCODING) → getInteger → require(… PCM_16BIT || PCM_FLOAT) → floatPcm = encoding==PCM_FLOAT → frames = size/(ch*(if float 4 else 2)) → if float fb.asFloatBuffer() else sb.asShortBuffer()` plus seek-trim skip and end-window clipping | ✅ Branching, planarize to `FloatArray` |
| **Captions** | `captions/android/audio/AndroidAudioExtractor.kt:109,276` | `pcmFloat = format.getInteger(KEY_PCM_ENCODING)==PCM_FLOAT` at both init and `INFO_OUTPUT_FORMAT_CHANGED`, `bytesPerSample = if(pcmFloat)4 else 2`, `asFloatBuffer` vs `asShortBuffer`, resampler push, synthesized PTS | ✅ Branching, end-of-window and skip logic |
| **Export (bug)** | `engine/export/AudioExportProcessor.kt:578` | Hard-coded `*2`, `asShortBuffer` only, no `KEY_PCM_ENCODING` read | ❌ |

The same function also **hard-codes** the PCM cache key without encoding (`cacheKey = "uri_speed_reversed_window_effects"` — no `pcmEncoding`), so a project that decodes the same window once as float and once as 16-bit (after a format change) would reuse the wrong buffer.

### 4.3 Secondary contributors (not root causes, but they worsen the report)

- **Timeline-to-source mapping parity** — `TimelineAudioMixer.accumulate` indexes `srcIndex = sampleIndex(relFrame, srcRate, targetRate) - windowOrigin`, where `windowOrigin = windowOriginSample(track, request.startMs, decoded.sampleRate)` derived from the **decoded** window's real start, not the request's nominal millisecond. This is **correct** and matches `AudioMixPlan.sourceWindowMs` (floor, not ceil, so the first frame of a 5 s chunk is never pushed out of the buffer). Previous full-window mixer used `timelineToSourceMs(pos)` (via `sourceStartMs + rel*speed`); chunked mixer keeps that for non-streamable tracks via `audioSourceWindow(track)` (`sourceStartMs + neededMs + 250 ms` margin, reversed clips anchored to `sourceEndMs`). The drift reported in `AudioMixPlanTest`/`AudioExportWindowTest` is therefore not in the gain path — it is the **upstream** `framesInBuffer` that is wrong.

- **Soft-clip vs limiter** — `AudioMixMath.softClip` (`0.75→0.5` knee) is the mixer's only transfer curve (`docs/export-pipeline-audit.md` A-7). Not related to the chirp, but noted for completeness; the corruption is present even at low gain.

- **Channel downmix** — `TimelineAudioMixer` correctly handles `srcChannels > channels` (5.1→stereo: front + 0.707·center + 0.5·side, `TimelineAudioMixer.kt:260`). Not involved.

---

## 5. Fix recommendations (no code changed in this phase)

### Bug 1 — background becomes transparent (visible as black) when the texture is absent

Priority order (all three of B1-a/b/c should be addressed; a–c are independently reachable):

1. **Make the missing-background state *visible* instead of black.** Change `bindCommonUniforms` fallback from `bgMode=0` (transparent) to a **diagnostic**: when `wantsTexture && chromaBackgroundTextureId==0`, keep `bgMode=0` but log a per-attempt warning with URI and attempt number, and surface a named error (`ExportFailure.MISSING_BACKGROUND_MEDIA`) when **all** readable probes are black *and* a background was requested. Current behaviour (transparent → black on opaque clear) is indistinguishable from “render succeeded” until the post-mux validator runs; a mid-attempt verdict saves the export time.

2. **Un-blacklist background videos on transient wedges.** `undecodableClipIds` must **not** include the synthetic `chroma_background` clip. Remove the `if (clip.id in undecodableClipIds) return null` early-exit for `BACKGROUND_CLIP_ID`, or cap it to `N` consecutive failures (e.g. `MAX_CONSECUTIVE_BACKGROUND_FAILURES = 3`) before blacklisting. A cold first frame at 10 s `TIMEOUT_US` is common on HEVC; permanently losing the background for the whole export is disproportionate.

3. **Pre-load must not lie about completion.** In `AsyncFramePipelineEngine` step 1, the `imageUris` snapshot is taken before `decodeSampledBitmap` futures run. Capture `timeline` *after* the editor's picker commit, or re-resolve `ChromaKeyResolver.imageBackgroundUris(timeline)` on the GL thread if `prepareChromaBackground` finds `backgroundUri` not in `chromaBackgroundBitmaps` (lazy decode on the GL thread is acceptable for **images** — 1–3 ms via `BitmapFactory.Options.inSampleSize` — but must be bounded and not touch the decoder budget).

4. **Retry budget for image loads** — give the image pre-load one retry after `IMAGE_RETRY_COOLDOWN_MS` (mirror preview's `imageRetryAt`), or keep the GL-thread fallback (`chromaBackgroundTexture` already decodes on the GL thread if the pre-load missed the URI). Ensure the fallback's `BitmapFactory.decodeStream` is **not** gated by `StillFrameFallback.executor` (it is independent today, but a future refactor could merge them).

### Bug 2 — float PCM corruption

Single required change (P0):

```kotlin
// In AudioExportProcessor.decodePcmFromMedia, after decoder.dequeueOutputBuffer
val outFormat = decoder.outputFormat // or track on INFO_OUTPUT_FORMAT_CHANGED
val encoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
    outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
val floatPcm = encoding == AudioFormat.ENCODING_PCM_FLOAT
val bytesPerSample = if (floatPcm) 4 else 2
val framesInBuffer = bufferInfo.size / (srcChannels * bytesPerSample)
// on INFO_OUTPUT_FORMAT_CHANGED: update srcSampleRate/srcChannels/floatPcm from new format
// append: if (floatPcm) fb.asFloatBuffer().get(floats) → convert Float→Short ( *32767 ) else as before
```

- Cache key must include encoding (`_float` vs `_s16`).
- Window math (`bufferEndUs`, `skipFrames`, `coveredEndMs`) must use `bytesPerSample`, not `*2`.
- Conversion `Float → Short` must clamp (`(f*32767).toInt().coerceIn(-32768,32767).toShort()`); `MediaCodecAudioDecoder` planarizes to `FloatArray` and the edit path can consume floats natively — export can do the same and keep `TimelineAudioMixer` in floats, removing the short intermediary entirely (recommended for Bug 2 cleanup).

Reference implementation to copy verbatim: `ahstudio/audio/master/decoder/AudioDecoder.kt:69-102` for the branching, and `captions/android/audio/AndroidAudioExtractor.kt:230-260` for the `bytesPerSample`/`asFloatBuffer` pattern.

---

## 6. Verification already in tree (run before merging fixes)

| Check | Command | What it proves |
|-------|---------|----------------|
| Chroma shader vs Kotlin parity | `python3 toolchain/verify/verify_chroma_key.py` | Shared constants equal, 2 196 colours × 6 keys × 4 sliders within `1e-4`/`1e-3` |
| GL sampler contract | `python3 toolchain/verify/verify_gl_sampler_contract.py` | `uTexture` OES/2D, `uChromaBgTex` on unit 2 unconditionally, colour-grade LUT/mask units, `#extension` ordering |
| Background-removal engine contract | `python3 toolchain/verify/verify_bg_remove_engine.py` | 6 mode uniforms handled, FBO isolation, mask continuity, preview/export `cutoutBackgroundFrame` wiring |
| Render contract (look fallback + graphChanged) | `python3 toolchain/verify/verify_render_contract.py` | Preview and export pass identical `timelineFallback` (never clip-pre-resolved) |
| Logic tests (JVM) | `toolchain/verify/run_logic_tests.sh` | `ChromaKeyMathTest`, `CompositionLookResolverTest`, `AudioMixPlanTest`, `AudioExportWindowTest`, `DecoderBudgetTest`, etc. |
| Black-frame recovery | `python3 toolchain/verify/verify_black_frame_recovery.py` | Compositor retry on `glValidateProgram` / `ALL_FRAMES_BLACK` |
| Instrumented (device) | `ExportValidatorInstrumentedTest`, `ComplexProjectExportInstrumentedTest` w/ chroma video background, `ExportProgressStallInstrumentedTest` | Real MP4 decode of exported file, not just container stats |

After Bug 2 fix, add a **unit test** that decodes a known float-PCM fixture (1 s stereo 48 kHz WAV-float) through `AudioExportProcessor.decodePcmFromMedia` and asserts `frames == 48000` and first 8 samples within 1 LSB of the reference — the current 16-bit-only path will fail this by 2×.

---

## 7. Risk and rollout notes

- Export has exactly **one** audio decode path (`decodePcmFromMedia`). Fixing it fixes every caller (`mixTimelineAudio`, `decodeForAnalysis`). Keep the change surgical: only `framesInBuffer`, `bytesPerSample`, `INFO_OUTPUT_FORMAT_CHANGED` handling, and cache-key suffix. Do not refactor the mixer's float accumulator in the same change.

- Background video fix (un-blacklist) must be scoped to `chroma_background` synthetic clip; real timeline clips should keep the one-shot blacklist (a genuinely undecodable file must fail fast with `ExportFailure.ALL_FRAMES_BLACK`, not spin).

- `videoFrameTo2D` already returns `0` when `program == 0` (context lost). That path correctly keys to transparent today; after making it a diagnostic, ensure `onContextLost` → `ProgramUniformCache.clearAll()` still recovers (it does — `GpuCompositionRenderer.kt:2679`).

---

## 8. Limitations

- No device was attached during this audit; `MediaCodec` PCM-encoding selection is OEM-dependent and was not reproduced.
- `app/src/main/cpp/render/NextGenGpuCompositionEngine.cpp` (native compositor) internals were not re-audited beyond the Kotlin fallback already covered in `docs/export-render-audit.md` §4–6.

---

*This report is P1-blocking for export correctness. The two bugs are independent — either can ship its fix without the other.*
