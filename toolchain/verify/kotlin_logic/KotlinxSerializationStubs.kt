// LOCAL VERIFICATION ONLY - not part of the app.
//
// Shape-only stand-ins for `kotlinx.serialization` annotations/interfaces used by pure-Kotlin
// caption domain models (`Time.kt`, `Models.kt`, `Transcript.kt`, `SpeechRecognition.kt`) when
// running `toolchain/verify/run_logic_tests.sh` on a plain JVM without Gradle's Maven cache.
@file:Suppress("unused")

package kotlinx.serialization

import kotlin.reflect.KClass
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY, AnnotationTarget.TYPE)
annotation class Serializable(val with: KClass<out KSerializer<*>> = KSerializer::class)

@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FILE)
annotation class UseSerializers(vararg val serializerClasses: KClass<out KSerializer<*>>)

interface KSerializer<T> {
  val descriptor: SerialDescriptor
  fun serialize(encoder: Encoder, value: T)
  fun deserialize(decoder: Decoder): T
}
