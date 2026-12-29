# AH COMPLETE CODEBASE AUDIT — AH Video Studio (2026-12-29)

16 specialized agents | complete exploration | root-cause analysis | real fixes | verification.
Companion documents: `AH_BUG_REGISTER.md` (defects), `AH_FIX_CHANGELOG.md` (diff), `AH_SECURITY_AUDIT.md`,
`AH_PERFORMANCE_AUDIT.md`, `AH_TEST_RESULTS.md`, `AH_FINAL_RELEASE_READINESS.md`.

## 1. Project inventory

| Item | Value |
|---|---|
| Module | single `:app` Gradle module (AGP 9.1.1, built-in Kotlin, JDK 21, NDK 28.2, cmake 3.22.1) |
| Main Kotlin | 650 files, ~189.6k LOC |
| Packages | `com.example` (engine/ui/data/domain, 492 files), `com.ahstudio` (color/face/animation/audio/transition/captions cores, 132), `com.ute` (3D-text library, 26) |
| Native | 22 C/C++ files under `app/src/main/cpp` (ah_engine GPU compositor, retouch_jni, whisper_jni + vendored whisper.cpp) |
| Tests | 319 JVM (Robolectric 4.16.1, one JVM per class) + 46 instrumented |
| Assets | elements/, fonts/ (incl. 7 Urdu Nastaliq ttf), luts/ (6 × `.cube`), text/templates |
| CI | `.github/workflows/main.yml`: glslang shader gate → lint → all-variant tests → debug+release builds → `verify_release_apk.py` → rolling `ci-builds` release; device-export-verify = manual emulator suite |

### Architecture map (dependency direction, verified by Agent 01)

```
MainActivity → ui/ → engine/* → com.ahstudio/* (color, face, transition, audio.master, animation)
     │                │                    └→ com.ute/* (3D text leaf)
     └→ domain/, data/ (Room; suspend/Flow-correct)
```

- DI is a manual service locator (`ColorEngineHost`, `MlKitDetectorPool`, `CaptionsGraph`,
  `PreviewVideoSurfaceRegistry`, registries) + lazy subsystems on `StudioViewModel`.
- Navigation: `AppScreen` enum + `Crossfade` in `MainActivity` (10 routes).
- Layering verdict: data/domain/ui boundaries mostly clean; **4 engine→ui inverted edges**
  (`TimelineTrackManager`, `ArOverlayStage`, `StickerLayerRenderer`,
  `VideoPlaybackEngine→PreviewVideoSurfaceRegistry`), **1 domain→ui import** (`EditorToolItem`),
  **1 data→ui import** (`NotificationRepository→AppScreen`), an engine package cycle
  (timeline→controller→playback→preview→composition→timeline, all lazily built — no init trap),
  and 32 captions files whose directory (`com/example/captions`) disagrees with their declared
  package (`com.ahstudio.captions.*`).
- `StudioViewModel` is a 6.8k-line god object (de-facto DI container + facade + use-case layer);
  an incremental split (XC-14) was started (`StudioUiState.kt`) and should continue.

### The recently landed refactor artifacts integrate cleanly (Agents 01/04/06/07 verified)

`VideoEffectDraftMerge` (pure, preview-only), `EffectTargetScoping` (one targeting rule shared by
GPU compositor + canvas renderer + evaluator), `RetouchServePolicy` (pure decay curve shared by
the retouch mask stack) — no layering violations introduced by either commit, each with its JVM
regression suite.

## 2. What the 16 agents found (summary; details in AH_BUG_REGISTER.md)

| Agent | Area | Verdict (headline) |
|---|---|---|
| 01 Architecture | Gradle/packages/DI/navigation | Solid build config (every ProGuard keep cites a reproduced crash); god-object VM; 4 engine→ui edges; repo hygiene items (node_modules tracked, misleading commit message on 5c05539) |
| 02 Crash | `!!`/index/cast/lifecycle/JNI | One definite user-reachable crash (empty-text animations, AH-02); FGS rethrow (AH-30); OEM codec null buffers; everything else guarded (63 caption `!!`, ~60 `first()`, JNI parity exact) |
| 03 UI & Compose | screens/panels/state | Main-track mute icon dead flag; audio-lane mute toggles wrong track; transition drag dead-end banner; Draw tool unreachable; stale pointerInput tap-seek; per-frame panel recomposition; history flooding on two sliders |
| 04 Editing engine | clips/undo/redo | Duplicate/paste data loss (AH-03/04/05), template undo leak (AH-06), left-trim packing (AH-23), keyframe-drag history (AH-22); split-does-not-carry-effect-rows documented; operation matrix otherwise solid |
| 05 Timeline tracks | tracks/drag/z-order | shiftTracks drops shapes (AH-07); loose effect-row identity (AH-17); reorder UI unreachable (documented); A/V flag parity preview==export verified |
| 06 Preview & playback | transport/compositor | EXIF (AH-14); scrub seek storm (AH-16); compositor activation/churn documented; no-black-frame stack + recovery ladders verified intact |
| 07 Effects engine | 4 categories/shaders | GPU double-apply ×2 (AH-08/09); overlay pose no-op (AH-10); FBO pool FIFO eviction hazard documented; registry parity: no UI entry without engine support |
| 08 Color & filters | 2 color systems | Keyframed colour preview gap (AH-11); CPU fallback unwired + secondaries CPU/GPU divergence + WhiteBalance cache key documented; identity-at-default verified across every adjustment |
| 09 AI & face | mesh/pose/cutout | Warp-stack staleness + seek gap (AH-12); ML Kit concurrency (AH-19); lifecycle leaks (AH-20); AR latch (AH-21); no fake AI anywhere |
| 10 Audio | import→mix→export | P0 origin bug (AH-01); extract-audio mute (AH-24); sink tripwires (AH-25); audio-only export policy + resampler quality documented |
| 11 Text & captions | fonts/RTL/captions | scale² entrance (AH-13); GPU hash (AH-18); RTL tracking nit + 3D-bounds nit documented; auto-caption engine rated STRONG (honest progress, real model lifecycle) |
| 12 Export & encoding | MediaCodec/muxer | FGS policy (AH-30); container/MIME naming for VP9 documented; delete-on-gallery-fail data-loss path documented; FBO pool byte-budget documented; settings matrix verified |
| 13 Memory & perf | leaks/caches/threads | Autosave on Main (AH-15); chroma decode cap (AH-26); poller (AH-27); mesh-cache entry-cap and compositor rebuild cost documented; memory map verified |
| 14 Security | permissions/secrets | Backup-rule gap (AH-28); FileProvider share crash (AH-29); POST_NOTIFICATIONS never requested documented; committed CI keystore documented; token-at-rest hygiene recommendations |
| 15 Code quality | dead code/duplicates | ~345 zero-caller functions, 5 dead files, 2 unused deps, 6 drifted duplicate clusters, 0 TODO markers in first-party code, resource hygiene excellent |
| 16 QA & integration | test coverage | 172/650 production files without test references (87 UI composables = expected); 4/5 recent fixes have regression tests; coverage gaps mapped; CI gate analysis delivered |

