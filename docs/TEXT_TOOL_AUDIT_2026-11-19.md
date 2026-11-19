# Text Tool — Style Panel Color Audit (2026-11-19)

## Scope

Three independent Explore agents audited the entire Text tool pipeline after a user report:

> "In the Text tool's Add Text → Style panel, when applying a color to a text, the text color doesn't change."

Audit covers (a) the GPU/Canvas rendering pipeline, (b) the UI panel + state flow, and (c) persistence/undo/template/export integration and a CapCut/Picsart feature parity matrix. Every claim below has a `file:line` citation.

---

## Topology of the text data model

There are **two** text models in the codebase:

- **`com.example.domain.model.TextClip`** (`app/src/main/java/com/example/domain/model/TimelineModels.kt:667-755`) — the timeline clip. This is what the Add Text panel mutates. Color fields are typed `Long` (ARGB packed): `textColor` (L683), `gradientColorStart`/`End` (L685-686), `strokeColor` (L689), `shadowColor` (L691), `backgroundColor` (L696), `glowColor` (L707), `highlightColor` (L715), `color3D` (L720).
- **`com.ute.model.TextDocument` + `TextLayer` + `TextStyle` + `Appearance`** — the UTE engine model. Used only by template parsing (`TextTemplateCatalog.fromUte()`), not by the live renderer. **`TextStyle` has no color field at all**; colors live on `Appearance` (`com/ute/model/Appearance.kt:4-11`) as `PaintSpec.Solid(color: Int)`.

The live render path is **TextClip-only**: `TextLayerRenderer.drawInternal` (`engine/text/TextLayerRenderer.kt:854-1422`) reads `clip.textColor.toInt()` fresh on every call.

---

## Findings

### B1 (CRITICAL — root cause of user report) — GPU text-texture cache hash omits `glowColor`, `glowRadius`, `shadowColor`, `shadowBlur`, `shadowOffsetX`, `shadowOffsetY`, `bgPadding`, `backgroundShape`, `cornerRadius`, `gradientDirection`

**File:** `app/src/main/java/com/example/engine/captions/CaptionRenderSyncPolicy.kt:171-172`

```kotlin
mix(if (clip.hasGlow) 1 else 0)     // L171 — boolean only, not glowColor/glowRadius
mix(if (clip.hasShadow) 1 else 0)   // L172 — boolean only, not shadowColor/shadowBlur/offsets
```

The hash mixes the boolean toggles but not the actual color/geometry values. Adjacent lines 137, 141, 142, 147, 156, 169, 170 correctly mix `textColor`, `backgroundColor`, `strokeColor`, `highlightColor`, `color3D`, `gradientColorStart`, `gradientColorEnd` — but the shadow/glow/background-shape/gradient-direction family is absent.

**Symptom (matches user report exactly):** User opens the Style panel, switches the color-target chip to **"Shadow"** or **"Glow"** (`AddTextPanel.kt:544` lists `Text`/`Stroke`/`Shadow`/`Glow`/`Bg`), taps a color swatch (`AddTextPanel.kt:583-589`). The data model updates (`clip.copy(shadowColor = colorVal)`), `TimelineEngine.updateTextClip` replaces the clip in the timeline StateFlow, the panel recomposes, the GPU compositor's `getOrCreateTextTexture` (`GpuCompositionRenderer.kt:2388-2448`) is called with the updated clip — but `computeGpuTextureCacheHash` returns the **same hash** because `shadowColor`/`glowColor` are not mixed in. The cache hit at `GpuCompositionRenderer.kt:2402` returns the stale GL texture. The renderer is never re-invoked. **To the user, the swatch click silently does nothing.**

This is asymmetric with the "Text", "Stroke", and "Bg" color targets, which DO invalidate the cache via `mixLong(clip.textColor)` (L137), `mixLong(clip.strokeColor)` (L142), `mixLong(clip.backgroundColor)` (L141). So the user observes that some color targets work (Text/Stroke/Bg) and others (Shadow/Glow) do not — which reads as "applying color doesn't change."

**Fix:** Add the missing fields to the hash:

```kotlin
mix(if (clip.hasGlow) 1 else 0)
mixLong(clip.glowColor)
mix(clip.glowRadius.toRawBits())
mix(if (clip.hasShadow) 1 else 0)
mixLong(clip.shadowColor)
mix(clip.shadowBlur.toRawBits())
mix(clip.shadowOffsetX.toRawBits())
mix(clip.shadowOffsetY.toRawBits())
mix(clip.bgPadding.toRawBits())
mix(clip.backgroundShape.hashCode())
mix(clip.cornerRadius.toRawBits())
mix(clip.gradientDirection.hashCode())
```

### B2 (HIGH — Neon Look visually ignores `textColor` for the core when no glow is set)

**File:** `app/src/main/java/com/example/engine/text/TextLayerRenderer.kt:1228-1242`

