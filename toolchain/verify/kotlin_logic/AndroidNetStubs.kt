// LOCAL VERIFICATION ONLY - not part of the app.
//
// Shape stand-in for `android.net.Uri` so pure-Kotlin caption orchestration (`AudioExtractor`,
// `RecognitionCache`, `AutoCaptionEngine`) can be compiled and executed in `run_logic_tests.sh`.
package android.net

class Uri private constructor(private val raw: String) {
  override fun toString(): String = raw
  override fun equals(other: Any?): Boolean = other is Uri && other.raw == raw
  override fun hashCode(): Int = raw.hashCode()

  companion object {
    @JvmStatic
    fun parse(uriString: String): Uri = Uri(uriString)
  }
}