## 3. Fixes implemented by this mission

31 production files, 4 test files — full diff table in `AH_FIX_CHANGELOG.md`; register entries
AH-01 … AH-30 with per-fix verification status. The changed areas with the strongest automated
evidence: timeline editing ops (8 new regression tests), text entrance/scale (7), GPU effect
exclusivity (5), FGS honest-degradation contract (updated contract test), audio mixer/parity,
retouch serve policy, preview coverage policy.

## 4. Cleanup backlog (verified dead, deferred to a hygiene commit — Agent 15)

- **Delete:** 5 dead files (`AudioEditCommands.kt`, `FaceMaskBaker.kt`, `Camera3D.kt`,
  `FaceTimelineBridge.kt`, `FaceFilterModes.kt`); interval-tree half of `TimelineIndexing.kt`;
  dead DSP registry types (limiter/gate/expander/reverb/delay/echo/width/dc/softclip) + their
  processors; ~69 dead `TimelineEngine` functions (each has a live alternative); dead
  composables (`TimelineControlsBar`, `TimelineTimestampsRow`, `FilmstripThumbnailsRow`,
  `FilmstripThumbnailCell`); dead JNI surface (`renderExternalTexture`, `getLastFrameMs`);
  dead `EngineMemoryManager` pools; `ProxyMediaEngine`'s unused transcoder half **or** wire it.
- **Dependencies:** drop `androidx.media3-transformer` (0 imports) and
  `com.google.mlkit:object-detection` (0 imports + 2 keep lines).
- **Repo hygiene:** `node_modules/` out of git (364 tracked files, 334 MiB pack); fix the
  misleading commit message on 5c05539 before bisect-reliance; move
  `app/src/main/java/com/example/captions/**` → `com/ahstudio/captions/**` (32 files,
  package==directory).
- **Wire or delete:** `importSubtitleFile()` (SRT/VTT/ASS import — fully implemented, no UI
  entry), `updateOpenEditorDirectly()` (no Settings toggle), custom-template management
  (`StudioAccountManager`), `createProjectFromPickedVideo` (CaptureVideo consumer audit).
- **Layering moves:** `TrackLaneManager`/lane types → engine; `PreviewVideoSurfaceRegistry` →
  engine.playback; `EditorToolItem` UI mapping → ui; `NotificationRepository` → neutral route key.

## 5. Solid areas verified by the agents (do not touch)

- ProGuard keeps + buildTypes (every rule cites a reproduced release-only crash), keystore guard.
- `StudioApplication` startup choreography; honest crash handler; native-load fallbacks.
- `ProjectRepository`/`AppDatabase`: suspend/Flow everywhere, real migrations, TL-01
  snapshot-before-coroutine save contract, honest UNSAVED reporting.
- Timeline: `TimelineActionManager` memento design (14 focused tests), `TimelineSplitEngine`
  purity, delete-cleanup, source-aware trim math, state-lock discipline, `TimelineFrameMath`.
- Preview: no-black-frame gate chain, tiered decode deadlines + retry policies + blacklists,
  surface lifecycle, master-clock A/V discipline, effects-on-overlays fix set, retouch
  serve-policy wiring.
- Export: muxer handshake (strongest module), stall watchdogs, decoder budget honesty,
  validation gate, cancellation/teardown, orientation policy (pinned by verifier + device test).
- Audio: decode hardening, mix correctness machinery, auto-ducking, parity harnesses.
- Color: shared renderer (preview==export by construction), texture-unit hygiene, LUT subsystem,
  curves math, failure containment.
- Captions: one shared text renderer everywhere (parity by construction), model lifecycle,
  honest progress rail, Urdu fonts shipped and referenced correctly.
- Security posture: photo-picker-only media access, app-private storage, read-only FileProvider
  grants, exported=false FGS, SHA-256-verified model downloads, no analytics/WebView/cleartext.
