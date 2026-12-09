# Crop Tool Audit and Correction

## Baseline audit (completed before implementation changes)

### Root cause and incorrect routing

- The editor's visible Crop entry point is the `FuturisticNavItemData` with `id = "crop"` in `app/src/main/java/com/example/ui/screens/EditorScreen.kt` (the main editor toolbar, `tool_crop_btn`). Its selected state compares against `EditorToolbarTab.TRIM`, and its click handler calls `setActiveToolbarTab(EditorToolbarTab.TRIM)`.
- `EditorScreen.kt` maps `EditorToolbarTab.TRIM` directly to `VideoTrimmingToolPanel`. That panel is the complete Media3 In/Out workflow, so the Crop button necessarily mounts trimming controls.
- The shared-tab enum had `TRIM` but no `CROP`; the tool registry did map `TOOL_TRIM` to the trim panel, but there was no `TOOL_CROP` mapping or crop panel. `EditorToolsRepository` does not register the Crop toolbar button because that button is hard-coded in `EditorScreen.kt`.
- The actual independent trim feature is `app/src/main/java/com/example/ui/components/trim/VideoTrimmingToolPanel.kt` plus the trim preview/apply methods in `StudioViewModel.kt` and `VideoPlaybackEngine.kt`. It edits source/timeline In/Out ranges and plays a clipped Media3 item. It must remain untouched as a separate feature.

### Existing crop-related scaffolding and why it was not functional

- `VideoClip.crop: CropSettings?` already exists in `domain/model/TimelineModels.kt`; Moshi reflection in `TimelineSerializer.kt` serializes the timeline data class, so this optional field is project-persistent without a schema migration.
- `domain/model/CropSettings.kt` contains normalized insets, aspect presets, and crop geometry math. `engine/crop/CropDraftRegistry.kt` contains a per-clip live-draft store and `resolvedCropOf`.
- This is orphaned scaffolding: outside those two crop files and the resolution unit test, production code did not read `VideoClip.crop`, publish a crop draft, write a committed crop, or route crop gestures to history. `TimelineEngine` had no crop-commit API.
- `VideoClip.cropScale`, `cropOffsetX`, and `cropOffsetY` are already used by the existing transform/zoom pipeline. They are not a crop rectangle and must not be overloaded; crop insets need their own model field.

### Preview, timeline, persistence, and export trace

1. `EditorScreen.VideoPreviewSurface` evaluates the shared `TimelineEvaluator`. For projects that need GPU composition, `VideoPlaybackEngine` activates `PreviewCompositor`, which uses `CompositionRenderGraph` and `GpuCompositionRenderer`; otherwise the preview is a direct Media3 `TextureView`, Coil image, or synthetic fallback.
2. Before correction, `PreviewCompositionPolicy` did not consider crop data or crop drafts. In GPU composition, `GpuCompositionRenderer.processMainVideoTo2D` and `overlayDrawMatrix` used the legacy zoom/pan (`cropScale`/offset), rotation, flip, and keyframes only. Neither read `VideoClip.crop` or `resolvedCropOf`.
3. Export's `AsyncFramePipelineEngine` evaluates the timeline and calls the same `CompositionRenderGraph.present` / `GpuCompositionRenderer` path, so export also ignored the new crop model. Transition sides are rendered through `processMainVideoTo2D`; overlays have a separate matrix path.
4. The canvas fallback in `VideoCompositionEngine.renderFrame` likewise rendered the whole bitmap and honored transform zoom/pan/rotation/flip, not the new crop insets.
5. Timeline history stores full immutable timeline snapshots, so a dedicated per-clip crop commit can be undoable without touching trim ranges. Moshi project serialization already carries the `crop` property; save/reopen still needs verification after the commit path is wired.

### Shared components and isolation boundary

- Crop and Trim share the editor toolbar state machine and the editor's source preview, but their editing engines are distinct. Crop uses per-clip normalized spatial bounds and shared preview/export render transforms. Trim uses source-time bounds and Media3 clipping.
- The correction must add a distinct `CROP` route/panel and crop-specific timeline history. It must not call `previewClipTrim`, `applyClipTrim`, `resetClipTrim`, `stepTrimFrame`, or mutate `sourceStartMs`, `sourceEndMs`, `durationMs`, or timeline In/Out points.
- The GPU compositor is the production preview/export renderer; the crop operation must be applied in the same per-layer transform path for still images, main video, overlay clips, and transition sources. The direct player/image preview fallback also needs a crop-aware presentation or a safe route to the compositor to avoid preview/export divergence.

