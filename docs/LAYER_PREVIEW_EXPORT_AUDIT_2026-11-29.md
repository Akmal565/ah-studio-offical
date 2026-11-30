# Layer arrangement and visibility: from the editor to the frame

**Status:** implementation and host regression checks complete; **Android acceptance is open**. The host tests observed real compositor pixels. They did not observe a running Android editor, a Room reopen, a hardware decoder, an audio sink, or a frame decoded from this app’s MP4 export.

Base: `2ecf463e`. The base already had four arrangement buttons, a persisted cross-type order, and a GPU graph that consumed it. A successful row move was not evidence that the current preview presented the new picture.

## What changed and why

| Path | Finding and correction |
|---|---|
| Panel → project | The mounted panel is `ui/components/layers/LayersPanel.kt` inside `EditorScreen`, not `LayersDrawer`. A drop used to pass a row number into a possibly newer timeline. Both ends of the drop are now clip IDs; `TimelineEngine` resolves the target under its state lock. All four buttons and drag still use `LayerOrdering.move`. Hide/show changes the one typed clip flag, leaves the ID in its original stack position, and doesn’t create history for a missing ID. |
| Project → frame | `Timeline.visualLayerOrder` is back-to-front; panel rows are its reverse. Audio never acquires a picture rank. A transition could reintroduce a hidden main clip even after the ordinary active-clip filter removed it. `TimelineClipVisibility` now supplies the main picture, active PIPs and visible temporal cut to `TimelineEvaluator` and the corresponding clip queries. A hidden side disables the cut; a gap has no substitute “last main clip.” Cut neighbors remain temporal neighbors, not neighbors in Z. |
| Frame → player/Compose preview | `VideoPreviewSurface` had separate filters for each type, including the last video in gaps and selected text/effects outside their picture window. Its main picture, effect canvas and edit overlay were in different stacking contexts. The fallback now uses one evaluated `ComposedFrame`; main media, PIPs, shapes, procedural overlays, stickers and text are siblings with frame-derived ranks. Explicitly interleaved text can draw on either side of media. Original clip IDs drive gestures. A paused out-of-range text selection can retain controls, **not pixels**. The GPU path suppresses duplicate Compose pixels. |
| Edit → transport | Reorder could be classified as a look-only edit; the look route did sometimes forward it. Hide/show could take the structural route through `TimelineSyncManager.updateTimeline`, which seeks the master clock. Order/visibility-only edits (including undo/redo) now publish without that seek. Structural, trim, relink and mix changes do not get this shortcut. The active GL scene is replaced before the media playability probe. Clip gain no longer overwrites transport volume (which could square the gain or leave it at zero after showing a clip). Track picture visibility remains distinct from mute/solo; per-clip hide keeps the existing source-audio gate. |
| GL submission and decoder lifetime | A redraw request is not a presentation. `PreviewRenderGate` captures the timeline for the draw, checks its identity just before EGL submission, and doesn’t count a failed swap or a pending-source draw as presented. Image completion and bounded decode retry can repaint at the same playhead. The gate doesn’t hold an editor lock over a swap or claim to recall an already-submitted buffer. The four-slot GPU planner excludes hidden preroll and prioritizes frontmost PIPs when the remaining slots are scarce. Failed opens are scoped to the retained ID/source rather than permanently poisoning a later show or relink. |
| Player fallback PIP | The clock could request a paused picture before its `TextureView` existed; binding later didn’t replay it. `SingleClockPreviewCompositor` retains decoders for active real video PIPs. `ClockDrivenSurfaceDecoder` replays the latest request at bind, deduplicates only successful presentations on that surface/source, and releases codecs on their worker. A busy decoder yields to queued surface callbacks. The view uses the engine’s output IDs rather than caching a negative check on an original URI when playback can use a proxy. GPU takeover releases fallback **picture** decoders without unnecessarily stopping audio-only overlay players. |
| Frame → pixels | In the Kotlin compositor, the final stacking pass could force a processed video texture’s alpha to one. A fitted, masked or transformed foreground video could therefore obscure the layer behind it with black outside its picture. `GpuCompositionRenderer` distinguishes **raw decoder input** (may need alpha normalization) from an already-processed RGBA layer (keep alpha). The native 2D stacking shader already samples texture alpha. No production C++ changes. |
| Export and reopen | `AsyncFramePipelineEngine` prepares visible media, not a hidden first video or a hidden layer’s still/key background. Rendering and export keep the same evaluated ranks. A nonempty, explicitly all-hidden visual stack may render just the project canvas. This is not a general black-video exemption: unexpected empty output, black in place of a bright canvas, and failed nontransparent canvas composition are errors. For a tiny canvas MP4, the normal size-floor exception in `ExportContentRules` requires positive bytes, parsed nontruncated `ftyp`/`moov`/`mdat`, sampled frames and the remaining timing/decode checks. Existing `TimelineSerializer`/`ProjectRepository` already carry order and visibility. No new schema or panel-local store. |

Reorder does **not** rearrange the main source list, edit transition indices, change lanes/timing/trims/keyframes, or reorder the audio mix. Locked clip/track and boundary rules are retained. Clip-local effects that modify their owning picture are still operators on that picture, not independent opaque sheets. The decoder budget remains a budget: this work does not establish unlimited simultaneous-video preview/export parity.

## What ran

