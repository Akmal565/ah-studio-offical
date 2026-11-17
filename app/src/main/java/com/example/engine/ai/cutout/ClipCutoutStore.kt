package com.example.engine.ai.cutout

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide, persistent cutout state for STILL IMAGE clips.
 *
 * This is the data model half of the clip-level background removal. It is deliberately split from
 * the GPU stage ([com.example.engine.composition.gpu.SubjectCutoutStage]) which only ever *consumes*
 * a matte: preview and export both read from here through [SubjectCutoutRegistry], so they cannot
 * disagree about which matte a clip has, or whether it is ready.
 *
 * ### What it owns
 *  - [publish] — records a clip's persistent [ClipCutoutRecord] and makes it visible to every
 *    renderer immediately (this is what the gl thread reads while it composites).
 *  - [update] — mirrors the on-disk state that the ViewModel persists into the timeline (see
 *    `StudioViewModel.persistClipCutout`). The store alone is *not* the source of truth: the clip
 *    carries the record so it saves/undoes with the project; the store is the fast in-memory mirror
 *    plus the file cache.
 *  - [readMatte] — loads (and caches) the matte bytes for a record, verifying the file length.
 *  - [storeStatus]/[storeAvailability] — why a clip has no matte yet, in words the panel can show.
 *
 * ### Files
 * Mattes live in `filesDir/clip_cutouts/<clipId>-<sourceHash>.cmat`. App-managed storage is
 * deliberate: a `content://` URI from the system picker can lose its grant, `cacheDir` can be
 * reclaimed by the OS, and the project must still render its cutout after a reboot. Every record
 * carries the byte length so a truncated file is detected and reprocessed instead of being decoded
 * into garbage. [clearClip] / [prune] delete files for clips that no longer exist.
 */
object ClipCutoutStore {

  internal const val TAG = "ClipCutoutStore"

  /**
   * Logging seam. The store's file logic must be exercisable on a plain JVM (where `android.util.Log`
   * throws), and a release build must not print anything a user could mistake for a real result.
   */
  @Volatile
  var logger: (String) -> Unit = { message ->
    runCatching { android.util.Log.w(TAG, message) }
    Unit
  }

  private fun log(message: String, error: Throwable? = null) {
    logger(if (error == null) message else "$message (${error.javaClass.simpleName}: ${error.message})")
  }
  private const val DIR_NAME = "clip_cutouts"

  /** Records by clip id. Written by the ViewModel (main thread) and read by the GL renderer. */
  @Volatile
  private var records: Map<String, ClipCutoutRecord> = emptyMap()

  /** Decoded mattes by file name; bounded because each entry is at most one analysis matte. */
  private val memoryCache = ConcurrentHashMap<String, ByteArray>()

  /** Bumped whenever the set of clips changes, so GPU-side per-clip caches can be dropped. */
  @Volatile
  var epoch: Int = 0
    private set

  private var dir: File? = null

  /** Wires app storage once (called from the application before the first frame). */
  fun init(context: Context) {
    initDirectory(File(context.filesDir, DIR_NAME))
  }

  /**
   * Wires the storage directory directly. The app always goes through [init] (app-private files
   * storage); the JVM tests use this seam to drive the real read/write/prune logic against a temp
   * directory instead of re-implementing it with a mock.
   */
  fun initDirectory(path: File) {
    if (!path.exists()) path.mkdirs()
    dir = path
  }

  fun directory(context: Context): File =
    directoryOrNull() ?: File(context.filesDir, DIR_NAME).also { initDirectory(it) }

  /**
   * The directory when one was wired WITHOUT needing a Context (set by [init] / [initDirectory]).
   * All file operations go through this, so the store's logic is exercisable on a plain JVM.
   */
  fun directoryOrNull(): File? {
    val d = dir ?: return null
    if (!d.exists()) d.mkdirs()
    return d
  }

  /** `clipId + source hash` keep the name stable for the same source and unique per clip. */
  fun fileNameFor(clipId: String, sourceSignature: String): String {
    val hash = (sourceSignature.hashCode() * 31L + sourceSignature.length).let {
      (it and 0x7FFFFFFFL).toString(36)
    }
    val safeId = clipId.take(48).replace("[^A-Za-z0-9_-]".toRegex(), "_")
    return "$safeId-$hash.cmat"
  }

