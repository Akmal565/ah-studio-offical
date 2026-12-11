import com.ahstudio.captions.audio.SpeechRegion
import com.ahstudio.captions.recognition.providers.VadSpeechChunker

fun main() {
  val rate = 16_000
  val regions = listOf(
    SpeechRegion(1_000_000, 2_000_000), SpeechRegion(4_000_000, 5_000_000),
    SpeechRegion(10_000_000, 11_000_000), SpeechRegion(12_000_000, 13_000_000)
  )
  val slices = VadSpeechChunker.buildSlices(FloatArray(40 * rate), rate, regions)
  check(slices.size == 2) { "expected two packed slices, got $slices" }
  for (r in regions) {
    check(slices.any { it.startSample <= r.startMicros * rate / 1_000_000 && it.endSample >= r.endMicros * rate / 1_000_000 })
  }
  check(slices[0].endSample < slices[1].startSample)
  val continuous = VadSpeechChunker.buildSlices(FloatArray(55 * rate), rate, listOf(SpeechRegion(0, 55_000_000)))
  check(continuous.first().startSample == 0 && continuous.last().endSample == 55 * rate)
  check(continuous.zipWithNext().all { (a, b) -> a.endSample == b.startSample })
  check(continuous.all { it.lengthSamples <= 25 * rate })
  println("Chunking host tests passed: nearby islands, long silence, continuous coverage and limits")
}