| Check | Observed result | What it establishes |
|---|---:|---|
| `toolchain/verify/run_layer_logic_tests.sh` | **119 passed, 0 failed, 0 skipped** | 7 ordering, 15 arrangement, 6 frame-order, 10 selection, 18 frame-plan/gate, 8 planner, 48 export-content and 7 composition-graph tests. Real model/policy/assembly code; opaque graphics/transform types at the JVM boundary, no Compose, EGL or Android codec. The archived base runner passed 57 tests with its stale GPU boundary signature repaired; the suites are different sizes. |
| `toolchain/verify/run_layer_gles_readback.sh` | **10 native stack cases + 2 layer-shader cases passed** | Real GLES3 `glReadPixels` via headless ANGLE/Vulkan SwiftShader, production `NextGenGpuCompositionEngine.cpp` and the 2D shader generated by production `GpuShaders.kt`. Inputs are synthetic, already-resolved textures; no JNI, decoder, app UI or encoder. |
| `toolchain/verify/run_audio_logic_tests.sh` | **87 passed, 0 failed, 0 skipped** | Audio logic/mix regressions, not a measurement of sound or Android A/V drift. |
| Broader Kotlin runner, non-caption subset | **220 passed, 0 failed, 0 skipped** | Temporary copy of `run_logic_tests.sh` excluding `AutoCaptionsTenPointVerificationTest`, `OfflineAutoCaptionsLogicTest`, and `CaptionsCoreUnitTest`, with native build disabled. The stock full runner did **not** compile its Robolectric caption tests in this environment (`RunWith`/`RobolectricTestRunner` unresolved). These suites overlap; do not sum them. |
| Source/numeric verifiers | Preview canvas **18 layouts**; render contract **52/52**; black-frame recovery **60/60**; shader parity **56/56**; export orientation **132/132**; look model **50/50**; chroma-key parity **52,920 combinations** | Guards on contracts/math; not device renders. |
| Background-removal verifier | **2 failures in 680 checks**, same two on the archived base | Missing `ui/screens/ExportScreen.kt` and the corresponding VP9 label check. The updated processed-alpha assertion passed. No unrelated export screen was added. |
| Kotlin PSI parse / `git diff --check` | **34 changed Kotlin files, zero syntax errors** / clean | Neither a syntax parse nor a whitespace check type-checks an Android APK. |

### Pixel observations

With a green main texture, red PIP and blue shape in a fixed submission vector, the center read blue → red after one step back → blue after one step forward → green with the movie at the front → blue with it at the back. Hiding the shape revealed red, hiding the PIP revealed green, and hiding all three gave RGBA `(0,0,0,0)` in the native offscreen target. Showing the shape restored blue. A half-scale movie at the front gave **green at the center and blue at the edge**.

The separate production layer-shader probe put a transparent texel over opaque blue. With raw-video normalization (`uPreserveAlpha=0`) the readback was black `(0,0,0,255)`; preserving processed alpha (`=1`) left the lower blue `(0,0,255,255)`. This isolates the black-occlusion mechanism; it is **not** a readback of the complete Kotlin render pipeline. The native clear is not a claim about the color of an encoded Android project canvas.

Re-run on a Linux host with a JDK, Kotlin CLI, C++17 and EGL/GLES3 with OES external-image support:

```sh
toolchain/verify/run_layer_logic_tests.sh
toolchain/verify/run_audio_logic_tests.sh
EGL_PLATFORM=surfaceless toolchain/verify/run_layer_gles_readback.sh
```

For headless ANGLE instead of system GL, set `GLES_INCLUDE_DIR`, `GLES_LIB_DIR`, `LAYER_TEST_SWIFTSHADER=1` and `VK_ICD_FILENAMES` to the local Khronos headers, ANGLE libraries and SwiftShader ICD as described in the script. No third-party GL binaries, SDKs or test media are checked in.

## Android acceptance still required

The attempted `:app:assembleDebug :app:assembleDebugAndroidTest :app:connectedDebugAndroidTest` stopped **before Gradle configuration**: `SSLHandshakeException: Remote host terminated the handshake` while downloading Gradle 9.3.1. There is no Android SDK, `adb`, or KVM device in this sandbox. No debug APK, test APK or Android pass is reported.

Fixtures to run on a provisioned API 26+ Android runner with GLES and H.264/AAC codecs:

- `LayerLivePreviewTest`: real `EditorScreen` header/row/footer/eye clicks, waiting for a presented frame while the panel is open, then closing it to sample the unobstructed held picture. Targeted cases mount the production `VideoPreviewSurface`/view-model collector to isolate GPU and player fallback, paused PIP rebind, text/sticker pixels, running edits, player identity, seek count, gain, and presented position vs source-player PTS. The MP4 comparison decodes a frame from the pipeline at the edited time. The PTS bound is an **assertion to run**, not measured acoustic sync.
- `LayersArrangementPanelTest`: the real panel with the engine; selection, all four controls, disabled bounds/locks, density-correct drag and one undo step.
- `LayerArrangementInstrumentedTest`: engine history, per-type hide/show, missing drag target, project package saved through `ProjectRepository`, Room closed, a fresh database handle opened and the loaded frame evaluated.
- `LayerOrderRenderParityTest`: **offscreen** preview render vs decoded H.264 frames, transformed foreground video over a lower shape with native enabled/disabled, and professional export after the last visible shape is hidden. Offscreen parity alone would not validate the mounted editor.

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
layers=com.example.engine.layers
./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class="$layers.LayerLivePreviewTest,$layers.LayerArrangementInstrumentedTest,$layers.LayerOrderRenderParityTest,com.example.ui.layers.LayersArrangementPanelTest"
```

**Sign-off boundary:** keep mounted preview, Room reopen, real exported MP4, hardware decoder lifecycle and playback continuity marked **unverified** until that run. A passing JVM suite or a single colored GLES pixel is not a substitute for any of them.
