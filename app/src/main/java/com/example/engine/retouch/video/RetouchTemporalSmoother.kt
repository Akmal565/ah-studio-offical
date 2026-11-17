package com.example.engine.retouch.video

import com.example.engine.retouch.mesh.RetouchFaceMesh

/**
 * Temporal stabilization of face-mesh vertices across frames (Advanced > Temporal Smooth tool).
 *
 * Pure Kotlin so the EMA math is unit-testable; the GL stage owns the per-context history map
 * (preview and export each keep their own, keeping both paths deterministic in frame order).
 */
object RetouchTemporalSmoother {

  /**
   * Frames further apart than this are treated as a discontinuity (shot cut or timeline seek).
   * This is intentionally shorter than the detector's result-hold window: temporal smoothing
   * should bridge normal playback cadence/dropped frames, never pull a seeked preview toward old
   * geometry.
   */
  const val MAX_GAP_US = 120_000L

  /** Defensive bound for long sessions containing many short clips/face tracks. */
  const val MAX_HISTORY_ENTRIES = 128

  /**
   * Exponential smoothing of the per-face mesh vertices. New-frame weight = 1 - temporal*0.65:
   * temporal=0 keeps the raw detection, temporal=1 strongly stabilizes (weight 0.35).
   * The [history] map is updated in place; faces unseen for too long re-seed their history.
   */
  fun smooth(
    meshes: List<RetouchFaceMesh>,
    temporal: Float,
    sourceTimeUs: Long,
    history: MutableMap<String, Pair<Long, FloatArray>>,
    historyKeyPrefix: String = "",
  ): List<RetouchFaceMesh> {
    // A stage renders several clips and each tracker may issue the same face key (for example,
    // "face_1"). Namespace history by clip so switching clips cannot blend unrelated geometry.
    fun key(faceKey: String) = if (historyKeyPrefix.isEmpty()) faceKey else "$historyKeyPrefix:$faceKey"

    val out = ArrayList<RetouchFaceMesh>(meshes.size)
    val alpha = (1f - temporal.coerceIn(0f, 1f) * 0.65f).coerceIn(0.3f, 1f)
    for (m in meshes) {
      val historyKey = key(m.faceKey)
      val prev = history[historyKey]
      // Temporal smoothing is only valid for strictly forward playback. A seek backwards (or a
      // repeated render of the same paused frame) must re-seed from the detector's current mesh;
      // blending with a future frame made the face mask lag after timeline seeks and repeated
      // preset taps progressively changed the same still frame.
      val usable = if (temporal <= 0.001f) null else prev?.takeIf { (t, v) ->
        sourceTimeUs > t && sourceTimeUs - t < MAX_GAP_US && v.size == m.vertices.size
      }
      if (usable == null) {
        history[historyKey] = sourceTimeUs to m.vertices.copyOf()
        out += m
        continue
      }
      val pv = usable.second
      val sm = FloatArray(m.vertices.size)
      for (i in sm.indices) sm[i] = pv[i] * (1f - alpha) + m.vertices[i] * alpha
      var l = 1f; var t = 1f; var r = 0f; var b = 0f
      for (i in 0 until m.vertexCount) {
        val x = sm[i * 3]; val y = sm[i * 3 + 1]
        if (x < l) l = x; if (y < t) t = y; if (x > r) r = x; if (y > b) b = y
      }
      history[historyKey] = sourceTimeUs to sm
      out += RetouchFaceMesh(
        m.faceKey, m.meshTrackId, sm, m.regionIds, m.triangles,
        floatArrayOf(l, t, r, b), m.confidence, m.timestampUs, m.isApproximate,
      )
    }
    // Keep retained tracker state bounded if a long-lived GL context sees many clips/tracks.
    if (history.size > MAX_HISTORY_ENTRIES) {
      val excess = history.size - MAX_HISTORY_ENTRIES
      history.keys.take(excess).forEach { history.remove(it) }
    }
    return out
  }
}
