// LOCAL VERIFICATION ONLY - not part of the app.
//
// Stand-ins that let `toolchain/verify/run_skin_panel_logic_tests.sh` compile the REAL retouch
// skin/panel sources (and their REAL JVM test files) on a plain JVM, without Gradle, the Android
// SDK or the kotlinx-serialization / kotlinx-serialization-json jars.
//
// Three things are stubbed, all of them shape-only:
//  * `@Serializable` + the `encodeToString` extension: the retouch state model is annotated for
//    the app's persistence layer. No test in this suite compiles a project file, so the JSON
//    functions are deliberately NOT supported - a test that reaches them fails loudly
//    (skin round-trip persistence is covered by `./gradlew test` where the real library exists).
//  * `kotlinx.serialization.json.Json` + the `Json { }` factory used by RetouchStateCodec.
//  * `com.ahstudio.face.deformation.WarpOp`: the render-plan data class carries warp ops, and the
//    real file pulls in the landmark engine. The shape here is identical to the shipping class.
//
// WARNING: shapes, not behaviour. Nothing asserted by the skin/panel suites depends on these.
@file:Suppress("unused")

package kotlinx.serialization

import kotlin.reflect.KClass

@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
annotation class Serializable

inline fun <reified T> encodeToString(value: T): String =
  throw UnsupportedOperationException("kotlinx-serialization is stubbed in the logic harness")
