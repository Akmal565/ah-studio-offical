# REMOVED CODE AND ASSETS

Every removal below was verified unused (or fake/dead per the audit) BEFORE deletion: zero-reference
greps across `app/src/main` (Kotlin, C++, XML, assets, string-literal reflection/serialization searches),
native build re-verified after C++ changes, Kotlin compile + tests re-verified after every batch.
Nothing that is referenced by live Kotlin / JNI / C++ / reflection / serialization was removed.

## 1. Dead production packages (Kotlin)

| Removal | Finding | Notes |
|---|---|---|
| `com.ahstudio.composition` — duplicate composition engine, 19 files incl. `GpuResourcePool` + self-tests | DP-01, DP-08 | byte-budget FBO pool twin lived here; single live pool remains |
| `com.ahstudio.animation.{core,camera,diagnostics,parenting,particles,properties,render,shape,time,undo}` + `EngineExpressionHost` | DP-02 | live set (expression/math/rig/speed/curves/procedural/keyframes/easing) preserved via dependency closure; **`com/ute/animation/Easing.kt` verified LIVE and kept (UD-08 correction)** |
| `com.ute` dead files: naive `EglCore` twin (unconditional `eglTerminate`), `LineBreaker`, unicode Bidi, dead ColorEngine, `LayerAnimator` | DP-03, UD-02/UD-03 | text-3D live path kept |
| `com.vfx.engine` (after LUT parser unification) | DP-04 | single strict `.cube` parser = `com.ahstudio.color.lut.CubeParser/LutSampler` |
| `com.ahstudio.screeneditor` | DP-17 | zero refs |
| `FaceEngineHost` | UD-05 | zero refs |
| `TransitionCommands.kt` | UD-01 | zero refs (orphaned integration test deleted with it) |
| Production-dead `ColorPresets` | UD-03 | zero refs |
| `PathCursor` internals (live `PathSpec` kept) | UD-04 | zero refs after removal |
| `effects/ml/TrackedBitmapDeformer.kt` (+ `TrackedDeformationEngine.kt`) | DP-15 | single `AdvancedBitmapDeformer` remains |
| Dead settings fields: `timelineSnapping`, `rippleEditing`, `previewQualityProxy`, `cloudSyncEnabled` + `updateSnapping`/`updateProxyMode` | FK-10 | zero consumers; real snapping lives in TimelineEngine |
| Dead PRO badge branch + `isPro` field/firestore plumbing (HomeScreen + TemplatesScreen) | FK-11 | no tier system exists |
| `generateRichWaveform` + synthetic-URI branches (seeded-random "musical" envelopes) | FK-07 | synthetic URIs are placeholder catalog paths, not real audio |
| Dead UTE template loader (`UTE_DIR`, `loadUtePack`, `fromUte`) | UA-08 | `assets/ute/` does not exist; live parser kept |

## 2. Dead native code (C++)

| Removal | Finding | Notes |
|---|---|---|
| `render/GpuRenderEngine.cpp` (445 LOC) + `render/GpuRenderEngine.h` (150 LOC), removed from CMakeLists | DP-16/EX-10 | shared types extracted to `render/RenderTypes.h`; native build verified |

## 3. Assets / resources

| Removal | Finding | Notes |
|---|---|---|
| 220 SVG masters `assets/elements/files/**` (3d, animals, birds, characters, charts, frames, graphics, icons, shapes, tables, vehicles) | UA-01 | verified unused at runtime; **220 live PNG thumbnails kept**; fonts/LUTs/text templates untouched |
| `res/layout/editor_player_view.xml` (only XML layout, zero `R.layout` refs) | UA-02 | app is Compose-only |
| `res/drawable/launch_screen.xml` | UA-03 | zero refs; theme `windowBackground` is `@color/studio_dark_bg` |
| `res/drawable/ic_ah_studio_logo.jpg` (36 KB) | UA-04 | only ref was the deleted splash; launcher icons use `ic_launcher_*`; branding README corrected |
| 7 unused colors (`purple_200/500/700`, `teal_200/700`, `black`, `white`) from `values/colors.xml` | UA-05 | `studio_dark_bg` kept (used by theme) |
| 4 dead string keys × 5 locales = 20 entries (`creator_rewards`, `published`, `in_review`, `draft`) | UA-06 | zero refs; all locale XMLs parse-valid |

## 4. Dependencies / manifest

| Removal | Finding | Notes |
|---|---|---|
| `CAMERA` permission from AndroidManifest | XC-10 | camera capture uses `ACTION_VIDEO_CAPTURE` delegation (no hardware open); declared-ungranted CAMERA breaks capture on M+; `<uses-feature camera required=false>` kept; broken permission-request plumbing removed |
| `logging-interceptor` (finding), plus discovered-dead `retrofit`, `converter-moshi` | XC-17 | zero-ref verified; okhttp (direct) + moshi-kotlin kept |
| Dead TOML catalog entries: accompanist-permissions, play-services-location, androidx.camera.* (4), navigation-compose, retrofit, converter-moshi, moshi-kotlin-codegen + version entries | XC-17 | all remaining `libs.*` accessors verified to resolve |

## 5. Tests removed / replaced (test code follows production code)

| Removal | Reason |
|---|---|
| `ExpressionTest` engine-integration section (11 test methods) | exercised only the DP-02-deleted dead `AnimationEngine`; live expression-language tests kept and green |
| `TransitionEngineIntegrationTest.kt` | tested only the UD-01-deleted `TransitionCommands` |
| `BundledElementsCatalogTest` `fileAssetPath` assertions | API removed with UA-01 SVG masters; thumbnail assertions kept and green |
| `AudioWaveformTest` fake-waveform cases | tested only the FK-07-deleted fake generator |

## 6. Explicitly NOT removed (audit corrections / protected)

- `com/ute/animation/Easing.kt` — **live** (UD-08 false positive; mission-protected).
- Face-contour branch — config knob, not dead (UD-06).
- Subtitle parsers + MFCC dependencies — live via `Subtitles.parse` / `AutoCaptionEngine` (UD-07).
- `largeHeap` — legitimate for a video editor (XC-17 mentions it in passing only).
- `com.ahstudio.transition` package — verified live with a real CPU fallback + parity test (DP-18).
- All working PNG thumbnails, fonts, LUTs, text templates (UA-09 pairing verified clean).
