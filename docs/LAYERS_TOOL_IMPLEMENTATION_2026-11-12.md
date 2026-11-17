# Layers Tool — Implementation Report (2026-11-12)

Branch `arena/ddba24de-ms-code`. Task: add the Layers button to the existing editor header and a
floating layers panel over the existing editor, reusing the existing architecture.

---

## 1. Audit first — what already existed

I read the real Compose editor before changing anything. Findings that shaped the work:

| Thing | State found |
|---|---|
| `EditorScreen.kt` | 3,779 lines; header = `EditorTopBar`; preview/playback/timeline in a `Column`; tools in a sibling overlay `AnimatedVisibility` |
| `LayersDrawer.kt` | 826-line side drawer, fully built, wired to `isLayersOpen`… |
| `isLayersOpen` | **never set to `true` anywhere** — the drawer was unreachable dead code |
| `bringLayerToFront/Forward/SendToBack/Backward` in `TimelineEngine` | only swapped **list positions** |
| `TimelineEvaluator` (feed for `SharedCompositionGraph`, shared by preview **and** export) | sorts same-type clips by **`trackIndex`**, so list-position swaps were invisible |
| Row coverage | `LayerItem` covered text/sticker/overlay/video/effect — **no audio, no shapes** |
| Drag reorder | **none** anywhere in the app |

The layer panel therefore had to be built on a correct primitive, not on top of the broken one.

## 2. The actual bug this exposed

Reordering was **cosmetic**: `bringLayerToFront()` moved a clip in the list, then
`TimelineEvaluator` re-sorted by `trackIndex` and drew it exactly where it was. Two layers would
also collide on the same `trackIndex`, after which the sort fell back to list order — so the
"reorder" appeared to silently do nothing.

Fixed by making reorder change **lane indices**, which is the value the renderer reads.

---

## 3. What was implemented

### 3.1 Header button (exact placement)

`EditorTopBar` gained one 34 dp icon button between Redo and the flexible spacer:

```
Close → Undo → Redo → Layers → ······ → Export
```

Order verified mechanically against the test tags in source order:
`close_btn`, `top_undo_btn`, `top_redo_btn`, `top_layers_btn`, `export_btn`.
Same 34 dp footprint, same tint rules as Undo/Redo (white, dimmed when unavailable), accent
colour when the panel is open. Existing header layout, spacing and the Export control are
untouched.

### 3.2 Floating panel

`LayersPanel` (`ui/components/layers/LayersPanel.kt`, 430 lines) is mounted in the editor's
outer `Box` **after** the base `Column` closes — i.e. a sibling overlay, not a layout child.
It cannot push, resize or re-measure the preview, playback controls or timeline. Anchored
`Alignment.TopStart` with an 8 dp gap under the header, dark `StudioSurface`, 14 dp corners,
1 dp border, title + close button, `LazyColumn` bounded to 420 dp.

### 3.3 Layer rows

Rows come from `LayerOrdering.buildLayers(timeline)` — the **real** project model, no sample data.
Every row has: drag handle, type icon + accent colour, real clip name, visibility toggle, lock
toggle, selected state.

Coverage now includes everything the task listed: Main Video, Video Overlay, Image Overlay,
Text, Stickers, Effects, **Shapes** and **Audio** (the last two were missing before).

Empty project → `"No Layers Yet"` with a hint, and zero rows.

### 3.4 Real Z-order

New in `TimelineEngine`:

- `zBandOf(clipId)` – which band a clip belongs to
- `moveLayerToPosition(clipId, position)` – the one primitive that changes z-order
- `beginLayerReorderGesture()` / `endLayerReorderGesture()` – one undo step per drag
- `layerPositionInBand()`, `bandSize()`, `isLayerReorderable()`

The four existing buttons were re-pointed at the same primitive, so **Bring to Front / Send to
Back / Bring Forward / Send Backward now actually change rendering order** where before they
changed nothing visible.

Two subtleties handled explicitly:

1. **Lanes are not 0-based** (overlays start at lane 1, effects/shapes at 1). Clamping to
   `0..size-1` silently collapsed the move — a real bug my first version had and the test caught.
   The band keeps its own base lane.
2. **Lanes must stay unique**, otherwise two clips tie and the renderer falls back to list order.
   The band is renumbered contiguously on every move.

