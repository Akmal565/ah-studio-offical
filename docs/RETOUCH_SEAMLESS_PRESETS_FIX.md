# Retouch Seamless Presets Fix — presets always render on the real face, light looks stay exclusive

Follow-up device report (2026-11-06, two screenshots, after `025c9ae`):

1. **Presets "sometimes apply, sometimes not"** — retouch tools work intermittently; during
   playback the effect and the face visibly separate ("face or mask alag alag show hoty han").
2. **Light presets pile into one blob** — tapping every Relighting card accumulated ALL look
   intensities into one lighting state, rendered as a bright overlay in front of the face.
3. **The dashed rectangle around the head reads as a mask** — the preview overlay's cyan
   boundary looked like another pasted-on layer. CapCut shows nothing on the face while
   retouching: pixels change, UI stays out.

## Root causes

1. **Face-slot key churn silently unbound presets** (`RetouchFrameProcessor.buildPlan`):
   preset state is stored per face slot key, but a slot's key legitimately changes over time —
   `FaceIdentityTracker` expires a slot after 3s without a detection (`SLOT_TTL_US`) and issues
   a fresh key on re-detection; a fast head move past `MAX_SLOT_DISTANCE` does the same; the
   box-level fallback path (`RetouchDetection.meshesAt`) keys faces by per-frame index. When
   the stored key no longer matched any detected face, the lookup missed and the plan simply
   skipped the face: the panel kept showing "applied" while the video rendered untouched (or
   the effect flickered off when detection gaps exceeded the 250ms preview hold).

2. **Relighting look presets were additive** (`StudioViewModel.applyRetouchPreset`): skin
   presets had replace-look semantics (`replaceSkinLook`), relighting had none — five look
   cards could all be checked at once and their intensities summed
   (`PortraitLightingEngine`: `relighting + presetStrength + relight_3d`, plus every direct
   tone tool), which the pre-`025c9ae` renderer then drew as one giant bright disc.

3. **The dashed preview boundary was visible decoration on the face**
   (`RetouchPreviewOverlay`): drawn only in the UI layer (never in the compositor/export), but
   to the user it is indistinguishable from a "mask pasted on the face".

## Fixes

- **Single-face key alias** (`RetouchFrameProcessor.retouchPresetAlias`): when the frame
  contains EXACTLY ONE detected face, any non-primary, non-identity state entry binds to it
  (most-edited entry wins; deterministic weight + key tiebreak). There is nobody else the
  settings could belong to, so a key churn can no longer silence an applied preset. With two
  or more detected faces the strict per-key binding is unchanged — settings must never jump
  between two real people (locked by `namedFaceBindingNeverSwitchesBetweenPeople`, now with
  two meshes).
- **Relighting looks are mutually exclusive** (`RetouchPresets.LIGHT_LOOK_TOOLS`,
  `replaceLightLook`, `isLightLookActive`): tapping Studio/Soft/Directional/Cinematic/Natural/
  3D Relight replaces the previous look (its key is removed, its badge clears) — the CapCut
  "one light at a time" contract. Direct tone tools (Face Exposure, Portrait Contrast,
  Background Balance, Face Light, Shadow/Highlight, Temperature) stay additive and survive
  look switches. `applyRetouchPreset` runs the same
  `replaceSkinLook -> replaceLightLook -> applyToState` chain in ONE commit (one undo step);
  the Relighting gallery badge now uses the look contract.
- **The dashed face boundary is gone** (`RetouchPreviewOverlay`): the overlay now draws only
  the multi-face selection chips (2+ faces), the Original badge and the Live-preview pill —
  nothing on or around the face itself.

## Verification

- JVM: `RetouchEngineTest` (single-face alias, most-edited pick, strict multi-face),
  `RetouchPresetsTest` (look replacement on top of a previous look, exclusive badge per look,
  direct-tone survival, every look renders an active lighting pass through `buildPlan`).
- `toolchain/verify/verify_effect_shaders.py`: 987 checks, 0 failures (shader + mask
  coordinate + binder contracts untouched and green).
- Full `com.example.engine.retouch.*` suite: 116 tests, 0 failures.
