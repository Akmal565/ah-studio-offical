package com.example.engine.retouch.lighting

import com.example.engine.retouch.core.RetouchCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RELIGHTING WORKSPACE verification (spec: 18 presets in one row, genuine parameter-driven
 * previews, two-column 0..100 sliders correctly mapped to the real engine parameters, real
 * color picker). Locks the data-driven layer at JVM level:
 *
 *  1. the preset catalog carries all 18 required presets in the EXACT required order;
 *  2. every preset binds to a real engine tool (LOOK = positional profile, TONE = real config);
 *  3. every 0..100 slider mapping round-trips inside the documented engine clamps;
 *  4. the HSV color bridge round-trips the light colors the presets use.
 */
class RelightWorkspaceMathTest {

  // --- 1. the 18 presets, exact order -------------------------------------------------------------

  private val requiredOrder = listOf(
    "AI Relighting", "Face Relight", "Shadow Recovery", "Highlight Control",
    "Studio Light", "Soft Light", "Directional Light", "Cinematic", "Natural Light",
    "3D Light", "Background Light", "Face Exposure", "Portrait Contrast", "Light Temp",
    "Warm Light", "Cool Light", "Bright Light", "Portrait Light",
  )

  @Test
  fun `catalog carries all 18 presets in the exact required order`() {
    assertEquals(18, RelightPresetCatalog.PRESETS.size)
    assertEquals(requiredOrder, RelightPresetCatalog.PRESETS.map { it.label })
    // No duplicates: 18 distinct tool bindings.
    assertEquals(18, RelightPresetCatalog.PRESETS.map { it.toolId }.distinct().size)
  }

  @Test
  fun `look presets are exactly the 9 positional looks and tone presets the 9 grades`() {
    val looks = RelightPresetCatalog.PRESETS.filter { it.kind == RelightPresetCatalog.Kind.LOOK }
    val tones = RelightPresetCatalog.PRESETS.filter { it.kind == RelightPresetCatalog.Kind.TONE }
    assertEquals(
      setOf("studio", "soft", "directional", "cinematic", "light_natural", "relight_3d",
        "warm_light", "cool_light", "portrait_light"),
      looks.map { it.toolId }.toSet(),
    )
    assertEquals(9, looks.size)
    assertEquals(9, tones.size)
  }

  // --- 2. every preset binds to a real engine configuration ---------------------------------------

  @Test
  fun `every preset binds to a real catalog tool and real configuration`() {
    assertTrue(RelightPresetCatalog.allBound())
    for (spec in RelightPresetCatalog.PRESETS) {
      assertNotNull("catalog tool missing for ${spec.toolId}", RetouchCatalog.toolOf(spec.toolId))
      when (spec.kind) {
        RelightPresetCatalog.Kind.LOOK -> {
          assertNotNull("look profile missing for ${spec.toolId}", RelightPresetCatalog.profileOf(spec.toolId))
        }
        RelightPresetCatalog.Kind.TONE -> {
          assertNull("tone preset ${spec.toolId} must not carry a positional profile", RelightPresetCatalog.profileOf(spec.toolId))
        }
      }
    }
  }

  @Test
  fun `look profiles stay inside the light editor clamps`() {
    for (spec in RelightPresetCatalog.PRESETS) {
      val p = RelightPresetCatalog.profileOf(spec.toolId) ?: continue
      assertTrue("${spec.toolId} radius", p.radius in RelightSliderMath.RADIUS_MIN..RelightSliderMath.RADIUS_MAX)
      assertTrue("${spec.toolId} spreadX", p.spreadX in RelightSliderMath.SPREAD_MIN..RelightSliderMath.SPREAD_MAX)
      assertTrue("${spec.toolId} spreadY", p.spreadY in RelightSliderMath.SPREAD_MIN..RelightSliderMath.SPREAD_MAX)
      assertTrue("${spec.toolId} feather", p.feather in RelightSliderMath.FEATHER_MIN..1f)
      assertTrue("${spec.toolId} falloff", p.falloff in 0f..1f)
      assertTrue("${spec.toolId} intensity", p.intensity in 0f..RelightSliderMath.INTENSITY_MAX)
      assertTrue("${spec.toolId} rotation", p.rotation in RelightSliderMath.ROTATION_MIN..RelightSliderMath.ROTATION_MAX)
      assertTrue("${spec.toolId} temperature", p.temperature in RelightSliderMath.TEMPERATURE_MIN..RelightSliderMath.TEMPERATURE_MAX)
    }
  }

  // --- 3. slider mappings round-trip inside the engine clamps -------------------------------------

  private fun roundTrips(
    fromSlider: (Float) -> Float,
    toSlider: (Float) -> Float,
    min: Float,
    max: Float,
    name: String,
  ) {
    // A monotone slider position always lands back on itself (within display precision).
    for (s in listOf(0f, 25f, 50f, 75f, 100f)) {
      assertEquals("$name@${s.toInt()}", s, toSlider(fromSlider(s)), 0.01f)
    }
    // Engine endpoints are reachable exactly.
    assertEquals(min, fromSlider(0f), 1e-4f)
    assertEquals(max, fromSlider(100f), 1e-4f)
    // Overshoot clamps instead of pushing an illegal value into the render state.
    assertEquals(min, fromSlider(-30f), 1e-4f)
    assertEquals(max, fromSlider(140f), 1e-4f)
  }

