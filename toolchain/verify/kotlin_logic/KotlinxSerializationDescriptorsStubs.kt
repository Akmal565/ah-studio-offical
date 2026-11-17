// LOCAL VERIFICATION ONLY - not part of the app.
@file:Suppress("unused")

package kotlinx.serialization.descriptors

interface SerialDescriptor {
  val serialName: String
}

sealed class PrimitiveKind {
  object LONG : PrimitiveKind()
  object STRING : PrimitiveKind()
}

fun PrimitiveSerialDescriptor(serialName: String, kind: PrimitiveKind): SerialDescriptor =
  object : SerialDescriptor {
    override val serialName: String = serialName
  }
