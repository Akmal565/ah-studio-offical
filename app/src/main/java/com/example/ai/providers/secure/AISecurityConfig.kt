package com.example.ai.providers.secure

import android.content.Context
import android.content.SharedPreferences
import com.example.BuildConfig

/**
 * Secure AI configuration and backend abstraction layer.
 *
 * CRITICAL SECURITY:
 * Private API keys must never be hardcoded into the Android APK.
 * This class abstracts request routing through an optional secure backend proxy
 * or retrieves securely configured runtime credentials.
 */
object AISecurityConfig {

  private const val PREFS_NAME = "ah_ai_security_config"
  private const val KEY_BACKEND_PROXY_URL = "backend_proxy_url"
  private const val KEY_CUSTOM_TOKEN = "custom_auth_token"
  private const val KEY_WORKING_MODEL = "working_gemini_model"

  /**
   * Gemini model chain for audio transcription and translation, newest documented first.
   *
   * ROOT CAUSE FIX (2026-10): the pipeline used to hard-code a single model id that Google
   * has since retired (gemini-2.0-flash was shut down 2026-06-01; gemini-3.5-flash is no
   * longer served), so every captions request died with HTTP 404 and captions could never
   * generate. Requests now try each documented audio-capable model in order; the first
   * model the endpoint accepts is remembered so later calls do not re-probe.
   */
  val GEMINI_MODEL_CHAIN: List<String> = listOf(
    "gemini-3.8-flash",   // documented audio-capable model (ai.google.dev/gemini-api/docs/audio)
    "gemini-flash-latest", // rolling alias Google maintains for the latest flash model
    "gemini-2.5-flash",   // still-served predecessor
    "gemini-3.5-flash"    // legacy id kept last for configured backend proxies that map it
  )

  /** Primary model id (first entry of the chain) - used for proxy path building. */
  const val GEMINI_MODEL = "gemini-3.8-flash"

  /**
   * Public Gemini endpoint base. Used only as a fallback when no secure backend
   * proxy is configured. The caller appends the API key as a query parameter.
   */
  const val GEMINI_DIRECT_ENDPOINT =
    "https://generativelanguage.googleapis.com/v1beta/models/${GEMINI_MODEL}:generateContent"

  /**
   * Path appended to a configured backend proxy URL when forwarding Gemini
   * requests for the primary model. Trailing-slash safe.
   */
  const val GEMINI_PROXY_PATH = "v1beta/models/${GEMINI_MODEL}:generateContent"

  private fun getPrefs(context: Context): SharedPreferences {
    return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  }

  fun getBackendProxyUrl(context: Context): String {
    return getPrefs(context).getString(KEY_BACKEND_PROXY_URL, "") ?: ""
  }

  fun setBackendProxyUrl(context: Context, url: String) {
    getPrefs(context).edit().putString(KEY_BACKEND_PROXY_URL, url.trim()).apply()
  }

  fun getCustomAuthToken(context: Context): String {
    return getPrefs(context).getString(KEY_CUSTOM_TOKEN, "") ?: ""
  }

  fun setCustomAuthToken(context: Context, token: String) {
    getPrefs(context).edit().putString(KEY_CUSTOM_TOKEN, token.trim()).apply()
  }

  /**
   * The model ids to try for a request, most-likely-to-work first: the model that succeeded
   * on a previous call (if any), then the documented chain. Callers iterate this list and
   * report the last HTTP failure honestly when every model is rejected.
   */
  fun modelsToTry(context: Context?): List<String> {
    if (context == null) return GEMINI_MODEL_CHAIN
    val remembered = getPrefs(context).getString(KEY_WORKING_MODEL, null)
    return if (remembered.isNullOrBlank() || remembered !in GEMINI_MODEL_CHAIN) {
      GEMINI_MODEL_CHAIN
    } else {
      listOf(remembered) + GEMINI_MODEL_CHAIN.filter { it != remembered }
    }
  }

  /** Remembers which model id the endpoint accepted, so the next call skips probing. */
  fun rememberWorkingModel(context: Context?, model: String) {
    if (context != null && model.isNotBlank()) {
      getPrefs(context).edit().putString(KEY_WORKING_MODEL, model).apply()
    }
  }

  /**
   * Resolves the full Gemini endpoint URL for a specific model id:
   *  - If a secure backend proxy URL is configured, returns `<proxy>/v1beta/models/<model>:generateContent`
   *    (trailing slash on the proxy is normalised).
   *  - Otherwise, returns the public direct endpoint with `?key=<apiKey>` appended.
   */
  fun resolveGeminiEndpoint(context: Context?, model: String): String {
    val proxy = context?.let { getBackendProxyUrl(it) } ?: ""
    val proxyPath = "v1beta/models/$model:generateContent"
    if (proxy.isNotBlank()) {
      val base = if (proxy.endsWith("/")) proxy.dropLast(1) else proxy
      return "$base/$proxyPath"
    }
    val key = getEffectiveApiKey(context)
    val direct = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
    return "$direct?key=$key"
  }

  /** Legacy single-endpoint resolver using the primary model. */
  fun resolveGeminiEndpoint(context: Context?): String = resolveGeminiEndpoint(context, GEMINI_MODEL)

  /**
   * Returns the active API key or authorization token.
   * Prioritizes runtime-configured token, then injected BuildConfig secret if valid.
   * Returns empty string if not configured.
   */
  fun getEffectiveApiKey(context: Context? = null): String {
    if (context != null) {
      val custom = getCustomAuthToken(context)
      if (custom.isNotBlank()) return custom
    }
    return try {
      val field = BuildConfig::class.java.getField("GEMINI_API_KEY")
      val key = field.get(null) as? String ?: ""
      if (key.isNotBlank() && key != "MY_GEMINI_API_KEY") key else ""
    } catch (e: Throwable) {
      ""
    }
  }

  /**
   * Checks if either a secure backend proxy or direct API credentials are configured.
   */
  fun isConfigured(context: Context? = null): Boolean {
    if (context != null && getBackendProxyUrl(context).isNotBlank()) return true
    return getEffectiveApiKey(context).isNotBlank()
  }

  /**
   * Describes the active connection method for transparency and security audits.
   */
  fun getConnectionModeDescription(context: Context): String {
    val proxy = getBackendProxyUrl(context)
    if (proxy.isNotBlank()) {
      return "Secure Backend Proxy ($proxy)"
    }
    val key = getEffectiveApiKey(context)
    if (key.isNotBlank()) {
      return "Direct API Authentication (Configured)"
    }
    return "Offline / Not Configured"
  }
}
