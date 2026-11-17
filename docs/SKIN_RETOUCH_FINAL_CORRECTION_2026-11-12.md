# Skin Retouch — Final Correction Pass (2026-11-12)

Supersedes the results sections of `SKIN_RETOUCH_SHADER_LINK_ROOT_CAUSE_2026-11-12.md` and
`SKIN_RETOUCH_CORRECTION_PASS_2026-11-12.md`. The **root cause** is unchanged and still stands.
This pass fixes six defects found in review of the previous correction, without rewriting the
implementation.

---

## 1. Root cause (unchanged)

`RetouchShaders.SKIN_FS` called `skinLookGrade()` from `main()` while defining it **after**
`main()`. GLSL ES 1.00 has no forward references → the shader never compiled → `ensurePrograms()`
returned false → `RetouchStage` latched off → every skin preset passed frames through untouched
while the panel showed the preset as applied. Independently, `SkinRetouchReference` had no
`skinLookGrade`, so no test could detect the difference.

Reproduce: `glslangValidator` on the original `SKIN_FS` → `no matching overloaded function found`,
3 errors, no code generated. With the function moved above `main()` → exit 0.

---

## 2. The six defects fixed in this pass

### 1. Export guard was global instead of plan-driven — **fixed**

`if (blocking && !programs.skinRenderable) throw` ran before any plan existed, so **every** export
failed when SKIN/BLUR were missing — including exports whose only retouch was makeup, hair,
beauty or relighting, which never touch the skin shader.

Now the guard runs **after** `buildPlan` and fires only if the frame actually asks for skin work:

```kotlin
if (blocking && !programs.skinRenderable) {
  val skinPlans = plan.faces.count { it.skin?.rendersSkin == true }
  if (skinPlans > 0) throw IllegalStateException(...)
  // otherwise: log SKIN_EXPORT_WITHOUT_SKIN_PROGRAM and let the other passes render
}
```

`SkinPlan.rendersSkin` (new, in `RetouchPlans.kt`) covers the frequency-separation tools **and**
all nine grade fields, so a look-only preset (`lookAmount`) counts as active skin work while an
all-zero plan does not.

### 2. GL state preservation — **fixed**

* `glGetIntegerv(GL_BLEND)` → **`glIsEnabled(GL_BLEND)`**. `GL_BLEND` is a *capability*; querying
  it with `glGetIntegerv` is invalid on GLES and returned 0 on many drivers, so the old restore
  **disabled blending the caller had enabled**.
* Vertex attributes: all 8 slots' `GL_VERTEX_ATTRIB_ARRAY_ENABLED` state is captured via
  `glGetVertexAttribiv` and restored, together with `GL_ARRAY_BUFFER_BINDING`.
* Blend state restored from the Boolean, not from a garbage integer.
* Renderbuffer: `GlFramebuffer.setup()` (read before changing it) attaches only a **texture** to
  `GL_COLOR_ATTACHMENT0` and never binds a renderbuffer, so there is no renderbuffer binding to
  corrupt; the FBO binding itself is saved and restored.

### 3. PixelDiff accuracy — **fixed**

* `PixelDiff.changed` now includes **`faceRegionMeasured`**.
* A missing/degenerate face rect no longer falls back to full-frame numbers. The face fields are
  `0` and `faceRegionMeasured = false`; the full-frame statistics stay in their own
  `frame*` fields.
* The stage treats `diff.faceRegionMeasured == false` as **measurement unavailable**
  (`SKIN_CHANGE_UNMEASURED`, reason `face_region_unavailable`) and never reports success.

### 4. Preview feedback persistence — **fixed**

* `notePreview(..., diff = null)` (an *unsampled* frame, throttled to ~1 Hz) no longer zeroes the
  deltas. The last valid measurement is retained.
* `Snapshot.measuredAtMs` / `hasMeasurement` are **separate from `renderedAtMs`**.
* `PillState` is driven by a retained measurement with its own freshness window (4 s), so the
  pill no longer oscillates between `LIVE` and `LIVE_NO_CHANGE` on alternate polls.
