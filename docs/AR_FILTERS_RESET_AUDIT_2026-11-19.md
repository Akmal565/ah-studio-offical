# AR Face Filters — Reset Button Audit (2026-11-19)

## Scope

User report: "In AR face filters, when a preset is selected, then the user clicks the Reset button in the AR face filters panel, it doesn't reset — the AR filter is selected but cannot be removed from the video."

Two independent Explore agents audited (a) the full UI → ViewModel → TimelineEngine → ArOverlayRegistry → compositor pipeline, and (b) the ArOverlayStage GPU rendering and cache behavior.

## Topology (verified)

A skin-preset selection + Reset flow:

1. **Tap a filter card** (`ArEffectSelectorPanel.kt:238-248`):
   - `viewModel.selectArFilter(item)` (UI state: `_activeArFilter.value = item`, sliders reset to defaults)
   - `viewModel.applyArFilterToTimeline()` → `commitArOverlay(clip.id, params)`:
     - `_arApplied.value[clip.id] = stored`
     - `ArOverlayRegistry.update(_arApplied.value)` (in-memory render mirror)
     - `timelineEngine.setClipArOverlay(clipId, json)` (writes `clip.arOverlay` field)
     - `engineController.invalidateClip(clipId)` (cache eviction)

2. **Tap the "Reset" button** (`ArEffectSelectorPanel.kt:92-103`):
   ```kotlin
   TextButton(
       onClick = {
           viewModel.selectArFilter(null)         // L94 — only clears _activeArFilter
           viewModel.setShowFaceMeshGrid(false)   // L95 — only clears _showFaceMeshGrid
       },
       ...
   )
   ```
   - `selectArFilter(null)` (`StudioViewModel.kt:5807-5819`): sets `_activeArFilter.value = null` and `_arStatusMessage.value = null`. The `if (filter != null) { ... }` block is skipped.
   - **Neither call touches `_arApplied`, `ArOverlayRegistry`, or the timeline JSON.**

3. **The filter stays attached:**
   - `_arApplied[clip.id]` still holds the params.
   - `ArOverlayRegistry.paramsFor(clip.id)` still returns the params (`ArOverlayRegistry.kt:38`).
   - The clip's `arOverlay` JSON in the timeline still holds the encoded params.
   - `ArOverlayStage.render` (`ArOverlayStage.kt:68`) reads `ArOverlayRegistry.paramsFor(clip.id)` → returns non-null → the AR overlay IS rendered on every frame.

4. **The "Remove from Clip" button is now unreachable:**
   - `ArEffectSelectorPanel.kt:356`: `AnimatedVisibility(visible = activeArFilter != null)` — collapses when `_activeArFilter == null` (after Reset).
   - The "Remove from Clip" button at L444-452 (which DOES call `removeArFilterFromClip()`) is hidden once `_activeArFilter` is null.
   - So the user can't remove the filter through the panel UI anymore.

## Findings

### B1 (CRITICAL — root cause of user report) Reset button clears UI state but not the timeline/registry

**Files:**
- `ArEffectSelectorPanel.kt:92-103` — Reset button onClick only calls `selectArFilter(null)` + `setShowFaceMeshGrid(false)`.
- `StudioViewModel.kt:5807-5819` — `selectArFilter(null)` only touches `_activeArFilter` and `_arStatusMessage`. No call to `removeArFilterFromClip()`.
- `StudioViewModel.kt:5873-5878` — `removeArFilterFromClip()` is the only path that actually clears the timeline's `arOverlay` field, `_arApplied`, and `ArOverlayRegistry`.
- `ArOverlayStage.kt:68` — `val params = ArOverlayRegistry.paramsFor(clip.id) ?: return 0`. The compositor keeps drawing the filter because the registry still has the params.

**Symptom (matches user report):** After Reset, the panel shows no filter selected, but the GL compositor keeps drawing the filter on every frame. The user has no way to remove the filter through the panel UI (the "Remove from Clip" button is hidden once `_activeArFilter` is null).

**Fix:** Add an `else` branch to `selectArFilter(filter)` that calls `removeArFilterFromClip()` when the filter is null. This fixes BOTH call sites:
- The Reset button (L94): `selectArFilter(null)` → `removeArFilterFromClip()` runs.
- The tap-to-deselect card path (L240): `selectArFilter(null)` → `removeArFilterFromClip()` runs.

`removeArFilterFromClip()` is a safe no-op when no clip is selected or the filter is not applied (L5874-5875 early returns), so adding it to the else branch is safe for both call sites.