  @Test
  fun `radius mapping round-trips and clamps to 0_03 to 0_95`() {
    roundTrips(RelightSliderMath::radiusFromSlider, RelightSliderMath::radiusToSlider,
      RelightSliderMath.RADIUS_MIN, RelightSliderMath.RADIUS_MAX, "radius")
    assertEquals(100f, RelightSliderMath.radiusToSlider(0.95f), 1e-4f)
    assertEquals(0f, RelightSliderMath.radiusToSlider(0.03f), 1e-4f)
  }

  @Test
  fun `spread mapping round-trips and clamps to 0_05 to 3`() {
    roundTrips(RelightSliderMath::spreadFromSlider, RelightSliderMath::spreadToSlider,
      RelightSliderMath.SPREAD_MIN, RelightSliderMath.SPREAD_MAX, "spread")
  }

  @Test
  fun `feather mapping round-trips and clamps to 0_02 to 1`() {
    roundTrips(RelightSliderMath::featherFromSlider, RelightSliderMath::featherToSlider,
      RelightSliderMath.FEATHER_MIN, 1f, "feather")
  }

  @Test
  fun `falloff and intensity mappings round-trip`() {
    roundTrips(RelightSliderMath::falloffFromSlider, RelightSliderMath::falloffToSlider, 0f, 1f, "falloff")
    roundTrips(RelightSliderMath::intensityFromSlider, RelightSliderMath::intensityToSlider,
      0f, RelightSliderMath.INTENSITY_MAX, "intensity")
  }

  @Test
  fun `rotation mapping round-trips across the full 360 degrees`() {
    roundTrips(RelightSliderMath::rotationFromSlider, RelightSliderMath::rotationToSlider,
      RelightSliderMath.ROTATION_MIN, RelightSliderMath.ROTATION_MAX, "rotation")
    // Slider 50 == 0 degrees (neutral).
    assertEquals(0f, RelightSliderMath.rotationFromSlider(50f), 1e-4f)
  }

  @Test
  fun `temperature mapping round-trips across warm and cool`() {
    roundTrips(RelightSliderMath::temperatureFromSlider, RelightSliderMath::temperatureToSlider,
      RelightSliderMath.TEMPERATURE_MIN, RelightSliderMath.TEMPERATURE_MAX, "temperature")
    assertEquals(0f, RelightSliderMath.temperatureFromSlider(50f), 1e-4f)
  }

  @Test
  fun `position mapping switches range with the light mode`() {
    // Manual mode maps the -0.5..1.5 vUv range (beyond-frame placement allowed).
    roundTrips(
      { RelightSliderMath.positionFromSlider("manual", it) },
      { RelightSliderMath.positionToSlider("manual", it) },
      RelightSliderMath.POSITION_MIN, RelightSliderMath.POSITION_MAX, "pos-manual",
    )
    // Face mode maps the face-width offset range -4..4.
    roundTrips(
      { RelightSliderMath.positionFromSlider("face", it) },
      { RelightSliderMath.positionToSlider("face", it) },
      RelightSliderMath.OFFSET_MIN, RelightSliderMath.OFFSET_MAX, "pos-face",
    )
  }

  @Test
  fun `face-level softness and range mappings round-trip`() {
    roundTrips(RelightSliderMath::softnessFromSlider, RelightSliderMath::softnessToSlider, 0f, 1f, "softness")
    roundTrips(RelightSliderMath::rangeFromSlider, RelightSliderMath::rangeToSlider,
      0f, RelightSliderMath.ELEVATION_MAX, "range")
    assertEquals(90f, RelightSliderMath.rangeFromSlider(100f), 1e-4f)
  }

  // --- 4. HSV color bridge round-trips ------------------------------------------------------------

  @Test
  fun `color bridge round-trips the preset light colors`() {
    val colors = listOf(
      0xFFFFFFL, 0xFFE9D5B8L, 0xFFD0E4FFL, 0xFFFFD9A0L, 0xFFB8C6FFL,
      0xFFFFC4D0L, 0xFFA8F0C0L, 0xFFFFB46BL, 0x000000L,
    )
    for (argb in colors) {
      val (h, s, v) = RelightColorMath.argbToHsv(argb)
      val back = RelightColorMath.hsvToArgb(h, s, v)
      // Float32 HSV inherently carries up to 1/255 per channel; the picker commits the
      // computed value, so visual identity (max +-1 per channel) is the correct contract.
      fun ch(c: Long, shift: Int) = ((c shr shift) and 0xFFL).toInt()
      assertEquals("r of 0x%06X".format(argb), ch(argb, 16).toFloat(), ch(back, 16).toFloat(), 1f)
      assertEquals("g of 0x%06X".format(argb), ch(argb, 8).toFloat(), ch(back, 8).toFloat(), 1f)
      assertEquals("b of 0x%06X".format(argb), ch(argb, 0).toFloat(), ch(back, 0).toFloat(), 1f)
    }
  }

  @Test
  fun `color bridge produces white for neutral and keeps warm and cool apart`() {
    val white = RelightColorMath.argbToHsv(0xFFFFFFL)
    assertEquals(0f, white.second, 1e-4f)
    assertEquals(1f, white.third, 1e-4f)
    val warm = RelightColorMath.hsvToArgb(30f, 0.5f, 1f)
    val cool = RelightColorMath.hsvToArgb(210f, 0.5f, 1f)
    assertFalse(warm == cool)
    // Hue wraps at 360 without drifting.
    assertEquals(RelightColorMath.hsvToArgb(0f, 1f, 1f), RelightColorMath.hsvToArgb(720f, 1f, 1f))
  }
}
