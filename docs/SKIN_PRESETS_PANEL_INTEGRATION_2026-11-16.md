# Skin presets: UI integration, presets adjustment, lightweight panel, de-duplication

Scope: the Skin Presets row of the Retouch panel (`RetouchPanel` → `SkinLookSection`), the ten
adjustment sliders of the selected preset, the preset tap/reset path, and the status of the
"apply preset → adjust → render" chain for preview **and** export.

## 1. What was already correct (verified, not assumed)

The rendering chain was locked before this pass and still is:

```
panel tap / slider
  → RetouchFaceState.skinLook + skinAdjust   (per face, persisted in VideoClip.retouchJson)
    → SkinLookPresets.resolve (recipe + overrides)
      → SkinRetouchEngine.buildForFace → SkinPlan
        → SkinUniforms.floats → SKIN_FS uniforms
          → RetouchFrameProcessor.buildPlan (ONE evaluation for preview AND export)
```

Evidence re-run for this change:

| check | result |
|---|---|
| `toolchain/verify/run_skin_panel_logic_tests.sh` (new) | 74 pass, 0 fail, 0 skip (+1 documented harness limitation) |
| `toolchain/verify/verify_retouch_export_parity.py` | 37 checks, 0 failures |
| `toolchain/verify/verify_effect_shaders.py` | 1108 checks, 0 failures |
| `toolchain/verify/verify_shader_parity.py` / `verify_render_contract.py` | 55 / 52 checks, 0 failures |
| `toolchain/verify/skin_look_reference.py` | 49 checks, 0 failures |
| `toolchain/verify/verify_texture_units.py` | 60 checks, 0 failures |
| `toolchain/verify/verify_workflow_shell.py` | 413 checks, 2 failures (both pre-existing on the base commit, unrelated) |

Preset-apply semantics were additionally proven **byte-identical** to the previous commit for all
130 catalog presets (130-line state dump diffed before/after this patch: no difference).

## 2. Defects found by the new tests

1. **Two preset cards rendered the same swatch.** `SkinLookPanel.swatchRgb` was written from the
   nine original looks only; `Smooth Skin` and `Professional Skin` share their grade terms
   (brightness 0.08, no warmth/tint/tone) and differ only in texture, so their legend dots were
   the identical colour `#d3a688`. The swatch now includes the texture terms (saturation,
   contrast, smoothing-vs-detail veil) and all 17 swatches are distinct - locked by
   `everySwatchIsADistinctInGamutColour`.
2. **Master Strength lost values above 100% through the store path.** `RetouchToolStores.write`
   clamped with `tool.clamp()`, and the catalog declares `master` with `max = 1f` while the slider
   writes 0..2. The slider setter (`setRetouchMaster`) and the preset path now agree on the ONE
   0..2 range (`RetouchSliderMapping.MASTER_ENGINE_MAX`); locked by
   `masterStrengthWritesTheTwoStopRangeAndResetsToOne`.
3. **Reset was not symmetric with the sliders for hair/colour tools.** `resetRetouchTool` removed
   the intensity and the ARGB for *every* hair tool, so resetting `Hair Shine` silently wiped the
   user's hair colour. Removal is now store-driven and only a colour tool clears the hair ARGB;
   locked by `removingAHairColourToolClearsTheHairArgbButOtherHairToolsDoNot`.
4. **Every gallery thumbnail was drawn ~4% squashed.** The painter maps a 100x64 design grid
   (1.5625:1) into the card canvas, but `ToolCard` declared `aspectRatio(1.5f)`. The two axes were
   therefore scaled differently and anything sized with the stroke unit (circles, arcs, brush
   marks) came out as an ellipse. The card now takes `RetouchThumbGrid.ASPECT_RATIO`; locked by
   `RetouchThumbGridAndBrushDefaultsTest`.
5. **A skin value that no recipe describes badged a catalog card.** The old badge compared the
   stored intensity with the config value and returned "not applied" only when it *differed* from
   a key the config writes, so a hand-set `smooth = 0.6` looked like "the Smooth preset" as long
   as the config's own key was also in the map. The rule is now explicit and tested both ways:
   the skin map must BE a recipe (`RetouchPresets.isSkinLookActive`) for a SKIN card to check,
   while every other category keeps the honest per-tool intensity badge.

## 3. Hardcode / duplication removed

