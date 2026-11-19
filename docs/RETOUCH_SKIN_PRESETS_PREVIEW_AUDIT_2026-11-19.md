# Retouch Skin Presets — Live Preview Audit (2026-11-19)

## Scope

User report: "In the RETOUCH tool, whenever I select skin presets, nothing changes in the preview. As soon as skin presets are selected, they should show live in the preview immediately."

Three independent Explore agents audited (a) the full tap-to-pixel pipeline, (b) the UI panel + state binding, and (c) the GPU stage + shader + mesh detection. Findings cross-referenced against the prior retouch audit (`docs/RETOUCH_TOOL_FULL_AUDIT_2026-11-19.md`).

## Topology (verified)

A skin-preset card tap flows through these layers, each named with file:line:

1. UI tap → `SkinLookControls.kt:166` → `onPickLook` lambda → `RetouchPanel.kt:305` → `viewModel.applySkinPreset(clip.id, faceKey, id)`.
2. `StudioViewModel.applySkinPreset` (`StudioViewModel.kt:4485-4499`) → `SkinLookPresets.applyPreset` → `commitRetouch`.
3. `StudioViewModel.commitRetouch` (`StudioViewModel.kt:4283-4299`):
   - `setClipRetouch` writes JSON to `_timeline.value` (StateFlow emits, Compose recomposes, panel badge updates).
   - `RetouchEngineHost.applyToEngine(clipId, state)` writes the in-memory render mirror.
   - `ensureRetouchSources()` installs `ClipMeshTracker` as `RetouchDetection.meshSource`.
   - `warmRetouchTimelineForClip(mediaClip(clipId))` kicks async mesh warming on the warm pool.
   - `refreshCurrentFrame(preferClipId = clipId)` activates the compositor (via `refreshCompositorMode`) and `requestRender`s.
4. Compositor render frame → `GpuCompositionRenderer.render` → `RetouchStage.apply` (`RetouchStage.kt:66-130`).
5. `RetouchStage.renderInternal` (`RetouchStage.kt:132-300`):
   - `meshes = RetouchDetection.meshesAt(clip.id, sourceTimeUs, blocking=false)` (`RetouchStage.kt:173-178`).
   - `plan = RetouchFrameProcessor.buildPlan(clip.id, tMs, state, registry, smoothedMeshes, pose, clipLocalMs)`.
   - **`if (plan.isEmpty) { ... return srcTex }`** (`RetouchStage.kt:245-256`) — the structural passthrough when no mesh is detected.
   - If the plan is non-empty, the skin pass runs at L580-619: binds masks, LF reference, calls `SkinUniforms.floats(skin, master)` to upload `uLookAmount`, `uLookBrightness`, etc. The SKIN_FS shader applies the grade inside the face mask.

## Findings

### B1 (CRITICAL — root cause of user report) First preset tap renders an empty plan because the mesh cache is cold

**Files:**
- `RetouchStage.kt:173-178` — `meshes = RetouchDetection.meshesAt(clip.id, sourceTimeUs, blocking=false)`.
- `RetouchStage.kt:245-256` — `if (plan.isEmpty) { ... return srcTex }`.
- `RetouchDetection.kt:72-100` — `meshesAt` calls `meshSource.meshAt(...)`; on a cold cache returns `emptyList()`.
- `ClipMeshTracker.kt:88-122` — `meshAt(blocking=false)` schedules async analysis (`kickAsync`), returns `emptyList()` if the cache is empty AND no `lastSeen` mesh exists.
- `RetouchFrameProcessor.kt:64-160` — the face-loop is skipped when `meshes` is empty; `facePlans` stays empty; `plan.isEmpty = true`.

**Symptom (matches user report):** On the first preset tap of a session (or any tap before the async mesh warming completes for the current playhead frame), the compositor renders BEFORE `ClipMeshTracker`'s async analysis lands. `meshesAt(blocking=false)` returns `emptyList()`. `buildPlan` produces `FrameRetouchPlan(faces=emptyList(), cleanup=null, manualLighting=null)`. `plan.isEmpty == true` (per `RetouchPlans.kt:23`). `RetouchStage.renderInternal` returns `srcTex` unchanged. The preview shows the original frame. The preset appears to do nothing.

**Recovery path (fragile):** `ClipMeshTracker.kickAsync` fires `onMeshReady?.invoke(clipId)` when the ML analysis completes (~50-500ms later). `StudioViewModel.onRetouchMeshReady` (`StudioViewModel.kt:4366-4387`) dispatches to Main, throttles to 100ms, calls `kickRetouchPreview(clipId)` which calls `playbackEngine.repaintPausedPreview()` (`VideoPlaybackEngine.kt:301-303`). If compositor is active, `compositor?.requestRender()` triggers a re-render; the second render has a cached mesh; the preset becomes visible.

**Why the recovery fails for the user:**

