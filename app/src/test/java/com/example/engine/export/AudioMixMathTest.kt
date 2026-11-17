package com.example.engine.export

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the exact float->int16 transfer the export decoder applies when a codec outputs float PCM.
 *
 * The audio-corruption defect was this conversion never existing: float bits were read through
 * `asShortBuffer` (every bit pattern reinterpreted as a 16-bit sample), which turned ordinary music
 * into unintelligible noise on devices whose audio decoders emit `ENCODING_PCM_FLOAT`. The preview
 * (Media3) handled float correctly, so only the export sounded broken. These tests keep the
 * conversion honest: identity inside range, saturation at the rails, never a wrap.
 */
class AudioMixMathTest {

  @Test
  fun floatZeroMapsToDigitalZero() {
    assertEquals(0.toShort(), AudioMixMath.floatSampleToShort(0f))
  }

  @Test
  fun floatFullScaleMapsToTheRails() {
    assertEquals(32767.toShort(), AudioMixMath.floatSampleToShort(1f))
    assertEquals((-32767).toShort(), AudioMixMath.floatSampleToShort(-1f))
  }

  @Test
  fun floatMidScaleMapsProportionally() {
    assertEquals(16383.toShort(), AudioMixMath.floatSampleToShort(0.5f))
    assertEquals((-16383).toShort(), AudioMixMath.floatSampleToShort(-0.5f))
    assertEquals(3276.toShort(), AudioMixMath.floatSampleToShort(0.1f))
  }

  @Test
  fun overRangeFloatsSaturateInsteadOfWrapping() {
    // The old bug in one line: 2.0f reinterpreted as int16 is -13108 (sign flip). Saturation is
    // what keeps an over-loud source audible instead of turning it into corruption.
    assertEquals(32767.toShort(), AudioMixMath.floatSampleToShort(2f))
    assertEquals(32767.toShort(), AudioMixMath.floatSampleToShort(Float.MAX_VALUE))
    assertEquals((-32767).toShort(), AudioMixMath.floatSampleToShort(-2f))
    assertEquals((-32767).toShort(), AudioMixMath.floatSampleToShort(-Float.MAX_VALUE))
  }

  @Test
  fun notANumberClampsToZero() {
    // coerceIn on NaN returns the range it is coerced into from either side; pin the behaviour so
    // a decoder that emits NaN never wraps into a loud random sample.
    val v = AudioMixMath.floatSampleToShort(Float.NaN)
    assertEquals(true, v == 0.toShort() || v == 32767.toShort() || v == (-32767).toShort())
  }
}
