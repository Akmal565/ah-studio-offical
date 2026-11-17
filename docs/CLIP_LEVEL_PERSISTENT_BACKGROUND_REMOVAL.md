# Clip-Level (Persistent) Background Removal for Still Images

**Defect:** *"Background removal only applies at the playhead position. It disappears during playback,
when I scrub, and after I extend the clip."*

**Branch:** `arena/f2259096-ms-code` (base `7a86137c4db3446a47f10783b7574a2b61ce9857`).
**Status:** implementation complete in source; static + executable-reference verification is green.
**Android compilation and device execution were NOT possible in this environment — see §9, stated plainly.**

---

## 1. Root cause

The removal was never *stored*. It was a decision re-made for every rendered frame:

```
SubjectCutoutStage.apply(clipId, …, frameKeyUs = frame.timelinePosMs * 1000)
  └─ maintainMask(...)            // is there a mask for THIS timeline position?
       └─ isFresh(slot, frameKeyUs)   // 180–400 ms freshness window
            └─ stale → srcTex pass-through   // ← the original background, back again
```

Three consequences follow directly, and they are exactly the three reported symptoms:

| Symptom | Cause in the code |
| --- | --- |
| Effect exists only at the position where it was applied | The mask was keyed by `frameKeyUs = timelinePosMs * 1000`. Any other position is a cache miss. |
| Disappears during playback | The 180–400 ms freshness window (`MaskAnalysisCadence.holdUs`) expired between analysis passes, so most frames were drawn with `srcTex` unchanged. |
| Disappears when the clip is extended | Nothing was keyed by anything but the position, so extending changed which positions had a mask — and the mask itself lived only in a live GL `Slot` (`HashMap<String, Slot>` inside the stage). |
| Disappears after reopening the project | There was no field on `VideoClip` holding a matte, and no file. The GL slot is gone with the process. |

The mask for a **still image** is a pure function of that image. Re-deriving it per frame is both
wrong (see above) and wasteful (a segmentation per rendered frame). The fix is to make it a
**property of the clip**, computed once, stored, and applied to every frame of the clip's lifetime.

---

## 2. What was implemented

### 2.1 The data model (clip-level, non-destructive)

`VideoClip.cutoutClip: String?` — a text-encoded `ClipCutoutRecord` (see §2.2). It travels with the
timeline through the existing Moshi serialization, so it saves, reopens, undoes, redoes, duplicates
and splits the way every other clip property does. No new companion JSON file, no parallel
persistence, no `mediaRefs` special case.

`ClipCutoutRecord` carries exactly the fields the requirements ask for:

| Field | Why |
| --- | --- |
| `clipId` | The clip the matte belongs to (a duplicate gets its own id — §2.5). |
| `matteFileName`, `byteLength`, `magic` | The stored matte and the proof the file on disk is that matte. |
| `analysisWidth` / `analysisHeight` | The matte's grid. |
| `sourceSignature` | The **pixels**: uri, `sourceStartMs`/`sourceEndMs`, clip width/height, analysis geometry, analysis rotation. |
| `paramsSignature` | The **cut**: strength, softness, expand, hair, decontaminate, brush strokes. |
| `modelId`, `modelVersion`, `engineVersion` | Which on-device model and which refinement version produced it. |
| `state`, `attempts`, `failure`, `processedAtMs` | Honest state: `IDLE`/`PENDING`/`PROCESSING`/`READY`/`UNAVAILABLE` + real failure text for the panel. |

**The signatures deliberately contain no timeline position, no duration and no playhead**
(`ClipCutoutSignature.source`). This is the actual repair: *nothing the user does to where the clip
sits can invalidate the matte.*

They also separate the two halves of the look, which the previous per-frame design conflated:

* `sourceSignature` + `paramsSignature` are **matte** inputs. Change one → reprocess (§2.3).
* `bgUri`, `mode`, colours, fit, zoom, offsets, rotation, opacity, blur are **background** inputs.
  They are computed by the shader from the same mask every frame, so changing them must never
  re-segment. A test asserts both directions (`backgroundSettingsDoNotInvalidateTheMatte`,
  `matteSettingsDoInvalidateTheMatte`).

### 2.2 The stored matte

`ClipCutoutMatte` — a lossless run-length codec (one marker byte, a 4-byte big-endian length, then
`[runIndex][value]` pairs, with a raw fallback when RLE would be larger). A 384×218 matte of a
typical photo is a few hundred bytes. `decode` is total: a truncated blob, an unknown marker, a
length that disagrees with the record, or a run that over/underflows all return `null` — never a
partially filled mask.