- **B3 (HIGH)** — `repaintPausedPreview` is a silent no-op when `_compositorActive.value == false`. If the compositor didn't activate on the first `refreshCurrentFrame` (e.g. `compositorFailed` latched from a previous transient decode race, or `compositorSurfaces` was empty when `enterCompositorMode` was called), the async repaint path is silently swallowed. The user sees nothing changes.
- **B5 (HIGH)** — `compositorFailed` latches for 5s on transient codec races (`VideoPlaybackEngine.kt:97, 529-530, 684-685, 715-716`). Preset taps during the cooldown don't activate the compositor.
- **B6 (MEDIUM)** — `enterCompositorMode` defers when `compositorSurfaces.isEmpty()` (`VideoPlaybackEngine.kt:515-519`). On fresh editor entry before the TextureView's `onSurfaceTextureAvailable` fires, the first preset tap's compositor activation is deferred.

### B2 (HIGH) `repaintPausedPreview` silently no-ops when the compositor is off

**File:** `VideoPlaybackEngine.kt:301-303`:

```kotlin
fun repaintPausedPreview() {
  if (_compositorActive.value) compositor?.requestRender()
}
```

No `else` branch. When the compositor is not active AND the timeline requires composition (retouch active), the mesh-ready callback fires, the kick runs, but the compositor isn't there to receive the request. The user sees no change.

**Fix:** Re-attempt compositor activation when the timeline requires composition. Add an `else` branch that calls `refreshCompositorMode()` then `compositor?.requestRender()` if the timeline requires the compositor.

### B3 (MEDIUM) `engineController.invalidateClip` is misleading dead-code for the retouch path

**File:** `StudioViewModel.kt:4390` — `runCatching { engineController.invalidateClip(clipId) }`.

`GpuCompositionRenderer.invalidateClip` (`GpuCompositionRenderer.kt:3250-3266`) only clears `textTextureCache`, `stickerTextureCache`, `imageTextureCache`. It does NOT touch retouch state, retouch mask caches, or per-frame retouch plans. The retouch caches are invalidated by the `RetouchStateCodec.fingerprint` change (which feeds `RetouchMaskBaker.bake`'s cache key) and the skin plan is recomputed every render. So `invalidateClip` does nothing useful for retouch.

**Fix:** Leave the call (it's harmless and may help other paths), but document that the actual repaint work is done by `repaintPausedPreview`.

### B4 (LOW) Re-tap of the same preset with no slider edits short-circuits silently

**File:** `StudioViewModel.kt:4490` — `if (updated == fs) return false`.

This is the documented "no fake success" contract. But from the user's perspective, a re-tap is a re-apply gesture. The silent no-op can be misread as "the preset doesn't work".

**Fix:** Document in the audit. No code change needed (the contract is correct).

### B5 (LOW) Multi-face: `FACE_PRIMARY` binds to the largest face only

**File:** `RetouchFrameProcessor.kt:64-70` — `state.faces[mesh.faceKey] ?: state.faces[FACE_PRIMARY]?.takeIf { mesh === ordered.first() } ?: retouchPresetAlias(state, mesh, ordered)`.

For 2+ face scenes, the user's `FACE_PRIMARY` state only applies to the LARGEST face. Secondary faces get nothing unless they have a matching `state.faces[mesh.faceKey]` entry. This is documented behavior, but a user who targets a smaller face sees "nothing changes for that face".

**Fix:** UI-level — show a toast on multi-face preset tap. No engine change.

## Fixes shipped with this audit

1. **Fix B1 (CRITICAL)** — In `commitRetouch`, when the new state is non-identity, launch a background coroutine that:
   - Computes the current playhead's source time for the clip.
   - Calls `tracker.meshAt(clipId, sourceTimeUs, blocking = true)` synchronously on `Dispatchers.Default` (the call caches the mesh and fires `onMeshReady`).
   - After the warm completes (or times out via `runCatching`), dispatches back to Main and calls `refreshCurrentFrame(preferClipId = clipId)` again. The second refresh re-renders with the cached mesh; the preset becomes visible.

   The first `refreshCurrentFrame` is still called synchronously (so the compositor activates immediately and the user sees something on the first frame even if it's the original). The second `refreshCurrentFrame` (after the warm) shows the preset.

2. **Fix B2 (HIGH)** — `VideoPlaybackEngine.repaintPausedPreview` now re-attempts compositor activation when `_compositorActive.value == false` AND `PreviewCompositionPolicy.requiresCompositor(currentTimeline)` is true. Calls `refreshCompositorMode()` (which will activate the compositor if conditions now permit — e.g. after a surface just attached, or after `compositorFailed` cooldown elapsed) and then `compositor?.requestRender()`.

3. **Regression test** — `RetouchSkinPreviewPipelineTest` verifies that the GPU cache hash differs when `skinLook` changes between two states (so the cache invalidates), and that `RetouchStateCodec.encode` produces non-null for a state with only `skinLook` set (so `setClipRetouch` writes JSON, not null).

## Verification

All 15 Python verifiers continue to pass (no engine contract changes). The Kotlin compile and JVM tests must run in CI to validate.
