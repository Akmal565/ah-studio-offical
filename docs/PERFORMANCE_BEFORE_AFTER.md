# PERFORMANCE BEFORE / AFTER

**Honesty note:** this sandbox has no physical device and no emulator run was performed. Therefore the
numbers below are *structural, code-level facts* (measured in the repository) — not device benchmarks.
Device measurement is listed in TEST_RESULTS.md as NOT RUN and must be done on real hardware; nothing in
this report may be read as a measured device FPS/RAM/latency number.

---

## 1. Structural performance fixes shipped (code-level)

| Area | Before (audit finding) | After (fix, structural) | Finding |
|---|---|---|---|
| Playback recomposition | `EditorScreen` (~4,000 LOC) collected the playhead StateFlow at root scope → whole-screen recomposition every ms of playback | Playhead State read only inside the leaf composables that render it (preview, two timecode texts, playhead timeline wrapper, overlays); root scope never reads it | XC-02/TL-10 |
| Timeline rendering | MultiTrackTimeline rendered every clip of every lane in a plain Box loop | Visible-window culling (viewport time range + padding); 0-width viewport falls back to old behaviour; keys stable | TL-16 |
| Export RAM | Full mixed PCM track buffered in memory → OOM on long videos | Chunked/backpressured audio path, disk-backed where needed, disk-space pre-check, temp cleanup | EX-02 |
| Undo memory | Every undo entry retained two full Timeline snapshots (50 × full timeline) | One snapshot per entry (after-state reconstructed on undo) | TL-12 |
| Caption inference threads | Fixed 5 threads on 8+ cores → 5th thread on a LITTLE core | Per-core `cpuinfo_max_freq` probe, big-tier budget clamped 2..4 | CP-11 |
| Inference-thread I/O | Synchronous breadcrumb disk writes per slice change on the inference thread | Bounded (64) background queue, overflow honestly counted | CP-12 |
| Recognition cache | Unbounded per-window results | LRU cap 32 + 7-day TTL | CP-13 |
| Main-thread blocking | AI noise-reduction audio extraction ran on the main thread | Moved to background dispatchers | XC-01 |
| Reverse progress race | Unlocked RMW on `_reverseState` from a worker thread | Atomic `update{}` on all RMW sites | XC-06 |
| Dead code weight | 292 dead files (~9,900 dead lines incl. a 595-LOC dead native engine compiled into the APK) | Deleted, zero-reference verified; native build green | DP/UD/UA series |
| APK payload (release) | x86_64 included in release ABIs (~2× native payload) | Release builds arm64-v8a + armeabi-v7a only; debug/CI keeps x86_64 | XC-15 |

## 2. LOC / payload deltas (measured in the repository)

- Whole mission: **441 files changed, +6,570 / −9,877 lines** (net −3,307 lines while adding 20 new files
  that are fixes and tests).
- Dead production code deleted: `com.ahstudio.composition` (19 files), dead animation subpackages,
  `com.ute` dead files, `com.vfx.engine`, `com.ahstudio.screeneditor`, dead native `GpuRenderEngine.{h,cpp}`
  (595 LOC), `TransitionCommands.kt`, `LayerAnimator.kt`, production-dead `ColorPresets`, `PathCursor`
  internals, `FaceEngineHost`, `TrackedBitmapDeformer` — all with zero-reference proof.
- Assets: 220 unused SVG masters removed (−233 asset lines/files); 220 live PNG thumbnails retained.
- TimelineEngine: 8,036 → 7,955 LOC (first incremental extraction, `TimelineAudioNav`).
- Debug APK (all ABIs incl. x86_64 for emulator testing): 148,892,376 bytes, builds green.
- Release APK ABIs: arm64-v8a + armeabi-v7a only (payload reduction is verified structurally; the
  byte-size delta of the release APK is device-verifiable, NOT RUN in sandbox).

## 3. What was deliberately NOT changed (behaviour preservation)

- Per-frame keyframe evaluation still runs inside composition for the preview subtree — hoisting it would
  add a frame of latency to overlays (a visual behaviour change, forbidden by the mission rules).
- The GPU/CPU transition-rendering duality is intentional (fallback parity), covered by a wired parity test.
- Vignette/glitch renderer drift between Canvas and GPU paths: unifying would change one renderer's look;
  flagged as a product decision, not silently flattened.

## 4. Device benchmarks — NOT RUN (required to claim device performance)

The mission asks for recorded before/after metrics on low/mid/high-end devices. These require physical
devices (frame timing via `gfxinfo`, RAM via `dumpsys meminfo`, export wall-clock). They were **not
executed** — no device is attached to this sandbox. The structural changes above are the delivered
performance work; the numbers must be captured on hardware before release claims are made.
