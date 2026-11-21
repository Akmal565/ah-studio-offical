package com.example.engine.effects.master

import com.example.domain.model.EffectClip

/**
 * Per-preset adjustment parameters for Master Effects that expose their own controls beyond the
 * shared strength slider (Color & Film: color depth / highlights / shadows / grain …).
 *
 * A [MasterEffectDefinition] declares the specs it supports; the panel renders one slider per
 * spec, the committed values ride the timeline on `EffectClip.paramsJson` (so they persist with
 * the project, round-trip undo/redo through the existing timeline history, and reach the GPU
 * renderer through the same EffectClip the shader pass already consumes), and the preview draft
 * carries them via [VideoEffectsDraft].
 *
 * The wire format is a deterministic `id=value;id=value` string — identifiers are fixed Kotlin
 * identifiers (no escaping needed), values are clamped floats. `null` / empty = every parameter
 * at its definition default, which keeps every older project decoding identically.
 */
data class EffectParamSpec(
  /** Stable parameter id — matches the keys [EffectParamsCodec] encodes and the shader consumes. */
  val id: String,
  /** User-facing slider label. */
  val label: String,
  /** Default value when the committed clip carries no explicit value for this id. */
  val default: Float,
  /** Slider bounds; always a subrange of 0..1 (the shader normalises against this). */
  val range: ClosedFloatingPointRange<Float> = 0f..1f
)

object EffectParamsCodec {

  const val SEPARATOR = ';'
  private const val ASSIGN = '='

  /** Encodes [params] as `id=value;id=value`, skipping blank ids and clamping values. */
  fun encode(params: Map<String, Float>): String? {
    if (params.isEmpty()) return null
    val parts = params.entries
      .filter { it.key.isNotBlank() }
      .sortedBy { it.key } // deterministic wire order → identical re-encodes diff cleanly
      .map { "${it.key.trim()}=${it.value.coerceIn(0f, 1f)}" }
    if (parts.isEmpty()) return null
    return parts.joinToString(separator = SEPARATOR.toString())
  }

  /** Decodes [json] (`id=value;…`); malformed pairs are skipped, never thrown. */
  fun decode(json: String?): Map<String, Float> {
    if (json.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<String, Float>()
    json.split(SEPARATOR).forEach { pair ->
      val idx = pair.indexOf(ASSIGN)
      if (idx <= 0) return@forEach
      val key = pair.substring(0, idx).trim()
      val value = pair.substring(idx + 1).trim().toFloatOrNull() ?: return@forEach
      if (!value.isNaN()) out[key] = value.coerceIn(0f, 1f)
    }
    return out
  }

  /** Merges [overrides] over [defaults]; only keys present in [defaults] survive. */
  fun merge(defaults: Map<String, Float>, overrides: Map<String, Float>): Map<String, Float> =
    defaults.mapValues { (key, dflt) -> overrides[key] ?: dflt }

  /**
   * The parameters a committed clip carries for [specs], with definition defaults filled in —
   * exactly the values the GPU shader branch consumes, in spec order (padded/clipped to 4).
   */
  fun resolveForClip(specs: List<EffectParamSpec>, clip: EffectClip?): List<Float> {
    val stored = decode(clip?.paramsJson)
    return resolveFloats(specs, stored)
  }

  /** Spec-ordered values for a draft/preview path (no clip needed yet). */
  fun resolveFloats(specs: List<EffectParamSpec>, stored: Map<String, Float>): List<Float> {
    if (specs.isEmpty()) return emptyList()
    return specs.take(4).map { spec ->
      val raw = stored[spec.id] ?: spec.default
      raw.coerceIn(spec.range.start, spec.range.endInclusive)
    }
  }

  /** Encodes [values] back to wire format using [specs] ids (spec order → encode sorts anyway). */
  fun encodeFromValues(specs: List<EffectParamSpec>, values: List<Float>): String? {
    if (specs.isEmpty()) return null
    val map = LinkedHashMap<String, Float>()
    specs.forEachIndexed { index, spec ->
      val v = values.getOrNull(index) ?: spec.default
      map[spec.id] = v.coerceIn(spec.range.start, spec.range.endInclusive)
    }
    return encode(map)
  }
}