* New `noteMeasurementUnavailable()` keeps the last numbers when nothing was learned.

### 5. Diagnostic logging — **fixed (this was a real formatting bug)**

```kotlin
"lookAmount=%.2f ... saturation=%.2f " + "warmth=%.2f ... blemish=%.2f".format(...)   // shipped
```

`+` binds looser than `.format(...)`, so `format` was applied to the **second literal only**:
the first five placeholders stayed literal text and five of the eleven values were dropped.
Executed proof on the JVM:

```
BUGGY: lookAmount=%.2f brightness=%.2f exposure=%.2f contrast=%.2f saturation=%.2f warmth=1.00 ...
FIXED: lookAmount=1.00 brightness=2.00 exposure=3.00 contrast=4.00 saturation=5.00 warmth=6.00 ...
```

Now one parenthesised template, one call, all eleven values.

### 6. Shader regression protection — **fixed**

`.github/workflows/main.yml` ran `verify_effect_shaders.py` but never installed a GLSL compiler,
so every run printed *"static checks only"* and passed. Now:

* a new **`Install glslangValidator`** step (`apt-get install glslang-tools`) runs before the
  verification step and exports `GLSLANG_VALIDATOR`;
* the verification step sets **`GLSLANG_REQUIRED=1`**;
* the script **fails** when the compiler is missing instead of warning.

Proof of the failure path (`GLSLANG_REQUIRED=1`, no validator on `PATH`):

```
FAIL  glslangValidator available (GLSLANG_REQUIRED=1)  no GLSL compiler found ...
RESULT: 1099 checks, 1 FAILURES      exit=1
```

With a validator present: `RESULT: 1106 checks, 0 failures`, `exit=0`.

---

## 3. Test results — by category, with the limits stated

| Category | Status |
|---|---|
| **Python reference simulation** | ✅ `skin_pipeline_audit.py` PASS on 4 fixtures |
| **Real GLSL ES 1.00 compilation** (`glslangValidator`) | ✅ all 7 retouch shaders compile; 1106 checks |
| **Kotlin compilation** (`kotlinc` 2.4.21) | ✅ changed files: 0 errors |
| **Executed JVM behaviour** (production classes, real runs) | ✅ guard 12/12, feedback 10/10, skin grade pass |
| **Android Gradle build** | ❌ **NOT RUN — blocked** |
| **Android GPU / instrumented tests** | ❌ **NOT RUN — no device** |
| **Live preview / playback / exported MP4** | ❌ **NOT RUN — no device** |

### 3.1 Kotlin compilation (real compiler, real sources)

| Target | Errors |
|---|---|
| `RetouchRenderEngine.kt` + `RetouchShaders.kt` + `RetouchRenderFeedback.kt` | **0** |
| `RetouchStage.kt` + `RetouchPlans.kt` | **0** |
| `SkinRetouchReference.kt` | **0** |

Compiled against shape-accurate stubs for unmodified dependencies (the Android SDK is absent).
`StudioViewModel.kt`, the Compose overlay and the preview policies need kotlinx-serialization /
Compose, which are unavailable offline; their changes are 1–15 line additions, and the only
`Snapshot(...)` construction site uses the first five parameters, all still present.

### 3.2 Executed production code

**Export guard** — 12/12, real `SkinPlan.rendersSkin`:

```
PASS  null skin plan -> no skin work
PASS  all-zero skin plan -> no skin work
PASS  smooth>0 / lookAmount>0 / exposure-only / warmth-only / brightness-only / tint-only -> skin work
PASS  export, makeup-only, SKIN broken -> must NOT throw
PASS  export, beauty-only, SKIN broken -> must NOT throw
PASS  export, skin active, SKIN broken -> MUST throw
PASS  export, skin active, SKIN ok -> must NOT throw
```

**Preview feedback** — 10/10, real `RetouchRenderFeedback`:

```
PASS  measured change -> LIVE
PASS  unsampled frames keep LIVE (no flicker)
PASS  unsampled frames keep the delta (not zeroed)
PASS  measurement timestamp is separate from render timestamp
PASS  measured no-change -> LIVE_NO_CHANGE
PASS  unavailable keeps the last valid numbers
PASS  no face -> NO_FACE / inactive -> IDLE
```