  // -------------------------------------------------------------------------------------------
  // Records
  // -------------------------------------------------------------------------------------------

  fun recordFor(clipId: String?): ClipCutoutRecord? = clipId?.let { records[it] }

  /** Every clip that currently has a persistent cutout (used by the renderer to size its caches). */
  fun clipIds(): Set<String> = records.keys

  /**
   * Makes [newRecords] the current state. Returns true when the set of clip ids changed, which is
   * when a GPU cache must be dropped (a mask for a removed clip must never be reused).
   */
  fun update(newRecords: Map<String, ClipCutoutRecord>): Boolean {
    val previous = records
    val changedIds = previous.keys != newRecords.keys
    if (changedIds) epoch++
    records = newRecords
    // Drop decoded mattes that no record points at any more.
    val live = newRecords.values.mapTo(HashSet()) { it.matteFileName }
    memoryCache.keys.retainAll(live)
    return changedIds
  }

  /**
   * Records one clip's real processing result. Called on the GL thread right after the segmenter
   * returned, so the matte is visible to the next rendered frame without waiting for a UI round
   * trip; the ViewModel persists it into the clip on its next timeline emission.
   */
  fun publish(record: ClipCutoutRecord) {
    if (record.clipId.isBlank()) return
    if (records[record.clipId]?.matteFileName != record.matteFileName) epoch++
    records = records + (record.clipId to record)
    if (record.state != CutoutProcessState.READY) memoryCache.remove(record.matteFileName)
  }

  /** Fast path for the renderer: replace the state of one clip without rebuilding the map twice. */
  fun publishAll(newRecords: Map<String, ClipCutoutRecord>) {
    update(newRecords)
  }

  fun forgetClip(clipId: String) {
    if (records.containsKey(clipId)) {
      epoch++
      records = records - clipId
    }
  }

  fun clear() {
    if (records.isNotEmpty()) epoch++
    records = emptyMap()
    memoryCache.clear()
  }

  // -------------------------------------------------------------------------------------------
  // Matte files
  // -------------------------------------------------------------------------------------------

  /**
   * Reads and decodes one record's matte. Null when the record has no file, the file is missing,
   * truncated or does not decode to exactly `analysisWidth * analysisHeight` bytes — the caller
   * then reprocesses instead of compositing an unknown mask.
   */
  fun readMatte(context: Context, record: ClipCutoutRecord): ByteArray? = readMatteIn(directory(context), record)

  /** [readMatte] against an explicit directory (used by the JVM tests). */
  fun readMatteIn(dir: File, record: ClipCutoutRecord): ByteArray? {
    if (!record.hasMatte && record.state != CutoutProcessState.READY) return null
    val name = record.matteFileName
    val expected = record.analysisWidth * record.analysisHeight
    if (name.isBlank() || expected <= 0) return null
    memoryCache[name]?.let { return it }
    val file = File(dir, name)
    if (!file.isFile) return null
    if (record.byteLength > 0 && file.length() != record.byteLength.toLong()) {
      log("Cutout matte $name has ${file.length()} bytes, expected ${record.byteLength}; reprocessing")
      return null
    }
    val blob = try {
      file.readBytes()
    } catch (t: Throwable) {
      log("Cutout matte $name could not be read", t)
      return null
    }
    if (record.magic.isNotBlank() && magicOf(blob) != record.magic) {
      log("Cutout matte $name does not match the digest recorded in the project; reprocessing")
      return null
    }
    val alpha = ClipCutoutMatte.decode(blob, expected) ?: run {
      log("Cutout matte $name is corrupt (${blob.size} bytes, expected $expected); reprocessing")
      null
    }
    if (alpha != null) memoryCache[name] = alpha
    return alpha
  }

