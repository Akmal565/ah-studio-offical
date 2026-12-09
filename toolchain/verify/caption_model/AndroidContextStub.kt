package android.content

/** Minimal host-only shape stub. This is not an Android connectivity emulator. */
open class Context {
  companion object { const val CONNECTIVITY_SERVICE = "connectivity"; const val MODE_PRIVATE = 0 }
  val preferences = SharedPreferences()
  var service: Any = android.net.ConnectivityManager()
  open fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
  open fun getSystemService(name: String): Any = service
}
class SharedPreferences {
  private val values = mutableMapOf<String, String>()
  fun getString(key: String, default: String?): String? = values[key] ?: default
  fun edit() = Editor(values)
  class Editor(private val values: MutableMap<String, String>) {
    fun putString(key: String, value: String): Editor { values[key] = value; return this }
    fun apply() {}
  }
}