| duplicated rule | copies before | single source now |
|---|---|---|
| slider position, readout, slider→engine value, "is edited" | 4 private functions in `RetouchPanel.kt` + 2 ranges in `SkinLookPresets` | `RetouchSliderMapping` (+ `RetouchSliderMappingTest`) |
| skin adjustment keys / labels / signed set / clamps | 4 separate declarations in `SkinLookPresets.kt` | one `ADJUSTMENTS` table; keys, labels, signed set and `rangeOf()` derived |
| preset card swatch formula | inline in `SkinLookControls.kt` | `SkinLookPanel.swatchRgb` |
| slider position + readout of the ten skin controls | inline in `SkinLookControls.kt` | `SkinLookPanel.SliderRow` |
| tool store dispatch (which map a tool writes, lip vs eyes, hair ARGB, cleanup/advanced) | 4 copies (`applyToState`, `removePreset`, `setRetouchTool`, `resetRetouchTool`) + 1 in a test | `RetouchToolStores` (+ `RetouchToolStoresTest`) |
| face label (`primary` → `Face 1`, `face_2` → `Face 2`) | `RetouchPanel` + preview overlay | `RetouchPanelFormat.faceLabel` |
| colour-swatch palettes | hardcoded `when` over tool ids in the composable | `RetouchPanelFormat.paletteFor(tool)` (catalog-driven, `Long` ARGB) |
| "is this card applied?" (skin recipe vs skin look vs light look vs plain intensity) | private `toolIsApplied` in the composable + `SkinLookPresets.isActive` + `RetouchPresets.isLightLookActive`, none reachable by a test | `RetouchBadges` (+ `RetouchBadgesTest`) |
| tool value read for the slider/badge | a 5th hand-written copy of the dispatch inside `RetouchPanel.kt` | `RetouchToolStores.intensityOf` |
| colour store ids (`lips` / `makeup` / `hair`) | string literals in the composable **and** in `StudioViewModel.setRetouchColor` | `RetouchToolStores.STORE_*` |
| brush 0.7 / 0.8 / 0.035 magic numbers | 4 call sites, three different meanings, unnamed | `RetouchBrushDefaults` (`STYLE_ARM_INTENSITY`, `BRUSH_ARM_INTENSITY`, `STROKE_RADIUS`) |
| thumbnail design grid 100x64 + card aspect ratio | `x / 100f * size.width` literals in the painter, `aspectRatio(1.5f)` on the card | `RetouchThumbGrid` (the card now uses `ASPECT_RATIO`) |
| slider travel / neutral (skin adjustment row) | re-declared in `SkinLookPanel` | derived from `RetouchSliderMapping.SLIDER_MAX` |

## 4. Panel weight

- The preset row is a **`LazyRow` with stable keys**; the old `Row` + `horizontalScroll` composed
  and drew all 17 vector swatches, inside the panel's vertical scroll, on every slider tick.
- `presetCards` / `sliderRows` are `remember(face)`-keyed, so a slider tick rebuilds only the
  value that changed instead of re-deriving every card label, badge and swatch.
- The adjustment block is not composed at all when no preset is active (no dead sliders).
- Card labels/readouts come from the model, so no per-frame string building in the composable.

## 5. Tests added

- `app/src/test/.../retouch/skin/SkinLookPanelModelTest.kt` (16): slider rows/order/labels/signed
  flags, slider↔value inverse, readout format, exactly-one applied card, intensity-0 selection,
  swatch distinctness/in-gamut/tone response, panel↔engine value round trip for every preset and
  key, per-face independence.
- `app/src/test/.../retouch/core/RetouchSliderMappingTest.kt` (9): neutral position, range
  agreement, inverse mapping, signed centring, master 0..2, clamping, readout, "is edited", and the
  slider→store round trip - for **every** catalog tool.
- `app/src/test/.../retouch/core/RetouchToolStoresTest.kt` (11): write→read→remove for every tool,
  lip/eyes split, clamping, identity restoration, colour/style clearing, clip-level cleanup and
  advanced stores, master reset to 100%, colour-store routing.
- `app/src/test/.../retouch/core/RetouchBadgesTest.kt` (7): the `"smooth"` id collision between the
  catalog tool and the skin-look table (the two entry points never cross-badge), per-tool badges
  for every non-preset tool, master's neutral of 1.0, exactly-one skin recipe badge and clearing
  on drift, exclusive light looks plus the selected-light case, exactly-one look-row badge, and
  `isEdited` agreeing with the slider law for every tool.
- `app/src/test/.../retouch/core/RetouchThumbGridAndBrushDefaultsTest.kt` (5): the grid ratio,
  exact grid mapping, the retired `1.5f` card ratio being flagged as distorted, the three brush
  constants being distinct and in-domain, and radius validity (NaN/inf/0/negative/too-wide).
- `RetouchToolStoresTest` gained a colour-store round trip mirroring `setRetouchColor` →
  `currentColorOf` for every colour tool, so the store ids cannot drift between the three files.
- `app/src/androidTest/.../ui/retouch/SkinLookPresetsInstrumentedTest.kt` (device): drives the REAL
  panel through all 17 look cards - tap → `skinLook` + JSON, the ten sliders → `skinAdjust`
  through `SkinLookPanel.sliderToValue`, both ends of every slider's travel read back through the
  ViewModel, Intensity 0 keeping the selection, and Clear returning identity - 17 times over.

## 6. How to run

```bash
# plain JVM (no Gradle / Android SDK): compiles the shipping sources + the suites above
toolchain/verify/run_skin_panel_logic_tests.sh

# CI: .github/workflows/main.yml AND .github/workflows/postpatch-verify.yml run the same script
#     before Gradle (so the PR fast path gates too), then
#     ./gradlew test covers the real-kotlinx-serialization project round trip and Compose UI,
#     and :app:assembleDebugAndroidTest compiles the instrumented look test above.
python3 toolchain/verify/verify_retouch_export_parity.py
```

Known harness limitation (reported explicitly, never skipped): the project-JSON round trip
(`SkinLookPresetsTest.thePresetAndItsAdjustmentsSurviveAProjectRoundTrip`) needs the real
kotlinx-serialization library, which the Gradle-free harness stubs; it runs in `./gradlew test`.