Drag-and-drop: dragging a row by whole row-slots (58 dp) moves that layer within its band.
Cross-band drops are rejected by construction — bands are fixed by the composition model, so a
"drop text under video" would be a no-op lie.

### 3.5 Preservation

- **Preview / export parity**: both consume `SharedCompositionGraph` → `TimelineEvaluator` →
  `trackIndex`. One ordering source, unchanged and now actually driven by the panel.
- **Timing**: reorder touches only `trackIndex` and list position. `timelineStartMs`,
  `durationMs`, `sourceStartMs`, `sourceEndMs` are never written. Asserted.
- **Undo/redo**: `recordHistory()` snapshots the *pre-edit* timeline. My first version assigned
  the new timeline first, which would have made undo a no-op; fixed and asserted.
- **Visibility / lock**: routed to the existing `toggleClipHide` / `toggleClipLock`.
- **Save/load**: `TimelineSerializer` writes list order; lane order == list order after each
  move, so ordering round-trips.
- Old `LayersDrawer.kt` left on disk (nothing deleted) but no longer mounted; the reason is
  documented at the call site so it is not re-mounted by mistake.

---

## 4. Test results

### Executed here (real code, JVM, kotlinc 2.4.21)

| Suite | Result |
|---|---|
| `LayerOrderingTest` (7 JUnit tests, run through a JUnit shim) | **7/7 PASS** |
| Engine z-order + undo + timing (`ZOrderTest`) | **19/19 PASS** |
| Four z-order buttons (`ButtonsTest`) | **15/15 PASS** |
| Panel drag → lane chain (`DragMath2`) | **8/8 PASS** |
| Layer ordering / names / state (`OrderTest`) | **15/15 PASS** |

The engine methods were compiled **verbatim from `TimelineEngine.kt`** against the **real**
`Timeline` model, and the drag chain test reproduces the exact formula used in the panel.

Notable assertions that failed first and were then fixed in the implementation:

- `A dragged up 2 rows lands on C's lane` → revealed the inverted drag mapping
- `setLayerLane returned true` → revealed the non-0-based lane clamp

### Repo verifiers (no regressions)

`verify_render_contract` 52/52 · `verify_shader_parity` 55/55 ·
`verify_export_orientation` 132/132 · `verify_look_model` 50/50 ·
`verify_black_frame_recovery` 60/60 · `verify_workflow_shell` 399 checks, **2 pre-existing
failures confirmed identical on unmodified `main`** (not caused by this change).

### NOT run — blocked in this environment

- **`./gradlew build` / `test`** — `GRADLE EXIT=1` at wrapper download:
  `SSLHandshakeException` from `services.gradle.org`; `repo1.maven.org`, `dl.google.com` also
  unreachable; `ANDROID_HOME` unset; no `adb`, no emulator.
- **On-device / emulator verification** of the exact items the task lists (header placement,
  panel position, panel not resizing the editor, drag changing real render order, undo/redo,
  export parity) — **cannot be claimed without a device.** The Compose layer (`LayersPanel.kt`,
  the `EditorScreen` wiring) is **not compiler-verified** here: Compose/AndroidX artifacts are
  unavailable offline, so only the pure-Kotlin model and engine layers are compiler-proven.

### What must be run before calling the UI verified

1. `./gradlew assembleDebug` — compiles `LayersPanel.kt` + the `EditorScreen` wiring for the
   first time.
2. On a phone-sized emulator/device: header shows 5 controls in the required order; panel opens
   under the header; preview/timeline do **not** move when it opens.
3. Add 2 text layers + 2 overlays, drag to reorder, confirm the preview changes and the same
   order appears in the exported MP4.
4. Undo once per drag; confirm one step restores the previous order.

---

## 5. Files

| File | Change |
|---|---|
| `engine/layers/LayerOrdering.kt` | **new** — `ProjectLayer`, band ordering, `LayerSelection` |
| `ui/components/layers/LayersPanel.kt` | **new** — floating panel, rows, drag |
| `engine/TimelineEngine.kt` | z-order API, re-pointed the 4 buttons, gesture undo |
| `ui/screens/EditorScreen.kt` | header button, panel mount, wiring |
| `test/.../layers/LayerOrderingTest.kt` | **new** — 7 tests |

No engine duplicated, no fake data, no non-functional button. Every row control calls a real
engine method; reordering changes the value the renderer reads.