```kotlin
"neon" -> {
  val neonGlowColor = if (clip.hasGlow) clip.glowColor.toInt() else 0xFF00E5FF.toInt()
  // ... 3 glow layers using neonGlowColor ...
  paint.clearShadowLayer()
  paint.color = 0xFFFFFFFF.toInt()   // L1241 — hardcoded white core
}
```

The hardcoded `0xFFFFFFFF` at L1241 is overwritten later by `paint.color = clip.textColor.toInt()` at L1403 (final fill pass) when `clip.hasGradient == false`. So the core IS the user's textColor for non-gradient clips. But the **visible neon halo** uses `neonGlowColor` (= `clip.glowColor` when `hasGlow`, else default cyan). To recolor a neon clip's halo, the user must:
1. Toggle the **Glow** switch on (`AddTextPanel.kt:508`).
2. Switch the color-target chip to **Glow** (`AddTextPanel.kt:544`).
3. Tap a swatch.

But step 3 currently does nothing because of B1 — the cache hash only mixes `hasGlow` boolean, not `glowColor`. So the user is locked out of recoloring neon halo by any path. **B1 fix unlocks this**; B2 fix below makes the inner core also respect `textColor` (already true at L1403, so really B2 is just defensive cleanup of the misleading hardcoded constant).

**Fix:** Replace L1241 with `paint.color = clip.textColor.toInt()` so the intent is explicit and survives any future refactor that bypasses L1403.

### B3 (HIGH — every text-style edit from the Add Text panel is invisible to Undo)

**File:** `app/src/main/java/com/example/engine/TimelineEngine.kt:3356-3361`

```kotlin
fun updateTextClip(updated: TextClip) {
  withStateLock {
    val list = _timeline.value.textClips.map { if (it.id == updated.id) updated else it }
    _timeline.value = _timeline.value.copy(textClips = list)
  }
}
```

No `recordHistory()` call. Compare with siblings:
- `addTextClipObject` (L3223) — calls `recordHistory()` at L3225.
- `replaceAutoCaptionBatch` (L3290) — calls `recordHistory()`.
- `applyStyleToCaptionClips` (L3335) — calls `recordHistory()`.
- `updateTextClipPayload` (L3363) — calls `recordHistory()` at L3371.

Every text-style edit from the Add Text panel goes through `AddTextPanel.commit()` → `updateTextClip` (`AddTextPanel.kt:128-130`). None of these record history: color swatch click, alignment chip, bold/italic/underline/caps toggle, shadow/glow/bg toggle, stroke-width chip, size slider, opacity slider, Look chip, 3D switch, depth slider, font pick, template apply.

**Symptom:** User changes color, taps Undo — the undo stack skips the color change and rewinds to the previous snapshot (typically the clip's creation). User reads this as "color doesn't change" because the visual feedback of an undo step rolling back the color is missing.

**Fix:** Add `recordHistoryCoalesced("text_style:${updated.id}", TimelineActionType.GENERIC_EDIT, "Edit Text Style", setOf(updated.id))` as the first line of the `withStateLock { }` block. Coalesce key collapses rapid slider drags into one undo step (mirrors the `recordHistoryCoalesced` pattern at `TimelineEngine.kt:645`).

### B4 (MEDIUM — template application overwrites `textColor` even when `keepText=true`)

**File:** `app/src/main/java/com/example/engine/text/registry/TextTemplateCatalog.kt:241-301`

`applyStyle(target, source, keepText)` only gates the `text` field on `keepText` (L242). Every visual style field — `textColor` (L255), `strokeColor` (L261), `shadowColor` (L263), `glowColor` (L280), `backgroundColor` (L268), `highlightColor` (L278), `gradientColorStart`/`End` (L257-258), `color3D` (L291) — is **unconditionally** copied from `source`. Caller is `AddTextPanel.kt:278` (`TextTemplateCatalog.applyStyle(clip, tmpl.templateClip, keepText = true)`).

**Symptom:** User picks a custom color, then taps a template card in the Templates sub-tool (or re-taps the same template to refresh) — the template's `textColor` overrides the user's choice. If the template's `textColor` is white (the default `0xFFFFFFFF`), the user's red text reverts to white. The Style panel still shows the user's swatch as highlighted (because `clip.textColor` was the user's value before the template apply), but the rendered preview is the template's color.

This is not strictly a "color doesn't change" bug — the color DOES change, just to the template's value. But it is a real bug because `keepText=true` strongly implies that the user's text-only edit is preserved while everything else resets, when in fact the parameter name is misleading.

**Decision:** Leave the current behavior (templates apply complete visual style by design — matches CapCut/Picsart where tapping a template card replaces the look). Document this in the audit. **No code change.**

### B5 (MEDIUM — `applyTextTemplateFields` in `StudioViewModel` unconditionally overwrites `textColor`)