`ClipCutoutStore` — files in `filesDir/clip_cutouts/<clipId>-<sourceHash>.cmat`:

* written to a `.tmp` file and renamed into place, so a process death mid-write cannot leave a
  half-written file a later read would trust;
* read back through three checks — byte length, a digest recorded in the project, and a decode
  against the expected pixel count — so a truncated, replaced or foreign file is **detected and
  reprocessed** instead of being composited;
* a small in-memory cache for the decoded bytes, plus `prune` for clips that are gone;
* `initDirectory(path)` + `readMatteIn`/`writeMatteIn`/`pruneIn` are a seam so the *real* file logic
  is exercised by JVM tests instead of being re-implemented with a mock.

### 2.3 The orchestration

`ClipCutoutRunner` — one job per clip, never per frame:

* `ensure()` (preview, never blocks GL) and `ensureBlocking()` (export, deterministic);
* `jobs.putIfAbsent(clip.id, …)` — two frames cannot start two segmentations of the same picture;
* bounded retry: `MAX_ATTEMPTS = 3` with a real backoff `{1500, 4000, 10000}` ms, then the honest
  failure stays on the clip until the panel's Retry re-arms it;
* a record that the project says is `READY` but whose bytes are missing/corrupt is **repaired**,
  not treated as "nothing to cut";
* `onPersist` → `TimelineEngine.setClipCutoutRecord` writes the record onto the clip as **one**
  undoable `BG_REMOVAL` step (not coalesced, so undo cannot skip it).

### 2.4 Applying it: preview and export, one pass, no new shader

`ClipCutoutMasks.placementOf(mvp)` derives the **frame→picture affine from the real per-frame draw
matrix**. `ClipCutoutMasks.readMatteForViewport` walks every destination pixel through that affine
into the stored matte and writes a viewport-space mask (0 outside the picture, so a picture that does
not fill the frame cannot punch a hole in the rest of the composition).

`SubjectCutoutStage.apply(clipCutout = record, clipPlacement = affine)` then enters
`applyClipLevel`, which:

1. resamples and uploads the mask **only when its identity changed** (key =
   `matteFileName|byteLength|magic|maskWxH|placement`), so a static frame costs one string compare;
2. points the slot's mask state at the persistent texture, pins `maskBucket = CLIP_LEVEL_BUCKET`,
   calls the **existing** `cut()` with `propagateMotion = false`, and restores the previous mask
   state in a `finally`;
3. never touches the per-frame mask machinery — `ClipCutoutEngine.isClipLevel` routes still images
   here and videos keep the segmenter (their subject really does move).

The existing shader is reused unchanged, so preview and export stay pixel-identical by construction
(the export passes `deterministicMasks = true` and gets the same `cut()`).

Two correctness bugs were found and fixed **during** this work, both of which would have put the
silhouette on the wrong pixels:

* a rect + "is it mirrored?" flag cannot express a rotated picture, and a sign test on the fit
  conflates a 90° rotation with a mirror — replaced by the exact affine above;
* the fit is *already inside* `mvpMatrix` (`localScaleX = screenFitX * userScaleX`), so passing it to
  the placement as well would apply it twice — the venue is now the quad's own ±1 corners.

`maskShiftUv` returns zero for a clip-level matte: a still picture has no subject motion to
extrapolate, and the preview's motion compensation would otherwise slide the silhouette off the
pixels it was computed for.

### 2.5 Duplicate / split

`ClipCutoutCodec.rehost(record, newClipId)` gives a copy its own `clipId` while keeping the same
immutable matte values (same pixels ⇒ same file, and no shared mutable state — the record is a
`data class` of `val`s). `duplicatedCutoutRecord` (duplicate) and `splitVideoUnchecked` (split at the
playhead) both use it, so splitting a processed still image does not bring the background back at the
split point.

### 2.6 Export

`AsyncFramePipelineEngine` resolves the record with `ensureBlocking` **before** composing a still
frame, using `GpuCompositionRenderer.clipSourceAspectOf` (the same aspect definition as the preview,
so the validity signatures agree). If no record comes back it throws
`ExportPipelineException(…, retryable = true)` naming the real reason —
*"Export stopped instead of writing the original background."* Silently exporting the untouched
picture is not an option.

---

## 3. Files inspected / modified

**New (`app/src/main/java/com/example/engine/ai/cutout/`)**