  /**
   * Digest of a matte blob: its length, the 32-bit big-endian length header and the first N bytes
   * hashed as one string. Used to prove a file on disk is the one the project recorded — a
   * same-length but different file (interrupted overwrite, stale cache from another project) is
   * caught, and the clip is reprocessed instead of being composited from an unknown mask.
   */
  fun magicOf(blob: ByteArray): String {
    if (blob.isEmpty()) return ""
    var h = 0x811C9DC5.toInt()
    val take = minOf(blob.size, 64)
    for (i in 0 until take) {
      h = (h xor (blob[i].toInt() and 0xFF)) * 0x01000193
    }
    h = (h xor blob.size) * 0x01000193
    return "${blob.size.toString(36)}${(h.toLong() and 0xFFFFFFFFL).toString(36)}"
  }

  fun magicOf(context: Context, fileName: String): String {
    if (fileName.isBlank()) return ""
    val file = File(directory(context), fileName)
    if (!file.isFile) return ""
    return try {
      magicOf(file.readBytes())
    } catch (t: Throwable) {
      log("Cutout matte $fileName could not be read for its digest", t)
      ""
    }
  }

  /** Real file metadata (length + digest) or null when the file is missing. */
  fun readBlobMeta(context: Context, fileName: String): String? {
    if (fileName.isBlank()) return null
    val file = File(directory(context), fileName)
    if (!file.isFile) return null
    return magicOf(context, fileName)
  }

  /**
   * Writes a matte. Always writes to a temporary file and renames it into place, so a process death
   * in the middle of a write can never leave a half-written file that a later read would trust.
   * Returns the encoded length, or -1.
   */
  fun writeMatte(context: Context, record: ClipCutoutRecord, alpha: ByteArray): Int =
    writeMatteIn(directory(context), record, alpha)

  /** [writeMatte] against an explicit directory (used by the JVM tests). */
  fun writeMatteIn(dir: File, record: ClipCutoutRecord, alpha: ByteArray): Int {
    if (record.matteFileName.isBlank()) return -1
    if (alpha.size != record.analysisWidth * record.analysisHeight) return -1
    val blob = ClipCutoutMatte.encode(alpha)
    val target = File(dir, record.matteFileName)
    val temp = File(target.parentFile, "${target.name}.tmp")
    return try {
      temp.writeBytes(blob)
      if (target.exists()) target.delete()
      if (!temp.renameTo(target)) {
        log("Cutout matte ${target.name} could not be renamed into place")
        temp.delete()
        return -1
      }
      memoryCache[record.matteFileName] = alpha
      blob.size
    } catch (t: Throwable) {
      log("Cutout matte ${target.name} could not be written", t)
      runCatching { temp.delete() }
      -1
    }
  }

  /** Deletes every matte file; used when a project is closed or after a corrupt cache verdict. */
  fun clearFiles(context: Context) {
    memoryCache.clear()
    val d = directory(context)
    runCatching { d.listFiles()?.forEach { it.delete() } }
  }

  /** Deletes the matte files of clips that are not in [keep] (deleted clips, replaced sources). */
  fun prune(context: Context, keep: Set<String>) = pruneIn(directory(context), keep)

  /** [prune] against an explicit directory (used by the JVM tests). */
  fun pruneIn(d: File, keep: Set<String>) {
    val kept = keep.toHashSet()
    runCatching {
      d.listFiles()?.forEach { f ->
        val name = f.name
        if (name.endsWith(".tmp") || kept.none { name.startsWith("${it.take(48).replace("[^A-Za-z0-9_-]".toRegex(), "_")}-") }) {
          if (!f.delete()) log("Could not delete stale cutout file $name")
        }
      }
    }
    memoryCache.keys.retainAll(kept)
  }
}

/**
 * Observable processing state of clip-level background removal, for the Remove Background panel.
 *
 * Deliberately a tiny value object rather than a callback list: the panel renders one row, and the
 * snapshot must be readable from any thread without synchronisation (the segmenter publishes it
 * from a worker, the compositor from the GL thread).
 */
data class CutoutClipState(
  val clipId: String = "",
  val state: CutoutProcessState = CutoutProcessState.IDLE,
  /** 1x1 matte bytes; 0 while nothing has been produced for the current source. */
  val matteBytes: Int = 0,
  val analysisWidth: Int = 0,
  val analysisHeight: Int = 0,
  val modelId: String = "",
  val failure: String? = null,
  val processedAtMs: Long = 0L,
) {
  val isReady: Boolean get() = state == CutoutProcessState.READY && matteBytes > 0
}