**Skin grade** — real `SkinRetouchReference`, identity `maxDiff=0`, warm `mean=6.07`, bright
`mean=36.72`, background `bgPeak=0`. With `skinLookGrade` removed (pre-fix state): `mean=0.00`.

**`pixelDiff` windowing + y-flip** verified numerically (face window exact, full-frame diluted as
expected, texture row 0 maps to the frame-bottom window).

### 3.3 Verification suites

| Suite | Result |
|---|---|
| `verify_effect_shaders.py` (real compilation, `GLSLANG_REQUIRED=1`) | 1106 checks, 0 failures |
| `verify_gl_sampler_contract.py` | 37 / 37 |
| `verify_texture_units.py` | 60 / 60 |
| `skin_look_reference.py` | 49 / 49 |
| `skin_mask_reference.py` | 12 / 12 |
| `verify_retouch_export_parity.py` | 26 / 26 |
| `skin_pipeline_audit.py` | PASS (front / side / close-up) |

Measured on `front_face` (600×900): mask coverage 26.8 %, 82.6 % of the face at weight ≥ 0.5,
identity at intensity 0 = 0.0/255, HF energy 4.60 → 3.44 (−25.2 %), sweep 0.87 / 2.80 / 4.77.
Protected: eye 0.17, lip 0.01, background 0.00, hair 0.00.

---

## 4. Why the Android build and device tests did not run

Executed evidence, not an assumption:

```
$ ./gradlew --version
Downloading https://services.gradle.org/distributions/gradle-9.3.1-bin.zip
Exception in thread "main" javax.net.ssl.SSLHandshakeException: Remote host terminated the handshake
GRADLE EXIT=1

services.gradle.org   000      repo1.maven.org   000      dl.google.com   000
ANDROID_HOME=<unset>   no SDK directories   adb: not installed   emulator: not installed
```

The Gradle wrapper cannot download its distribution, both artifact repositories are unreachable,
and there is no Android SDK/NDK, no `adb` and no emulator. `./gradlew build`, the GPU/instrumented
tests, live preview and MP4 export therefore **cannot** be executed here, and no device-level
success is claimed.

What must run on hardware/CI before merge:

1. `./gradlew build` and `./gradlew test`
2. `SkinRetouchPixelDiffInstrumentedTest`, `SkinRetouchGpuPixelDiffInstrumentedTest`,
   `SkinRetouchDeviceScaleInstrumentedTest`, `FaceMeshRetouchDeviceTest`
3. Every preset in the live app: preview, playback, and an exported MP4 frame comparison

---

## 5. Files changed in this pass

| File | Change |
|---|---|
| `composition/gpu/RetouchStage.kt` | plan-driven export guard; face-region-strict measurement; `face_region_unavailable` reason; preset-log format fix |
| `retouch/video/RetouchPlans.kt` | `SkinPlan.rendersSkin` |
| `retouch/render/RetouchRenderEngine.kt` | `glIsEnabled` blend; attribute + array-buffer save/restore; strict face-region `PixelDiff`; no full-frame substitution |
| `retouch/RetouchRenderFeedback.kt` | retained measurement, separate `measuredAtMs`, non-flickering pill, `noteMeasurementUnavailable` |
| `toolchain/verify/verify_effect_shaders.py` | `GLSLANG_REQUIRED` hard failure; compiled-count assertion |
| `.github/workflows/main.yml` | install `glslang-tools`; run verification with `GLSLANG_REQUIRED=1` |

Earlier passes (unchanged here): `RetouchShaders.kt` (function order),
`SkinRetouchReference.kt` (grade mirror), `PreviewCompositionPolicy.kt`,
`PreviewCoveragePolicy.kt`, `StudioViewModel.kt`, `RetouchPreviewOverlay.kt`,
`SkinRetouchReferenceTest.kt`, `SkinRetouchPixelDiffInstrumentedTest.kt`.

No engine was added, no duplicate pipeline introduced, no existing feature removed.
