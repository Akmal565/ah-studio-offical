// LOCAL VERIFICATION ONLY - not part of the app.
//
// The logic-test harness compiles production Kotlin without the Android SDK. `ClipCutoutStore` is an
// otherwise pure file-storage object that mentions `android.content.Context` only to resolve
// `filesDir`, so the compiler needs the shape of that one property.
//
// WARNING: this is a shape, not behaviour. `filesDir` here is a real temporary directory so the
// store's real file logic (atomic write + rename, digest validation, prune) can be EXECUTED by the
// JVM tests; nothing may depend on any other Context API.
package android.content

open class Context {
  val filesDir: java.io.File = java.io.File(
    System.getProperty("java.io.tmpdir"),
    "ahstudio-logic-ctx-${System.nanoTime()}"
  ).apply { mkdirs() }
}
