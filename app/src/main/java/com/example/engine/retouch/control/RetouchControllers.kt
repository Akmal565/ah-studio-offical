package com.example.engine.retouch.control

import com.example.engine.retouch.RetouchEngineHost
import com.example.engine.retouch.core.RetouchManager
import com.example.engine.retouch.detection.RetouchDetection
import com.example.engine.retouch.state.RetouchState

/**
 * Preview controller: pushes live edits into the render mirror and invalidates the preview.
 * Called by the panel sliders (write-through with coalesced undo on the timeline side).
 */
class RetouchPreviewController(
  private val invalidate: (clipId: String) -> Unit,
) {
  fun applyState(clipId: String, state: RetouchState) {
    RetouchEngineHost.applyToEngine(clipId, state)
    invalidate(clipId)
  }

  fun setCompare(clipId: String, on: Boolean) {
    RetouchEngineHost.setBypass(clipId, on)
    invalidate(clipId)
  }

  fun clearCompare() = RetouchEngineHost.clearAllBypass()
}

/**
 * Export controller: export determinism for retouch.
 *
 * The export path runs the SAME stage chain with blocking=true, so the only extra work needed
 * is warming the face/mesh/pose tracks BEFORE the encoder starts (ExportTrackingPrewarm calls
 * [warmClip]) and registering retouch clips as tracked (see PreviewCoveragePolicy /
 * ExportTrackingPrewarm). Both go through this controller so the contract has one home.
 */
class RetouchExportController {

  /** Warms every tracking lookup the export will make for [clipId] at [timesUs]. */
  fun warmClip(clipId: String, timesUs: List<Long>, deadlineMs: Long): Int =
    RetouchDetection.warmAll(clipId, timesUs, deadlineMs)

  /** Prefetch upcoming frames while the render loop runs (non-blocking). */
  fun prefetchAhead(clipId: String, timesUs: List<Long>) =
    RetouchDetection.requestAhead(clipId, timesUs)

  companion object {
    /** Clips whose export needs tracking warm-up because retouch is active on them. */
    fun retouchTrackedClipIds(): Set<String> = RetouchEngineHost.activeClipIds()
  }
}
