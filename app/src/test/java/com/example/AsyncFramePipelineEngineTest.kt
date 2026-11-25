package com.example

import com.example.engine.export.AsyncFramePipelineMetrics
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * FramePacketQueue was deleted with the streaming-audio rework (the pipeline hands audio chunks to
 * the encoder feed through a bounded `ArrayBlockingQueue` owned by [com.example.engine.export.AsyncFramePipelineEngine];
 * the old queue had no production caller left). The metrics contract it used to share this file with
 * is still locked here.
 */
class AsyncFramePipelineEngineTest {
  @Test fun `metrics expose zero copy counters`() {
    val metrics = AsyncFramePipelineMetrics()
    metrics.decodedFrames.incrementAndGet()
    metrics.gpuFrames.incrementAndGet()
    metrics.zeroCopyFrames.incrementAndGet()
    val snapshot = metrics.snapshot()
    assertEquals(1L, snapshot["decodedFrames"])
    assertEquals(1L, snapshot["gpuFrames"])
    assertEquals(1L, snapshot["zeroCopyFrames"])
    assertEquals(0L, snapshot["gpuToCpuCopies"])
  }
}