## Correction implementation and verification

### Wired implementation

- Added a distinct `EditorToolbarTab.CROP`, `TOOL_CROP` mapping/registration, Crop panel route, and main-toolbar selection state. `TOOL_TRIM` still maps to `EditorToolbarTab.TRIM`; the independent “Trim Tool” tile and `VideoTrimmingToolPanel` remain unchanged.
- Added a per-clip crop panel with source-frame gestures, aspect presets, rotation, independent crop flips, Fit/Fill, Original, Apply, and cancel-on-close/switch. The thumbnail request now matches the source aspect so its preview is not pre-cropped to the thumbnail manager's old 3:2 default; the crop preview rotates/flips the source beneath the fixed crop window.
- Added explicit crop draft, apply, cancel, and lifecycle cleanup paths. Apply records `CROP_EDIT` as one timeline history step and changes only `VideoClip.crop`; the crop UI does not call Trim preview/apply/reset/step methods or assign source/timeline In/Out fields.
- Added a shared crop transform resolver and connected committed crops/live drafts to the GPU main-clip and overlay matrices, including the transition-before/after source render path. The Canvas renderer and the direct Compose player/image fallback also read crop transforms. Committed crop data activates the compositor when needed; drafts are preview-only and the export presentation explicitly excludes them.
- Added regression tests for Crop/Trim route separation, edit geometry/render transforms, preview policy, one-step undo/redo and unchanged timing, overlay/lock behavior, no-op Original, and timeline crop serialization.
- Follow-up renderer fix: cropped layers mask the source quad to the selected inset rectangle, while cropped overlays also clip the transformed output to their crop-free PIP frame. The two bounds are separate: FIT can leave canvas-visible gaps inside the PIP, so clipping only to the PIP frame would still expose unselected source pixels there. The Kotlin GPU compositor applies both masks; cropped overlays bypass native composition until it supports the same per-layer contract. The Canvas fallback clips the transformed bitmap to both the selected-source polygon and the original frame. The shared crop transform now recenters an off-centre window after crop rotation/mirroring.
- Added a Robolectric Canvas pixel regression and a real-GLES instrumentation test for FIT/FILL that assert the selected source stays visible, FIT gaps reveal the project canvas rather than unselected pixels, FILL covers the target, and transformed pixels do not spill beyond the overlay frame.

### Verification performed

- `git diff --check` passes.
- Tree-sitter Kotlin parsing reports no syntax/missing-token nodes in the changed renderer, shader, Canvas, bridge, crop-transform, and regression-test files. `StudioViewModel.kt` retains the same five parser-error regions as the branch base (the file's unsupported syntax for this grammar); Tree-sitter is not a Kotlin compiler.
- Kotlin compilation, Gradle tests, Android runtime checks, and preview/export visual comparisons remain unverified. A temporary Java 21 runtime is available, but the Gradle 9.3.1 wrapper distribution fetch failed with an SSL handshake error at `services.gradle.org`; the direct GitHub release URL redirects to an asset host blocked by this environment. This is an environment blocker, not a compiler/test result.

### Still required before calling the correction verified

- Run `./gradlew :app:compileDebugKotlin --no-daemon` and focused tests (`EditorToolsReachabilityTest`, `CropResolutionTest`, `CropRenderTransformTest`, `TimelineEngineCropTest`, `CropTimelineSerializationTest`, `OverlayCropCanvasRenderTest`, `PreviewCompositionPolicyTest`, and `CompositionRenderGraphTest`) in a JDK/Gradle-enabled environment. Run `CroppedOverlayImageGpuTest` on an Android device/emulator.
- On device/emulator, verify drag/pinch/preset/rotation feedback; Apply, close/cancel, undo and redo; unchanged Trim source/timeline In/Out behavior; direct `TextureView` and `AsyncImage` fallback; video/image overlays; transition source crops; saved-project reopen; and that export uses committed crop state only. Compare preview and export frames for the same main clip, overlay and transition inputs.
