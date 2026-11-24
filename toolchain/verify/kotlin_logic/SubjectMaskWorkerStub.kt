// LOCAL VERIFICATION ONLY - not part of the app.
//
// `SubjectMaskWorker` is the ML Kit bridge; it cannot exist without the Android SDK. Two otherwise
// pure files mention it (`SubjectCutout.kt` reads `isAvailable` for a status rule,
// `SubjectMaskFrameCache.kt` stores `SubjectMaskPixels`). This is the SHAPE of exactly those members.
//
// WARNING: no assertion may depend on it. It exists so the parameter codec, the canvas layer and the
// colour-key detector - which never call the model - can be compiled and executed on a plain JVM.
package com.example.engine.ai.cutout

object SubjectMaskWorker {
  @Volatile var lastFailure: String? = null
  val isAvailable: Boolean get() = false
}

data class SubjectMaskPixels(val width: Int, val height: Int, val alpha: ByteArray)
