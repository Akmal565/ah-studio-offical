package com.example.engine.retouch.core

import android.app.ActivityManager
import android.content.Context
import com.example.engine.retouch.AdvancedRetouchProcessor
import com.example.engine.retouch.BodyRetouchProcessor
import com.example.engine.retouch.CleanupRetouchProcessor
import com.example.engine.retouch.EyeLipRetouchProcessor
import com.example.engine.retouch.FaceSculptProcessor
import com.example.engine.retouch.HairRetouchProcessor
import com.example.engine.retouch.LightingRetouchProcessor
import com.example.engine.retouch.MakeupRetouchProcessor
import com.example.engine.retouch.RetouchEngineHost
import com.example.engine.retouch.SkinRetouchProcessor
import com.example.engine.retouch.model.RetouchModelManager
import com.example.engine.retouch.state.RetouchState
import com.example.engine.retouch.state.RetouchStateCodec
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Central coordinator of the Master Retouch system.
 *
 * Responsibilities:
 *  - owns the [RetouchEngineRegistry] (all 9 category processors, dependency-graph ordered);
 *  - runs a background executor for every expensive CPU operation (mask bakes, cleanup fills,
 *    brush rasterization) - AI inference and image processing NEVER run on the Android main
 *    thread or the GL thread;
 *  - exposes the editing session (active clip/face/category/compare) and the undo/redo facade;
 *  - provides the [RetouchParameterStore] decode cache and device capability policy.
 *
 * The render path itself lives in the GPU stage; this class never touches textures.
 */
class RetouchManager private constructor() {

  val registry = RetouchEngineRegistry()
  val parameterStore = RetouchParameterStore()
  val history = RetouchHistory()

  @Volatile var session: RetouchSession = RetouchSession()
    private set

  private val executor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
    Thread(r, "retouch-worker").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
  }

  fun background(task: () -> Unit) = executor.execute(
    runCatchingCompat(task)
  )

  private fun runCatchingCompat(task: () -> Unit): Runnable = Runnable {
    try { task() } catch (t: Throwable) { android.util.Log.w("RetouchManager", "background task failed", t) }
  }

  fun <T> backgroundCall(task: () -> T): java.util.concurrent.Future<T> = executor.submit(task)

  fun updateSession(transform: (RetouchSession) -> RetouchSession) {
    session = transform(session)
  }

  /** Registers all category processors once. */
  fun ensureEngines() {
    if (registry.all().isNotEmpty()) return
    registry.register(CleanupRetouchProcessor())
    registry.register(SkinRetouchProcessor())
    registry.register(FaceSculptProcessor())
    registry.register(EyeLipRetouchProcessor())
    registry.register(MakeupRetouchProcessor())
    registry.register(HairRetouchProcessor())
    registry.register(BodyRetouchProcessor())
    registry.register(LightingRetouchProcessor())
    registry.register(AdvancedRetouchProcessor())
  }

  fun evaluationOrder(state: RetouchState): List<RetouchCategory> =
    registry.evaluationOrder(state.order)

  fun shutdown() {
    executor.shutdownNow()
  }

  companion object {
    @Volatile private var instance: RetouchManager? = null

    fun get(): RetouchManager {
      return instance ?: synchronized(this) {
        instance ?: RetouchManager().also {
          it.ensureEngines()
          instance = it
        }
      }
    }
  }
}

/** Transient UI editing session (never persisted; compare state is render-only). */
data class RetouchSession(
  val activeClipId: String? = null,
  val activeFaceKey: String = RetouchState.FACE_PRIMARY,
  val activeCategory: RetouchCategory = RetouchCategory.SKIN,
  val compare: Boolean = false,
  val brushToolId: String? = null,
)

/**
 * Undo/redo facade over the timeline snapshot history. Retouch edits ride the timeline
 * (VideoClip.retouchJson), so undo/redo is the timeline's own system - this facade only exposes
 * the labels for the retouch UI.
 */
class RetouchHistory {
  fun descriptionOf(actionType: String): String =
    if (actionType == "RETOUCH_EDIT") "Retouch" else actionType

  companion object {
    const val ACTION_TYPE = "RETOUCH_EDIT"
  }
}

/**
 * Decode cache for per-clip retouch JSON (same role as ColorEngineHost's syncedJson, extended
 * with content fingerprints for the render caches).
 */
class RetouchParameterStore {
  private val cache = HashMap<String, Pair<String, RetouchState>>()

  @Synchronized
  fun decode(clipId: String, json: String?): RetouchState {
    if (json == null) return RetouchState.DEFAULT
    cache[clipId]?.let { (j, s) -> if (j == json) return s }
    val s = RetouchStateCodec.decode(json)
    cache[clipId] = json to s
    return s
  }

  @Synchronized
  fun invalidate(clipId: String) { cache.remove(clipId) }

  @Synchronized
  fun fingerprint(clipId: String): Long =
    RetouchEngineHost.fingerprintFor(clipId)
}

/** Device capability detection -> quality policy (never promises real-time on weak hardware). */
object RetouchDeviceCapability {
  data class Capability(
    val quality: RetouchConfig.Quality,
    val maxFaces: Int,
    val maskEdge: Int,
    val nativeAvailable: Boolean,
    val lowMemory: Boolean,
  )

  fun detect(context: Context): Capability {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memoryClass = am?.memoryClass ?: 64
    val isLowRam = am?.isLowRamDevice == true || memoryClass < 96
    val quality = when {
      isLowRam -> RetouchConfig.Quality.LOW
      memoryClass >= 256 -> RetouchConfig.Quality.HIGH
      else -> RetouchConfig.Quality.MEDIUM
    }
    return Capability(
      quality = quality,
      maxFaces = if (isLowRam) 2 else 4,
      maskEdge = if (isLowRam) 128 else RetouchConfig.MASK_TEXTURE_EDGE,
      nativeAvailable = nativeAvailable,
      lowMemory = isLowRam,
    )
  }

  val nativeAvailable: Boolean by lazy {
    runCatching {
      // Probe by attempting the library load through the shared loader (idempotent).
      com.example.engine.NativeEngineLoader.loadLibrary()
    }.getOrDefault(false)
  }

  fun describe(context: Context): String {
    val c = detect(context)
    val missing = RetouchModelManager.missingDependencies().joinToString(", ") { it.category }
    return "quality=${c.quality.label} maxFaces=${c.maxFaces} nativeFill=${c.nativeAvailable} " +
      "lowMemory=${c.lowMemory} missingModels=[$missing]"
  }
}
