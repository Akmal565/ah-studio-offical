package com.example.engine.retouch

import com.example.engine.retouch.cleanup.ObjectCleanupEngine
import com.example.engine.retouch.core.RetouchManager
import com.example.engine.retouch.mesh.RetouchFaceMesh
import com.example.engine.retouch.state.RetouchStroke
import java.util.concurrent.ConcurrentHashMap

/**
 * Off-GL-thread store of rasterized brush masks (256x256 RGBA, normalized frame space).
 *
 * The GL stage requests a mask by cache key; rasterization runs on the RetouchManager executor
 * (NEVER the GL thread). Preview uses whatever is already cached; export blocks briefly.
 */
object BrushMaskStore {
  private const val EDGE = 256
  private val cache = ConcurrentHashMap<String, ByteArray>()
  private val inFlight = ConcurrentHashMap.newKeySet<String>()

  fun keyOf(clipId: String, toolId: String, fingerprint: Long): String = "$clipId|$toolId|$fingerprint"

  /** Schedules the rasterization if the mask is not cached yet. Never blocks. */
  fun request(
    key: String,
    strokes: List<RetouchStroke>,
    autoSpots: List<FloatArray> = emptyList(),
    bindFace: Boolean = false,
    faceProvider: () -> RetouchFaceMesh? = { null },
    floodPixels: ByteArray? = null,
    frameW: Int = 0,
    frameH: Int = 0,
    floodTolerance: Float = 0.18f,
  ) {
    if (cache.containsKey(key) || (strokes.isEmpty() && autoSpots.isEmpty())) return
    if (!inFlight.add(key)) return
    RetouchManager.get().background {
      try {
        val mask = ByteArray(EDGE * EDGE)
        ObjectCleanupEngine.buildMask(
          strokes, autoSpots, mask, EDGE, EDGE, bindFace, faceProvider(),
          floodPixels = floodPixels, frameW = frameW, frameH = frameH, floodTolerance = floodTolerance,
        )
        cache[key] = mask
      } finally {
        inFlight.remove(key)
      }
    }
  }

  /** Cached mask or null (never rasterizes inline). */
  fun get(key: String): ByteArray? = cache[key]

  /** Cached mask; if missing, blocks briefly for the scheduled build (export path). */
  fun getBlocking(key: String, strokes: List<RetouchStroke>, timeoutMs: Long, hasAutoSpots: Boolean = false): ByteArray? {
    cache[key]?.let { return it }
    if (strokes.isEmpty() && !hasAutoSpots) return null
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      cache[key]?.let { return it }
      Thread.sleep(8)
    }
    return cache[key]
  }

  fun invalidate(clipId: String) {
    cache.keys.removeAll { it.startsWith("$clipId|") }
  }
}

/**
 * Hair color seed (the chroma-key reference sampled inside the user's hair strokes).
 * Set by the UI when a hair stroke is drawn; consumed by the hair shader per frame.
 */
object HairSeedStore {
  private val seeds = ConcurrentHashMap<String, FloatArray>()

  fun set(clipId: String, rgb: FloatArray) { seeds[clipId] = rgb }

  fun get(clipId: String): FloatArray? = seeds[clipId]

  fun clear(clipId: String) { seeds.remove(clipId) }
}