| File | Contents |
| --- | --- |
| `ClipCutoutRecord.kt` | `CutoutProcessState`, `ClipCutoutRecord`, `ClipCutoutSignature`, `ClipCutoutEngine` |
| `ClipCutoutMatte.kt` | Lossless RLE matte codec with a raw fallback |
| `ClipCutoutStore.kt` | App-managed matte files, digest validation, prune, JVM-testable seam |
| `ClipCutoutCanvas.kt` | Matrix maths (`pictureFitMatrix`, `multiply`, `transform`, `inverseAffine`, `canvasSize`) |
| `ClipCutoutMasks.kt` | Placement affine, viewport resample, brush-space mapping, digests |
| `ClipCutoutCodec.kt` | `v1|` text codec + `rehost` / `matchesClip` / `matchesSource` |
| `ClipCutoutRunner.kt` | Job orchestration, retry/backoff, ensure/ensureBlocking, `readStoredMatte` |

**Modified**

| File | Change |
| --- | --- |
| `domain/model/TimelineModels.kt` | `VideoClip.cutoutClip: String?` |
| `composition/gpu/SubjectCutoutStage.kt` | Clip-level branch, `applyClipLevel`, `ensureClipMask`, `CLIP_LEVEL_BUCKET`, `maskShiftUv` guard, `clipMaskLoader`, slot field split |
| `composition/gpu/GpuCompositionRenderer.kt` | `mainPlacement`, `resolveClipCutout`, `overlayDrawMatrix`, `clipSourceAspectOf` |
| `engine/TimelineEngine.kt` | `setClipCutoutRecord`, `duplicatedCutoutRecord`, duplicate wiring |
| `engine/timeline/TimelineSplitEngine.kt` | Split re-hosts the record |
| `engine/export/AsyncFramePipelineEngine.kt` | Blocking resolve + named export failure |
| `engine/ai/cutout/ClipCutoutRunner` / `StudioViewModel.kt` | Persistence wiring, hydrate + invalidate |
| `engine/TimelineActionManager.kt` | `BG_REMOVAL("Background Removal")` undo label |

**Engines reused, not duplicated:** `SubjectMaskWorker` (+ `MaskDecoding`, `MaskGeometry`,
`segmentTopDown`), `BgRemoveParams`/`BgRemoveCodec`, `SubjectCutoutRegistry`, the single `CUT_FS`
shader and `cut()` pass, `ChromaKeyResolver`/`CompositionLookResolver` rules, `Moshi` timeline
serialization, `TimelineEngine` history, `EglCore`/`GpuCompositionRenderer`.

---

## 4. Tests

### 4.1 Executed in this environment

| Command | Result |
| --- | --- |
| `python3 toolchain/verify/verify_bg_remove_engine.py` | **OK — 580 checks**, 0 failures |

The verifier previously reported **3 failures on the base commit** for stale pattern matches; those
were corrected against the real code, and **119 new checks** were added for this defect. They are not
string greps: §4c–§4f of the script contain an **executable Python port** of
`placementOf`/`readMatteForViewport`/the matte codec and run it. Verified by execution:

* a marker square in the stored matte's top-left lands top-left (not flipped, not transposed) and
  keeps its area;
* a letterboxed picture masks only its own rect — the margins stay transparent;
* a horizontally mirrored picture mirrors its matte and cuts the same *amount*;
* a 90° rotated picture rotates its matte (a picture whose subject is on top shows it on the left);
* a single-axis mirror is detected from the matrix, not guessed from the fit's sign;
* the codec is lossless on zeros, full, disc-shaped and random data, never grows the data, and
  returns `null` for truncated/foreign input.

Contract checks alongside them: the signatures contain no timeline position/duration/playhead; the
background fields do not invalidate and the matte fields do; atomic `.tmp` write + rename; length and
digest validation; `putIfAbsent` job dedupe; the attempt cap and backoff; persistence wiring; the
export's blocking resolve and its refusal to write the original background; exactly one undoable
step; split and duplicate re-hosting.

### 4.2 Written, not executed here (no JDK / Android SDK / GPU)

| File | Covers |
| --- | --- |
| `app/src/test/.../ClipCutoutPersistenceTest.kt` (30 tests) | Signatures ignore position/duration/start and change with pixels; background vs matte settings; record round trip incl. unicode/`|` in failure text; codec losslessness + corruption; placement (full frame, letterbox, mirror, rotation, orientation, degenerate); duplicate/split; `analysisSize`. |
| `app/src/test/.../ClipCutoutCanvasTest.kt` (9 tests) | Fit matrix ↔ NDC conventions, mirroring, degenerate fits, inverse affine, `multiply`, canvas cap, `placementOf` is the inverse of the fit. |
| `app/src/test/.../ClipCutoutStoreTest.kt` (8 tests) | **Real files in a real temp dir**: byte-identical read-back, truncated file rejected, same-length foreign file rejected by digest, missing file, name stability/safety, prune keeps only live clips, publish/forget/epoch, `update` change detection. |
| `app/src/test/.../ClipCutoutRunnerStateTest.kt` (9 tests) | **The defect itself**: the same matte is reused at 0..10 s with exactly **1** segmentation; extend/trim/move ⇒ still 1; background change reuses, matte change reprocesses; replaced picture reprocesses; a real failure is reported and not retried inside the backoff; the cap is honoured; Retry re-arms; a lost file is repaired; a record survives a simulated process restart without re-segmenting. |

