// LOCAL VERIFICATION ONLY - not part of the app. See RetouchHarnessStubs.kt.
package kotlinx.serialization.json

class Json {
  var ignoreUnknownKeys: Boolean = false
  var encodeDefaults: Boolean = true
  var isLenient: Boolean = false

  inline fun <reified T> decodeFromString(s: String): T =
    throw UnsupportedOperationException("kotlinx-serialization-json is stubbed in the logic harness")

  inline fun <reified T> encodeToString(v: T): String =
    throw UnsupportedOperationException("kotlinx-serialization-json is stubbed in the logic harness")
}

fun Json(configure: Json.() -> Unit): Json = Json().apply(configure)
