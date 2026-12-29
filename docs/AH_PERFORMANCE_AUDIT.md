# AH PERFORMANCE AUDIT — AH Video Studio (2026-12-29, Agent 13 + mission fixes)

Measurements are static estimates from code reading (no physical device in this sandbox); every
number names the exact allocation/loop it derives from.

## 1. Remediated in this mission

### PERF-01 (P1, FIXED AND VERIFIED) — Crash-recovery autosave serialized full project JSON on the MAIN thread
- Fired on a 1.2 s debounce after every edit burst; multi-track projects cost tens–hundreds of ms
  of UI-thread stall per snapshot.
- **Fix:** serialization moved to `Dispatchers.Default` (`ProjectRepository.saveCrashRecoverySession`);
  the TL-01 synchronous snapshot capture in the ViewModel is unchanged. Full regression green.

### PERF-02 (P2, FIXED — VERIFIED BY CODE PATH REVIEW) — Full-resolution chroma/background image decode on the GL thread
- `BitmapFactory.decodeStream` with no sampling: a 12 MP photo = 48 MB Java bitmap + 48 MB GPU
  texture, decoded ON the render thread, per distinct background URI.
- **Fix:** bound decode (longest edge ≤ 1920, the same cap the verified preview image loader
  uses) + EXIF-upright, before `uploadImageTexture`. Worst case drops from ~96 MB to ≤ ~14 MB.

### PERF-03 (P2, FIXED AND VERIFIED) — Retouch "Live preview" pill poller ran forever
- `while(true) delay(400)` started on the first RETOUCH tab open, never stopped (2.5 wake-ups/s
  for the rest of the session). **Fix:** the loop parks at 800 ms while the tab is inactive.

### PERF-04 (P2, FIXED — VERIFIED BY CODE PATH REVIEW) — Scrub seek storm on secondary players
- Every pointer tick issued an EXACT seek per overlay/audio player (decoder/sink flush each).
- **Fix:** paused secondary syncs throttled to ≥ 60 ms during the drag; `stopScrubbing` still
  locks the final exact position on every player.

### PERF-05 (P2, FIXED AND VERIFIED) — Session-lifetime retriever/detector leaks
- Up to 4 `MediaMetadataRetriever` per analyzed clip pinned forever + one ML Kit client per
  session + mesh caches surviving every project close.
- **Fix:** `frames.close()` in `ClipMeshTracker.shutdown()`, `detector.close()` in
  `FaceTrackingEngine.shutdown()`, `RetouchSourceInstaller.shutdown()` wired into the ViewModel
  teardown. Long multi-project sessions no longer accumulate per-clip native resources.

## 2. Verified solid (memory map, Agent 13)

- History: 50 entries × 1 immutable snapshot, structural sharing, transaction queue — bounded.
- GPU renderer lifecycle: `release()`/`onContextLost()` cover all 14 stages, 6 texture caches,
  both FBO pools, programs + uniform cache, native bridge; 60-frame stale sweeps cover every
  cache; the consumer-notification callback closes the dangling-texture-id class.
- Decoders: `MAX_VIDEO_DECODERS=4` windowed plan + eviction; `HardwareVideoTextureSource.release()`
  frees codec/extractor/surface/texture/thread on the owning thread.
- Export engine: per-attempt retriever isolation, images recycled post-upload, bounded
  deadlines, abandonment budget preventing codec-slot exhaustion.
- Waveforms / thumbnails / cutout masks: byte- or entry-capped LRUs, failures never cached.
- VM teardown (`onCleared`): the most complete lifecycle in the codebase (now including the mesh
  tracker).
- No wake locks; playback ticks use `tryLock` drop-policy so playback never queues behind edits.

## 3. Reported, not fixed in this mission (RECOMMENDATION, ordered by impact)

| ID | Finding | Est. impact | Recommendation |
|---|---|---|---|
| PERF-06 | Face-mesh cache cap is entry-based (20 000/clip ≈ 12–16 KB per mesh) — heavy scrub sessions hold tens of MB per clip | Long-session growth; export re-warms anyway | Byte-budgeted LRU (~24 MB/clip) or clear on project switch |
| PERF-07 | A new `PreviewCompositor` (2 HandlerThreads + EGL context + ~10 shader compiles) is built per compositor-mode flip; `detachSurface()` blocks the UI thread up to 500 ms | Effect toggling re-pays session bring-up dozens of times | Reuse one compositor instance / cache compiled programs; async detach fence |
| PERF-08 | `EngineMemoryManager`'s four pools are unused while the real caches are invisible to `onTrimMemory`; `RenderFrameCache` recycles bitmaps still referenced elsewhere | Memory-pressure response doesn't cover the real 100+ MB | Re-point `trimAll` at the live LRUs; delete the dead pools |
| PERF-09 | Overlay FBO pools capped by COUNT (24 × full-viewport RGBA ≈ 600 MB GPU at 1080p worst case) | 4K exports can die on GPU memory, not codec limits | Byte-budget the pools / size FBOs to the overlay display rect |
| PERF-10 | Animated effect thumbnails re-decode a JPEG per frame step per card (~80 decodes/s while the Effects panel is open) | Churn/battery, IO-thread bound | Per-key LRU of decoded frames |
| PERF-11 | Draw tool: 1080×1080 render + PNG-100 compress + file IO on the MAIN thread; doodles never pruned | 50–300 ms block per "Done"; disk growth | Move to IO dispatcher; recycle; prune unreferenced doodles |
| PERF-12 | 14 UI sites collect the raw playhead `StateFlow` at panel root → per-frame recomposition while playing | Live perf/UX drain | Switch to `sampledPositionMs(50)` where frame accuracy isn't needed |
| PERF-13 | Legacy voice-effects preview bake decodes the whole clip into memory (~4× PCM size live) | OOM-class on long recordings | Window the bake / run stages in the live sink |
| PERF-14 | Per-frame GL allocations (~1–3 KB/frame) + per-frame uniform/attrib lookups in a few stages | Measurable GC churn, not a jank driver | Pool matrices/layers; cache attrib locations |

## 4. Export / playback performance posture

- Export: time-sampled composition (no dup/drop logic needed for fps conversion), streamed audio
  chunk pipeline with disk-backed replay, priming-compensated mux, stall watchdogs — the export
  path is GPU-bound after warm-up by design.
- Playback: master clock never rebases onto player PTS; drift correction with cooldown;
  scrubbing history-free; retouch prefetch (120 ms throttle, 6-frame lookahead) bounded and
  latest-wins.
- Battery: correct FGS type split (`mediaProcessing`/`dataSync`), no wake locks, polling
  inventory reduced by PERF-03.
