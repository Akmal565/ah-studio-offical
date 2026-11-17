// LOCAL VERIFICATION ONLY - not part of the app.
@file:Suppress("unused")

package kotlinx.serialization.encoding

interface Encoder {
  fun encodeLong(value: Long)
  fun encodeString(value: String)
}

interface Decoder {
  fun decodeLong(): Long
  fun decodeString(): String
}
