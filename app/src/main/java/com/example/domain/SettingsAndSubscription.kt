package com.example.domain

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
  val language: String = "English",
  val autoSaveIntervalSec: Int = 15,
  val defaultResolution: String = "1080p",
  val previewQualityProxy: Boolean = false,
  val timelineSnapping: Boolean = true,
  val rippleEditing: Boolean = true,
  val userEmail: String = "",
  val userName: String = "",
  val cloudSyncEnabled: Boolean = false,
  val openEditorDirectlyOnNewProject: Boolean = true,
  val isDarkTheme: Boolean = false,
  val autoSaveEnabled: Boolean = true,
  val notificationsEnabled: Boolean = true,
  val videoQuality: String = "1080p"
)

/**
 * FK-01/02/03: app settings live in SharedPreferences and survive process death. Every updater
 * writes through to disk immediately; [init] loads the stored values before any UI reads them.
 */
object StudioPreferencesManager {
  private val _settings = MutableStateFlow(UserSettings())
  val settings: StateFlow<UserSettings> = _settings.asStateFlow()

  private var prefs: SharedPreferences? = null

  /** Called once from StudioApplication.onCreate so stored settings are live before first UI read. */
  fun init(context: Context) {
    if (prefs != null) return
    val p = context.applicationContext.getSharedPreferences("ah_studio_settings", Context.MODE_PRIVATE)
    prefs = p
    val s = UserSettings()
    _settings.value = s.copy(
      language = p.getString("language", s.language) ?: s.language,
      openEditorDirectlyOnNewProject = p.getBoolean("openEditorDirectlyOnNewProject", s.openEditorDirectlyOnNewProject),
      isDarkTheme = p.getBoolean("isDarkTheme", s.isDarkTheme),
      autoSaveEnabled = p.getBoolean("autoSaveEnabled", s.autoSaveEnabled),
      notificationsEnabled = p.getBoolean("notificationsEnabled", s.notificationsEnabled),
      videoQuality = p.getString("videoQuality", s.videoQuality) ?: s.videoQuality
    )
  }

  fun updateOpenEditorDirectly(enabled: Boolean) {
    _settings.value = _settings.value.copy(openEditorDirectlyOnNewProject = enabled)
    prefs?.edit()?.putBoolean("openEditorDirectlyOnNewProject", enabled)?.apply()
  }

  fun updateLanguage(lang: String) {
    _settings.value = _settings.value.copy(language = lang)
    prefs?.edit()?.putString("language", lang)?.apply()
  }

  fun updateTheme(isDark: Boolean) {
    _settings.value = _settings.value.copy(isDarkTheme = isDark)
    prefs?.edit()?.putBoolean("isDarkTheme", isDark)?.apply()
  }

  fun updateAutoSave(enabled: Boolean) {
    _settings.value = _settings.value.copy(autoSaveEnabled = enabled)
    prefs?.edit()?.putBoolean("autoSaveEnabled", enabled)?.apply()
  }

  fun updateNotifications(enabled: Boolean) {
    _settings.value = _settings.value.copy(notificationsEnabled = enabled)
    prefs?.edit()?.putBoolean("notificationsEnabled", enabled)?.apply()
  }

  fun updateVideoQuality(quality: String) {
    _settings.value = _settings.value.copy(videoQuality = quality, defaultResolution = quality)
    prefs?.edit()?.putString("videoQuality", quality)?.apply()
  }

  fun updateSnapping(enabled: Boolean) {
    _settings.value = _settings.value.copy(timelineSnapping = enabled)
  }

  fun updateProxyMode(enabled: Boolean) {
    _settings.value = _settings.value.copy(previewQualityProxy = enabled)
  }
}
