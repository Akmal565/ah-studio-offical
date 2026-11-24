// LOCAL VERIFICATION ONLY - not part of the app.
//
// `TimelineModels` names this audio type in one clip field; the audio renderer behind it is far
// outside the cutout logic this harness executes. Shape only - no assertion may depend on it.
package com.ahstudio.audio.master.integration

data class MasterAudioSettings(
  val id: String = "",
  val enabled: Boolean = false,
)
