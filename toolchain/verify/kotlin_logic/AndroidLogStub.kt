// LOCAL VERIFICATION ONLY - not part of the app.
//
// A couple of otherwise pure storage objects emit one-line diagnostics through `android.util.Log`.
// The harness swallows them; nothing asserted by a test may depend on a log line.
package android.util

object Log {
  fun v(tag: String, msg: String): Int = 0
  fun d(tag: String, msg: String): Int = 0
  fun i(tag: String, msg: String): Int = 0
  fun w(tag: String, msg: String): Int = 0
  fun w(tag: String, msg: String, t: Throwable): Int = 0
  fun e(tag: String, msg: String): Int = 0
  fun e(tag: String, msg: String, t: Throwable): Int = 0
}