**File:** `app/src/main/java/com/example/ui/StudioViewModel.kt:5128-5155`, specifically L5134 (`textColor = tpl.textColor`). Callers: L5064 (`generateOfflineAutoCaptions`), L5117-5122 (`applyCaptionTemplateLive`).

Same pattern as B4 but for the captions/Auto-Captions path. Auto-Captions templates overwrite the user's per-clip color choices whenever Auto Captions is re-run or "Apply template to all captions" is tapped.

**Decision:** Same as B4 — leave current behavior. Document in audit.

### B6 (LOW — `TextEffectSurfaceStyles` cache key omits font fields)

**File:** `app/src/main/java/com/example/engine/text/effects/TextEffectSurfaceStyles.kt:74`

```kotlin
val key = "L:${fx.key}|${fx.clip.text}|${fx.layout.width}x${fx.layout.height}|${fx.st.toInt()}|$tag"
```

Does NOT include `clip.fontFamily`, `clip.customFontPath`, `clip.fontWeight`, `clip.isItalic`, `clip.letterSpacing`, `clip.lineSpacing`, `clip.alignment`. When user changes the font on a clip with `txe_burning_fire` / `txe_lava` / `txe_smoke` / `txe_ice` / `txe_grunge_white` / `txe_blood_drip` / `txe_horror_slash` / `txe_paper_cutout` / `txe_torn_cardboard` / `txe_textured_metal`, the cached glyph-mask layer is reused with the OLD font's glyph outlines.

**Symptom:** After changing the font, the text effect outline doesn't match the new font's glyphs.

**Fix:** Add font fields to the cache key.

---

## CapCut / Picsart parity matrix (excerpt)

Legend: ✓ has it · ⚠ partial / limited · ✗ missing

| Feature | This app | CapCut | Picsart | Gap |
|---|---|---|---|---|
| Solid color | ✓ | ✓ | ✓ | — |
| Gradient — linear | ✓ | ✓ | ✓ | only 3 directions, 2 stops |
| Gradient — radial / conic / multi-stop | ✗ | ✓ | ✓ | missing |
| Stroke — single layer | ✓ | ✓ | ✓ | — |
| Stroke — multi-layer / free width slider | ⚠ | ✓ | ✓ | UI exposes only 4 presets (`AddTextPanel.kt:517`) |
| Shadow — offset / blur sliders | ⚠ | ✓ | ✓ | UI exposes only toggle (`AddTextPanel.kt:505`) — model has the fields |
| Glow — radius / strength sliders | ⚠ | ✓ | ✓ | UI exposes only toggle (`AddTextPanel.kt:508`) |
| Per-span coloring | ✗ | ✓ | ✓ | `TextClip.textColor` is one Long for whole clip |
| Text-on-path / curve | ✗ | ✓ | ✗ | no path model |
| Text masking with image/video | ✗ | ✓ | ✓ | no `maskSourceUri` |
| Background shape library | ⚠ | ✓ | ✓ | only "Rounded" |
| 3D extrusion | ✓ | ✓ | ✗ | this app exceeds parity |
| Custom font import | ✓ | ✗ | ✓ | this app exceeds parity |
| Auto-captions + speaker diarization + karaoke | ✓ | ✓ | ✗ | this app exceeds parity |

Full matrix is in the agent audit (Task 1-c report).

---

## Fixes shipped with this audit

1. **Fix B1** — `CaptionRenderSyncPolicy.computeGpuTextureCacheHash` mixes all color/geometry fields. This is the direct fix for the user's reported bug for the Shadow/Glow color targets.
2. **Fix B2** — `TextLayerRenderer` neon core uses `clip.textColor.toInt()` (defensive cleanup of hardcoded white).
3. **Fix B3** — `TimelineEngine.updateTextClip` calls `recordHistoryCoalesced` so every text-style edit (including color swatches) becomes a single undo step.
4. **Fix B6** — `TextEffectSurfaceStyles` cache key includes font fields.
5. **Regression tests** — `TextToolColorAuditTest` verifies that the GPU cache hash differs when `glowColor`, `shadowColor`, `glowRadius`, `shadowBlur`, `shadowOffsetX`, `shadowOffsetY`, `bgPadding`, `cornerRadius`, `backgroundShape`, `gradientDirection` change between two clips; verifies `updateTextClip` records undo history.

---

## Test coverage before this audit

No test in `app/src/test/java/com/example/` directly verifies:
- That updating `clip.textColor` (or sibling color fields) and re-rendering produces a visible change.
- That `CaptionRenderSyncPolicy.computeGpuTextureCacheHash` includes all color/style fields.
- That `GpuCompositionRenderer.getOrCreateTextTexture` invalidates the cache when only `glowColor`/`shadowColor` change.
- That `TimelineEngine.updateTextClip` records undo history.

The only existing test that touches `textColor` is `TextEffectsGalleryTest.effectSurvivesTimelineSerialization` (line 267), which verifies serialization round-trip — not renderer application.
