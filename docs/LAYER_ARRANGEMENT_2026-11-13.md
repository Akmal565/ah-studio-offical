# Layers Panel arrangement — audit and implementation

## Architecture audited before editing

- The mounted UI is `components/layers/LayersPanel.kt`, not the older, unmounted
  `timeline/LayersDrawer.kt`. The mounted rows already support selection, dragging,
  visibility and locks. Four arrangement callbacks existed but had no mounted controls.
- `LayerOrdering.buildLayers` grouped rows into fixed type bands. The engine's four
  arrangement helpers could only move within those bands. They rewrote `trackIndex` and
  source-list positions, did not enforce clip/track locks, and even allowed audio reordering.
- Drag applied `moveLayerToPosition` (which recorded history), then
  `endLayerReorderGesture` recorded the same edit again. Drag distance also treated dp as px.
- The actual GPU compositor assigned fixed Z ranges to main media, PIP, procedural effects,
  stickers and text. Changing lanes alone could never support absolute, cross-type ordering.
- `TimelineEvaluator` feeds `ComposedFrame` and `SharedCompositionGraph`; preview and MP4
  export assemble/present through `CompositionRenderGraph` and `GpuCompositionRenderer`.
  However, preview explicitly dropped text/sticker pixels and drew them in Compose ABOVE
  all media, while export drew them on the GPU. Shapes were absent from both frame paths.
- `TimelineActionManager` already provides exact before/after entries. `TimelineSerializer`
  already serializes the Timeline using Moshi's Kotlin adapter, including new defaulted fields.
- Main-video source-list indices also identify transition neighbors. Reordering that list
  would corrupt temporal semantics. Audio source lists are inputs to the existing mix.

## Implementation

### Existing panel preserved

Added one fixed horizontal footer immediately below the scrolling rows: **Front**, **Forward**,
**Backward**, **Back**, with alignment/arrow icons and full accessible action descriptions.
All four remain visible, including empty projects. Disabled for no selection, audio, locked
clip/track, and the applicable top/bottom boundary. Selected rows retain their existing highlight
and now expose selected semantics for accessibility/testing.

The panel's 360 dp maximum width, 94% width fraction, 420 dp maximum height, header, colors,
row contents and 58 dp row height are unchanged. The scrolling list yields space to the footer;
it does not hide the controls. No second panel or layer manager was mounted.

Row taps select the real timeline element, including the new `SelectedTrackElement.Shape`.
Shapes use the existing `TimelineSelection` IDs, select-all, pruning and undo/redo selection path;
there is no panel-local selection. Animation panels explicitly handle shapes without accidentally
editing a selected video. Existing shape split results now retain authoritative tail selection.

### One authoritative order, not a visual-only list

`Timeline.visualLayerOrder` stores clip IDs **back to front**. This replaces the old band-only
reorder primitive; it is not a second ordering list kept alongside an editable UI list.
`LayerOrdering` resolves that field and derives the panel rows in reverse order. It bootstraps
old projects from the compositor's legacy painter order, excludes audio, drops stale/duplicate
IDs, and includes newly inserted visuals. The existing serializer persists this field; absent
fields default to legacy order.

Every toolbar action and drag uses `TimelineEngine.moveLayerToPosition` → `LayerOrdering.move`.
Absolute front/back and single-step movement work across video, PIP/image, sticker, text and
shape types. `trackIndex` remains a timeline lane, not a competing visual Z coordinate.

Reorder changes **only** `visualLayerOrder`. Clip objects, IDs, all source-list positions,
transitions, times, trims, durations, transforms, keyframes, opacity, effects and every audio
mix input remain identical. A locked selected clip or locked selected track is rejected by the
engine, not merely by UI disabling. Other unlocked layers may pass a locked layer without
editing its clip properties.

### Render integration

- Evaluated frames carry the resolved ID order and active shapes. Frame values live in
  `ComposedFrame.kt`; active draw order and O(1) Z ranks are cached per immutable frame and
  reconstructed by `copy()` when an assembly destination changes the active layer set.
- Main media, PIP, text, stickers, shapes and procedural effect native layers obtain their Z
  from that evaluated frame, not hardcoded type bands. AR/body overlays stay attached to their
  main picture. Clip-local grades and post-processing retain their existing effect semantics.
- Both native C++ compositors and the Kotlin GL fallback already sort by Z; they now receive
  the same authoritative ranks. `SharedCompositionGraph` metadata reflects those ranks too.
- Preview now draws text/sticker pixels in the same GPU graph as export. Compose keeps hit
  targets and transform handles, but suppresses duplicate sprites when that graph is active.
- An explicit arrangement (and shape projects) requests the existing GPU preview through its
  existing activation policy. No new renderer or decoder/mixer subsystem was introduced.
- Shapes use a shared canvas rasterizer for preview/export textures and canvas capture, with
  existing keyframe/tracking interpolation and GL texture cache cleanup/context-loss handling.
