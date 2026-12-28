# RETOUCH PERFORMANCE REPORT

**Round:** 20-agent Retouch audit & repair, 28 Dec 2026. Basis: Agent 18's measured cost model
(all numbers are structural/analytical — device benchmarking was NOT run in this sandbox, per
`docs/PERFORMANCE_BEFORE_AFTER.md` history; the numbers below are the engineering budget, not
device claims).

---

## 1. Per-frame cost model (1080p, one face, full retouch stack active)

| Component | Cost | Where |
|---|---|---|
| GL passes | 5-7 fullscreen (warp, skin ≈19 taps, beauty ≈10 taps, makeup ≤12 layers, hair, light) + 2-4 half-res (LF reference) ≈ **12-22ms** mid-tier GPU | `RetouchStage.renderInternal` |
| Mask re-bake (motion >0.004 delta) | **+5-15ms CPU** (10 raster/dilate/feather sweeps over 256²) + 4 `texImage2D` uploads — ON THE GL THREAD | `RetouchRenderEngine.masksFor` → `RetouchMaskBaker` |
| Face analysis | 50-300ms/frame off-thread (640px decode + ML Kit FACES_ONLY), 3-thread pool, latest-wins | `ClipMeshTracker` |
| Per-frame allocations | `SkinUniforms.floats` (ArrayList + 23 Pairs), 3 state-save IntArrays, plan data classes, smoother vertex copies (2×5.6KB), row-flip upload buffers | various |
| Memory | Mesh LRU 20k entries/clip ≈ **18KB/mesh → ~360MB worst case** per clip (bounded per-clip only) | `ClipMeshTracker.caches` |

**The critical insight:** at 30fps (33ms budget), a moving face triggered a GL-thread mask bake
every frame — 20-40ms total — which is exactly the dropped-frames-during-motion signature
(prior audit item GPU-E1), AND it widened the served-mesh age (the bake starved analysis), which
fed BUG-B.

## 2. What this round changed (perf impact of the fixes)

- **Playback prefetch (`requestAhead` per main-clip, throttled 120ms)** — REDUCES the served-mesh
  age during playback (fresh meshes land before presentation), which both improves BUG-B
  behavior and reduces the decayed-strength path. Cost: 6 bucket lookups per 120ms (negligible);
  the analysis pool is latest-wins so prefetch cannot queue-starve live kicks.
- **Age decay** — adds two `Long` compares + one multiply per frame (negligible); no allocation.
- **`RetouchFaceState.decayed`** — allocates only on the decayed path (stale-mesh frames);
  fresh frames return `this` (zero cost).
- **Exposure gate / shader floor / uniform clamps** — same ALU count (one extra `max`).
- **No new GL passes, no new textures, no new sampler units** — the fixes are math and policy
  changes; `verify_texture_units` / sampler contracts unchanged-PASS.

## 3. Performance backlog (ranked, designs ready — from Agent 18, deferred by QA for blast radius)

| # | Candidate | Win | Risk | Status |
|---|---|---|---|---|
| P0 | Async mask bake + fence (move `RetouchMaskBaker` off the GL thread; blocking/export stays synchronous; invalidation = same geometry test) | removes the 5-15ms GL-thread spike → smooth playback during motion | M (threading + honest-measurement path must keep tex==srcTex) | DESIGNED, deferred |
| P0 | Identity/uniform skips: skip `masksFor` fetch when no mask-consuming pass will draw (`rendersSkin`/`isEmptyLookOnly`); skip the LF reference when the skin plan is tone-only | up to 2 half-res passes + bake fetch on tone-only frames | LOW | DESIGNED, deferred |
| P1 | LF reference cache keyed (faceKey, faceTexel fingerprint) | 2 half-res passes per still face | LOW-MED | DESIGNED, deferred |
| P1 | Mesh LRU byte-budget eviction + triangle interning (triangles are constant per ML Kit call — currently copied per mesh) | memory ~360MB → bounded; CPU per convert | LOW | DESIGNED, deferred |
| P1 | Recycle the analysis bitmap in `FaceTrackingEngine.detectRaw` (leak ~0.9MB/frame during preview detection; `ClipMeshTracker` does it correctly) | memory | LOW | DESIGNED, deferred |
| P2 | Shared raw-detection cache / retriever pool between the two face stacks | halves ML work | M-H (identity semantics) | DESIGNED, deferred |
| P2 | Analysis resolution adaptivity (480px for small faces) | ~44% fewer pixels per analysis | needs coverage A/B on device | DESIGNED, deferred |
| P2 | Warm-locality (±3s around the playhead instead of whole-clip) | fewer wasted analyses | LOW | DESIGNED, deferred |
| P2 | Allocation pooling (uniform arrays, state-save arrays, upload scratch) | GC pressure | LOW | DESIGNED, deferred |

## 4. Stability budget after this round

- Fresh-mesh frames: unchanged cost (decay scale 1 = no-op path).
- Stale-mesh frames: two extra compares + one `decayed` map copy (~1-2KB) per face — negligible.
- Playback prefetch: 6 quantized timestamp computations per 120ms — negligible.
- The BUG-B fixes REDUCE effective frame time during playback on slow devices indirectly:
  prefetch lowers the chance that a frame needs the decayed path, and the decayed path avoids
  the "mask visibly wrong" user-visible failure without extra GL work.

## 5. Measurement plan (follow-up, device)

1. `gfxinfo` frame-time histogram on a moving-face 1080p clip before/after the async-bake
   backlog item (target: p95 ≤ 33ms with the full stack active).
2. `SKIN_MASK_COVERAGE` + `SKIN_DETECTION_RESULT` logcat cadence during playback (served-mesh
   age distribution before/after prefetch: target median age ≤ 80ms, p95 ≤ hold window).
3. Session memory on a 10-minute 1080p clip (mesh LRU byte-budget validation).
4. Export throughput on the prewarm-stride scenarios (long clips, multi-clip) from Agent 16's
   budget analysis.