### B2 (MEDIUM) Opacity slider is not reset on filter selection — stale value leaks to next filter

**Files:**
- `StudioViewModel.kt:5810-5815` — `selectArFilter(filter)` resets `_arFilterScale` (L5811) and `_arFilterOffsetY` (L5812) to the filter's defaults, but does NOT reset `_arFilterOpacity`.
- `ArFilterModels.kt:14-27` — `ArFilterItem` has `defaultScale` and `defaultOffsetY` but no `defaultOpacity`.

**Symptom:** Pick Filter A, lower the Opacity slider to 0.5, click Reset, then pick Filter B. Filter B is applied with opacity 0.5, not its default 1.0.

**Fix:** Add `_arFilterOpacity.value = 1.0f` to the non-null branch of `selectArFilter(filter)`.

### B3 (MEDIUM) `commitArOverlay` doesn't call `playbackEngine.repaintPausedPreview()` — inconsistent with siblings

**Files:**
- `StudioViewModel.kt:5850-5859` — `commitArOverlay` ends with `runCatching { engineController.invalidateClip(clipId) }` but does NOT call `playbackEngine.repaintPausedPreview()`.
- Compare with `StudioViewModel.kt:3437` (`onPoseDetected` → `invalidateClip` + `repaintPausedPreview`), `L3726` (`onMaskReady` → same), `L3745` (`hydrateBodyReshape` → same).
- `VideoPlaybackEngine.kt:319-326` documents the pattern: "the historical nudge (`engineController.invalidateClip`) only evicts caches — without this `requestRender` the freshly landed effect data was never shown until the user played or seeked."

**Symptom:** The StateFlow emit chain (via `setClipArOverlay` → `collectLatest` → `playbackEngine.updateTimeline` → `refreshCompositorMode` + `applyActiveLookToPlayers` → `compositor?.requestRender()`) covers the EDITOR-screen case, but if the call ever fires off-screen or the timeline short-circuits, no re-render is triggered. Adding `repaintPausedPreview()` is defensive consistency.

**Fix:** Append `runCatching { playbackEngine.repaintPausedPreview() }` after `engineController.invalidateClip(clipId)` in `commitArOverlay`.

## Fixes shipped with this audit

1. **Fix B1 (CRITICAL, root cause)** — `StudioViewModel.selectArFilter(filter)`:
   - Non-null branch: add `_arFilterOpacity.value = 1.0f` (fixes B2 opacity leak).
   - Null branch (new): call `removeArFilterFromClip()` + reset all three sliders to defaults. This is reached by BOTH the Reset button AND the tap-to-deselect card path. `removeArFilterFromClip()` is a safe no-op when no clip is selected or the filter is not applied (early returns at L5874-5875).

2. **Fix B3 (MEDIUM)** — `StudioViewModel.commitArOverlay(clipId, params)`:
   - After `engineController.invalidateClip(clipId)`, add `runCatching { playbackEngine.repaintPausedPreview() }`. Matches the existing pattern at L3437/L3726/L3745 and covers the off-screen / short-circuit edge cases.

3. **Regression test** — `ArFilterResetPipelineTest` verifies:
   - `ArOverlayCodec.encode(null)` returns null and `decode(null)` returns null (round-trip).
   - `ArOverlayCodec.encode(ArOverlayParams("foo", 1f, 0f, 1f))` returns non-null and round-trips.
   - After `selectArFilter(null)` with an applied filter, `ArOverlayRegistry.paramsFor(clipId)` returns null (verified by the chain: `removeArFilterFromClip` → `commitArOverlay(clip.id, null)` → `ArOverlayRegistry.update(_arApplied.value)` with the clip removed).

## Verification

The GPU side (`ArOverlayStage`) is verified correct: it returns 0 (no overlay texture) when `ArOverlayRegistry.paramsFor(clipId)` is null (`ArOverlayStage.kt:68`), and `GpuCompositionRenderer` only adds the AR layer when `arTexId > 0` (`GpuCompositionRenderer.kt:877`). There is no per-clip AR texture cache — the `artCache` is keyed by filter+size+opacity+colors, not by clip id, so `invalidateClip` doesn't need to touch it.

The compositor transition is verified correct: when the AR overlay was the only effect, removing it makes `PreviewCoveragePolicy.requiresComposition` return false → `exitCompositorMode` runs → the player path restores and presents the original frame.

All 15 Python verifiers continue to pass. Kotlin compile + JVM tests must run in CI.
