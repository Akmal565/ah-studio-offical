package com.example.engine.effects.master

import com.example.domain.model.EffectClip
import com.example.domain.model.EffectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the per-preset parameter plumbing for the Color & Film looks: the wire codec
 * ([EffectParamsCodec]), the [EffectClip.paramsJson] round-trip, and the registry contract
 * that every film look declares exactly the parameters its shader branch consumes.
 */
class EffectParamsCodecTest {

  private val kodakSpecs = listOf(
    EffectParamSpec("depth", "Color Depth", 0.55f),
    EffectParamSpec("highlights", "Highlights", 0.55f),
    EffectParamSpec("shadows", "Shadows", 0.5f),
    EffectParamSpec("grain", "Grain", 0.35f)
  )

  @Test
  fun encode_isDeterministicAndSorted() {
    val a = EffectParamsCodec.encode(mapOf("grain" to 0.4f, "depth" to 0.6f))
    val b = EffectParamsCodec.encode(mapOf("depth" to 0.6f, "grain" to 0.4f))
    assertEquals(a, b)
    assertEquals("depth=0.6;grain=0.4", a)
  }

  @Test
  fun encode_emptyIsNull() {
    assertNull(EffectParamsCodec.encode(emptyMap()))
  }

  @Test
  fun decode_roundTripsAndSkipsMalformed() {
    val decoded = EffectParamsCodec.decode("depth=0.6;grain=0.4")
    assertEquals(0.6f, decoded["depth"]!!)
    assertEquals(0.4f, decoded["grain"]!!)
    // Malformed pairs are skipped, never thrown.
    assertTrue(EffectParamsCodec.decode("=0.5;nonsense;;depth=0.7").containsKey("depth"))
    assertEquals(0.7f, EffectParamsCodec.decode("=0.5;nonsense;;depth=0.7")["depth"]!!)
    // Values are clamped into 0..1.
    assertEquals(1f, EffectParamsCodec.decode("depth=1.7")["depth"]!!)
    assertEquals(0f, EffectParamsCodec.decode("depth=-0.5")["depth"]!!)
  }

  @Test
  fun decode_nullAndBlankGiveEmpty() {
    assertTrue(EffectParamsCodec.decode(null).isEmpty())
    assertTrue(EffectParamsCodec.decode("").isEmpty())
    assertTrue(EffectParamsCodec.decode("  ").isEmpty())
  }

  @Test
  fun resolveForClip_nullJsonGivesSpecDefaults() {
    val resolved = EffectParamsCodec.resolveForClip(kodakSpecs, null)
    assertEquals(listOf(0.55f, 0.55f, 0.5f, 0.35f), resolved)
  }

  @Test
  fun resolveForClip_overridesDefaultsAndKeepsSpecOrder() {
    val clip = EffectClip(effectType = EffectType.FILM_KODAK, paramsJson = "grain=0.9;depth=0.2")
    val resolved = EffectParamsCodec.resolveForClip(kodakSpecs, clip)
    assertEquals(listOf(0.2f, 0.55f, 0.5f, 0.9f), resolved)
  }

  @Test
  fun encodeFromValues_roundTripsThroughResolve() {
    val values = listOf(0.1f, 0.2f, 0.3f, 0.4f)
    val json = EffectParamsCodec.encodeFromValues(kodakSpecs, values)
    val clip = EffectClip(effectType = EffectType.FILM_KODAK, paramsJson = json)
    assertEquals(values, EffectParamsCodec.resolveForClip(kodakSpecs, clip))
  }

  @Test
  fun encodeFromValues_shortListFillsSpecDefaults() {
    val json = EffectParamsCodec.encodeFromValues(kodakSpecs, listOf(0.1f))
    val clip = EffectClip(effectType = EffectType.FILM_KODAK, paramsJson = json)
    assertEquals(listOf(0.1f, 0.55f, 0.5f, 0.35f), EffectParamsCodec.resolveForClip(kodakSpecs, clip))
  }

  /**
   * Registry contract: every film look declares exactly 4 parameters (the shader consumes a
   * vec4) with unique, non-blank ids and 0..1 defaults — and every other category declares none,
   * so the panel only renders adjustment sliders where a real shader branch consumes them.
   */
  @Test
  fun filmLooksDeclareTheirShaderParams() {
    val film = MasterEffectRegistry.filmEffects
    assertEquals(5, film.size)
    for (def in film) {
      assertEquals("film look ${def.id} must expose 4 params (uEffectParams is a vec4)", 4, def.params.size)
      assertEquals(def.params.size, def.params.map { it.id }.toSet().size)
      def.params.forEach {
        assertTrue("param id must be non-blank (${def.id})", it.id.isNotBlank())
        assertTrue("param label must be non-blank (${def.id})", it.label.isNotBlank())
        assertTrue("param default must be in range (${def.id}.${it.id})", it.default in it.range)
      }
      assertTrue("film look ${def.id} must tune a default intensity", def.defaultIntensity != null)
    }
    (MasterEffectRegistry.videoEffects + MasterEffectRegistry.photoEffects +
      MasterEffectRegistry.bodyEffects + MasterEffectRegistry.aiEffects).forEach {
      assertEquals("non-film effect ${it.id} must not declare params", 0, it.params.size)
    }
  }

  /** Film looks must live in their own category, resolvable from the EffectType. */
  @Test
  fun filmEffectTypesResolveToTheColorFilmCategory() {
    for (def in MasterEffectRegistry.filmEffects) {
      val type = def.effectType!!
      assertEquals(MasterEffectCategory.COLOR_FILM, MasterEffectRegistry.categoryForType(type))
      assertEquals(def, MasterEffectRegistry.findById(def.id))
    }
  }

  /**
   * 3D & Motion contract: the two render presets carry their real params; the three tracking
   * presets are honest route cards (no EffectType, no fake shader) that preselect a tracking
   * mode the Motion Tracking panel actually implements.
   */
  @Test
  fun motion3dPresetsDeclareTheirRealProcessors() {
    val motion = MasterEffectRegistry.motion3dEffects
    assertEquals(5, motion.size)

    val orbit = motion.first { it.id == "m3d_orbit" }
    assertEquals(EffectProcessorKind.GPU_SHADER_POST_PROCESS, orbit.processor)
    assertEquals(4, orbit.params.size)

    val parallax = motion.first { it.id == "m3d_parallax" }
    assertEquals(EffectProcessorKind.GPU_DEPTH_STAGE, parallax.processor)
    assertEquals(3, parallax.params.size)

    val routes = motion.filter { it.isRouteOnly }
    assertEquals(3, routes.size)
    for (route in routes) {
      assertNull("route card ${route.id} must not claim an EffectType", route.effectType)
      assertEquals(EffectProcessorKind.TRACKING_PIPELINE_ROUTE, route.processor)
      assertTrue(
        "route card ${route.id} must preselect a real 3D tracking mode",
        route.route3dMode in setOf("camera", "planar", "object")
      )
    }
    assertEquals(
      setOf("camera", "planar", "object"),
      routes.mapNotNull { it.route3dMode }.toSet()
    )
  }
}