The runner test replaces only the two genuine side effects (decode + ML Kit) through an internal
`jobRunner` seam; every other line executed is production code. Nothing is mocked to a passing
result.

### 4.3 The required on-device matrix

`app/src/androidTest/.../ClipCutoutPersistenceDeviceTest.kt` — real EGL context, real
`GpuCompositionRenderer`, real textures, real `glReadPixels`, the **real segmenter** (a device without
a usable model fails via `assumeNoException` instead of passing), the real serializer, and the real
`AsyncFramePipelineEngine.export` with the produced MP4 decoded by `MediaMetadataRetriever`:

| | Test | Assertion |
| --- | --- | --- |
| **A** | `testA_fullDurationAppliesAtEveryPosition` | 0 s / 2 s / 5 s / 9 s of a 10 s clip: subject present, original background replaced by the layer behind it. |
| **B** | `testB_extendingTheClipKeepsTheEffect` | Same clip extended to 20 s: 10 s / 15 s / 19 s all still cut. |
| **C** | `testC_randomScrubbingNeverRevertsToTheOriginalBackground` | 12 deterministic pseudo-random seeks, forwards and backwards. |
| **D** | `testD_continuousPlaybackKeepsItOnEveryFrame` | A 2 s playback pass at 30 fps plus 60 fps frames. |
| **E** | `testE_layersBelowShowThrough` | Control frame (no removal) shows the source background; removed frame shows the layer behind the clip through the transparent pixels. |
| **F** | `testF_saveAndReopenKeepsTheMatteWithoutResegmenting` | `TimelineSerializer.toJson` → wipe every in-memory cache → rebuild the renderer/EGL → frame at 7 s still cut on the first frame. |
| **G** | `testG_exportedFramesMatchThePreview` | Export, decode 0.2 s / 1.5 s / 2.8 s, subject present and the source background absent from the file. |
| **H** | `testH_removalIsOneUndoableStep` | Apply → exactly one history entry; undo removes the stored matte; redo restores it. |
| **I** | `testI_anUntouchedImageIsNotAffected` | Source background fully visible, subject visible, **no** matte created. |

---

## 5. Remaining limitations (honest list)

1. **Not compiled, not run on a device here.** No JDK, no Android SDK, no GPU in this environment.
   What was executed is the verifier and the executable ports of the placement/resample/codec maths;
   what was *not* executed is the Kotlin compile and every test in §4.2/§4.3. Those must be run in
   Android Studio / CI; the device suite is written to fail rather than pass silently when it cannot
   run.
2. **Still images only.** A video's subject genuinely moves, so its per-frame segmenter path is
   unchanged. Extending the same clip-level treatment to videos would need a keyframed matte track,
   which is a different feature.
3. **One matte per (clip, source, cut settings).** Changing strength/softness/expand/hair/
   decontaminate/brush legitimately re-segments once; there is no progressive/dirty-region update.
4. **The matte is not in the project package.** It is app-managed storage (`filesDir`), like decoded
   thumbnails. A project exported to another device restores its clips and re-segments on first
   play/export (the record's signature still matches), rather than shipping the matte bytes.
5. **`prune` runs on the timeline hydrate path**, not on a background schedule; a clip deleted while
   the editor is closed leaves its file until the next open.
6. **3D perspective animation** is linearised by `placementOf` (it reads the matrix's basis vectors),
   so a strongly perspective-animated still would place the matte approximately. Axis-aligned
   placement — fit, crop, zoom, position, rotation, mirror — is exact.
7. **`SubjectCutoutStage` still owns one mask slot per clip**; the clip-level texture is released in
   `releaseSlot`, but a project with hundreds of simultaneously cut still images holds one 1024-px
   mask each until the slots are pruned.

---

## 6. How to verify

```bash
# Static + executable-reference verification (green here)
python3 toolchain/verify/verify_bg_remove_engine.py

# JVM tests (requires a JDK + Android SDK)
./gradlew :app:testDebugUnitTest --tests 'com.example.engine.ai.cutout.*'

# On-device proof matrix (requires a device with the segmentation model)
./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.engine.ai.cutout.ClipCutoutPersistenceDeviceTest
```
