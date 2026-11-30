package com.example.engine.preview

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import android.view.TextureView
import com.example.domain.model.VideoClip
import com.example.engine.media.MediaPlayableUri
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Overlay/PIP decoder with no playback clock. [present] seeks to [sourcePosMs] on the
 * compositor's tick so every overlay stays on the same CTI as the main lane.
 *
 * All MediaCodec/MediaExtractor work runs on a dedicated single worker thread. Codec
 * creation (extractor data source, createDecoderByType, configure, start) and the
 * seek-decode-render loop used to execute on the caller thread (Main) and blocked the UI
 * for 100-400 ms per overlay per timeline update - with several overlays the editor froze
 * while importing or scrubbing. Bursts of present() calls collapse into one pending slot,
 * so scrub ticks can never queue up behind slow decodes.
 */
class ClockDrivenSurfaceDecoder(
  private val context: Context,
  val clipId: String,
  private val sourceUri: (VideoClip) -> String = { it.uri }
) {
  companion object {
    private const val TAG = "ClockDrivenDecoder"
    private const val TIMEOUT_US = 8_000L
    private const val SAME_FRAME_EPSILON_MS = 16L
  }

  private data class PresentRequest(val clip: VideoClip, val sourcePosMs: Long)

  @Volatile private var attachedView: TextureView? = null
  private var outputSurface: Surface? = null
  private var boundTexture: SurfaceTexture? = null
  private var lastPresentedMs: Long? = null

  // Executor-confined state: only the worker thread touches codec/extractor/loadedUri.
  private var extractor: MediaExtractor? = null
  private var codec: MediaCodec? = null
  private var loadedUri: String? = null

  @Volatile private var latestRequest: PresentRequest? = null
  private val released = AtomicBoolean(false)
  private val workerScheduled = AtomicBoolean(false)
  private val pendingPresent = AtomicReference<PresentRequest?>(null)
  private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
    Thread(r, "clock-decoder-$clipId").apply { isDaemon = true }
  }

  private fun post(block: () -> Unit) {
    if (released.get()) return
    try {
      worker.execute(block)
    } catch (_: RejectedExecutionException) {
      // Worker already shut down (release raced with a UI callback) - safe to drop.
    }
  }

  fun attach(view: TextureView) {
    if (released.get() || attachedView === view) return
    attachedView = view
    fun bind(texture: SurfaceTexture) = post {
      if (attachedView === view && boundTexture !== texture) bindSurfaceTexture(texture)
    }
    view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
      override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = bind(surface)
      override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
      override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        post { if (boundTexture === surface) detachSurface() }
        return true
      }
      override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }
    view.surfaceTexture?.let(::bind)
  }

  fun present(clip: VideoClip, sourcePosMs: Long) {
    if (released.get()) return
    val target = sourcePosMs.coerceAtLeast(0L)
    val request = PresentRequest(clip, target)
    latestRequest = request // A paused frame can be requested BEFORE the TextureView is ready.
    // Collapse bursts into one slot: while the worker decodes, newer ticks simply replace
    // the pending request instead of queueing up behind it.
    pendingPresent.set(request)
    if (workerScheduled.compareAndSet(false, true)) {
      post { drainPresents() }
    }
  }

  private fun drainPresents() {
    try {
      // One decode per task: a continuously advancing clock must not starve a queued
      // TextureView detach/rebind behind an endless drain loop on a slower codec.
      pendingPresent.getAndSet(null)?.let { presentOnWorker(it.clip, it.sourcePosMs) }
    } finally {
      workerScheduled.set(false)
      // A request may have landed between the last getAndSet(null) and the flag reset.
      if (pendingPresent.get() != null && workerScheduled.compareAndSet(false, true)) {
        post { drainPresents() }
      }
    }
  }

  private fun presentOnWorker(clip: VideoClip, target: Long) {
    if (released.get() || outputSurface == null) return
    try {
      // Proxy selection belongs to the decoder owner, not a Compose remember(rawUri) verdict.
      val uri = sourceUri(clip)
      if (uri == loadedUri && lastPresentedMs?.let { abs(target - it) < SAME_FRAME_EPSILON_MS } == true) return
      ensureCodec(uri)
      val c = codec ?: return
      val ex = extractor ?: return
      val targetUs = target * 1000L
      ex.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
      c.flush()
      if (renderNearestFrame(c, ex, targetUs)) lastPresentedMs = target
    } catch (t: Throwable) {
      Log.w(TAG, "present failed for $clipId @${target}ms", t)
    }
  }

  fun release() {
    if (!released.compareAndSet(false, true)) return
    attachedView = null
    pendingPresent.set(null)
    latestRequest = null
    // Detach and free codec resources on the worker so cleanup never races a running decode.
    try {
      worker.execute {
        detachSurface()
        try { extractor?.release() } catch (_: Throwable) {}
        extractor = null
        loadedUri = null
      }
    } catch (_: RejectedExecutionException) {}
    // shutdown() lets the queued cleanup above run, then the worker thread exits (no leak).
    worker.shutdown()
  }

  private fun bindSurfaceTexture(st: SurfaceTexture) {
    if (released.get()) return
    detachSurface()
    boundTexture = st
    outputSurface = runCatching { Surface(st) }.getOrElse { boundTexture = null; return }
    // The clock may not tick again. Replay a request that arrived before this TextureView.
    latestRequest?.let { presentOnWorker(it.clip, it.sourcePosMs) }
  }

  private fun detachSurface() {
    try { codec?.stop() } catch (_: Throwable) {}
    try { codec?.release() } catch (_: Throwable) {}
    codec = null
    try { outputSurface?.release() } catch (_: Throwable) {}
    outputSurface = null
    boundTexture = null
    lastPresentedMs = null
  }

  private fun ensureCodec(uri: String) {
    if (codec != null && loadedUri == uri && outputSurface != null) return
    val surface = outputSurface ?: return
    try { codec?.stop() } catch (_: Throwable) {}
    try { codec?.release() } catch (_: Throwable) {}
    codec = null
    try { extractor?.release() } catch (_: Throwable) {}
    extractor = null
    lastPresentedMs = null
    val ex = MediaExtractor()
    var dec: MediaCodec? = null
    try {
      val playable = MediaPlayableUri.toExoPlayerUri(context, uri)
      ex.setDataSource(context, playable, null)
      val index = (0 until ex.trackCount).firstOrNull {
        ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
      } ?: return
      val format = ex.getTrackFormat(index)
      ex.selectTrack(index)
      val mime = format.getString(MediaFormat.KEY_MIME) ?: return
      dec = MediaCodec.createDecoderByType(mime)
      if (Build.VERSION.SDK_INT >= 23) {
        try { format.setInteger(MediaFormat.KEY_ROTATION, 0) } catch (_: Throwable) {}
      }
      dec.configure(format, surface, null, 0)
      dec.start()
      codec = dec
      extractor = ex
      loadedUri = uri
    } finally {
      // Failed open/configure must not leak a codec slot when a surface goes away mid-bind.
      if (extractor !== ex) {
        runCatching { dec?.release() }
        runCatching { ex.release() }
      }
    }
  }

  private fun renderNearestFrame(codec: MediaCodec, extractor: MediaExtractor, targetUs: Long): Boolean {
    val info = MediaCodec.BufferInfo()
    var inputEos = false
    var rendered = false
    val deadline = System.nanoTime() + 250_000_000L
    while (!rendered && System.nanoTime() < deadline) {
      if (!inputEos) {
        val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
        if (inIndex >= 0) {
          val buffer = codec.getInputBuffer(inIndex)
          val sample = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
          if (sample < 0) {
            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEos = true
          } else {
            val pts = extractor.sampleTime
            codec.queueInputBuffer(inIndex, 0, sample, pts.coerceAtLeast(0L), 0)
            extractor.advance()
          }
        }
      }
      val out = codec.dequeueOutputBuffer(info, TIMEOUT_US)
      if (out >= 0) {
        val pts = info.presentationTimeUs
        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        val closeEnough = pts >= targetUs - 40_000L || eos
        codec.releaseOutputBuffer(out, closeEnough && info.size > 0)
        rendered = closeEnough && info.size > 0
        if (eos) break
      }
    }
    return rendered
  }
}