- Canvas capture also iterates the evaluated visual order rather than separate type loops.
- Audio ordering, mixing, decode priority and timeline playback data are not reordered.

### Drag and history

Dragging still starts only at the existing handle. Row distances are converted with display
density; the drop target now uses the same global visual positions as the toolbar. Updated
callbacks prevent pointer-input closures from retaining stale list/drag state. Cancellation
and panel disposal clear the gesture without applying an accidental drop.

A toolbar move records one exact before/after `TimelineActionManager` entry. During a drag,
intermediate moves do not record entries; ending a changed gesture records one entry. No-op,
locked, audio and boundary operations record nothing. The gesture end no longer publishes a
spurious temporary pre-drag timeline merely to take a history snapshot. Dragging out and back
restores the original persisted representation and records nothing. An unrelated history edit or
undo/redo first finishes a pending reorder, so visibility/lock changes are not duplicated into
its history entry. These engine gesture edge cases have device tests but remain Android-unrun.

Clip locks and broad track locks remain supported. Lane-specific locks now use the existing
track manager's rule through `TimelineTrackLocks`; drag start and toolbar operations share it.
Overlay-only preview source probes no longer return early when the main video list is empty;
hidden media is excluded. Structural timeline edits invalidate the playable-source probe cache,
including media relinks with unchanged clip IDs and generated-layer-only projects.

## Executed verification in this sandbox

- `toolchain/verify/run_layer_logic_tests.sh`: **57 passed, 0 failed, 0 skipped**.
  Compiles the real model, ordering transformation, selection, history manager, frame values,
  preview planner, timeline frame conversion and composition assembler with Kotlin 2.4.21/JRE 21.
  Covers repeated text/sticker types, image/PIP, shapes/main video, all four moves, clip/track/lane
  locks, no-ops, hidden/stale/duplicate IDs, exact clip preservation, unchanged audio inputs,
  exact history states, cached frame-copy ranks, pure-overlay probes and shared assembly order.
  Uses the existing JVM JUnit shim plus opaque master-audio/graphics/transform type stand-ins.
  The GPU boundary stub throws if render is called; no rasterization/animation math is simulated.
  These tests exercise real data/assembly, **not** the Android engine, GLES, Compose, or MP4 pixels.
- `toolchain/verify/run_audio_logic_tests.sh`: **28 passed, 0 failed, 0 skipped** (existing real
  audio math/mix-plan/mixer tests). No audio production sources were changed.
- The broader existing `run_logic_tests.sh` was also attempted, but did not compile: its source
  list lacks the master-audio configuration and JUnit RunWith/Robolectric dependencies used by
  its caption tests. That runner is not claimed as passing and was not modified.
- Existing source-contract verifiers: render contract **52/52**, shader parity **55/55**,
  export orientation **132/132**, look model **50/50**, black-frame recovery **60/60**.
- Workflow-shell verifier: **397/399**. The two workflow failures were already documented in
  `LAYERS_TOOL_IMPLEMENTATION_2026-11-12.md`; no workflows were changed here.
- `git diff --check`: clean.

## Android verification added, NOT executed here

- `LayerArrangementInstrumentedTest`: actual engine four-operation/history integration,
  grouped drag undo, locks/audio/no-op history, shape visibility/lock, project save/load.
- `LayersArrangementPanelTest`: real panel + engine; all four footer actions, selected-row
  semantics, boundary/lock disabling, visibility, density-correct drag and empty panel.
- `LayerOrderRenderParityTest`: real EGL preview GPU output versus decoded H.264 MP4 output
  through `AsyncFramePipelineEngine`. Exercises all four operations on main video, image,
  text, sticker and shape layers in a mixed project containing multiple texts/stickers.
  Compares pixels with codec tolerance and asserts blue foreground shape occlusion.

Attempted `bash gradlew :app:compileDebugKotlin --no-daemon`; it failed **before compilation**
at the Gradle 9.3.1 download (`SSLHandshakeException` from `services.gradle.org`). No Android
SDK, emulator or adb is available. Therefore the changed Android/Compose/GLES integration and
instrumentation tests are **not compiler/device verified in this environment**, and successful
MP4 parity is not claimed from the source checks above.

On an Android-capable environment, run:

```sh
bash gradlew :app:assembleDebug :app:assembleDebugAndroidTest
bash gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.engine.layers.LayerArrangementInstrumentedTest,com.example.ui.layers.LayersArrangementPanelTest,com.example.engine.layers.LayerOrderRenderParityTest
```

Also smoke-test the mounted editor on a phone-sized device: open the panel, scroll a long layer
list, select every visual type (including shapes), use each footer control, drag, undo/redo,
and compare preview with an exported MP4. Exercise GPU takeover from the ordinary player path,
paused edits and playback. Existing GPU-decode failure and synthetic-template fallback paths
remain existing platform limitations; they must not be mistaken for a verified GPU parity run.
