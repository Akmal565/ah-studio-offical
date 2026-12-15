package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.AppScreen
import com.example.ui.StudioViewModel
import com.example.ui.screens.*
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.StudioDarkBg

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      // FK-01: the persisted appearance setting now drives the theme (was ignored before).
      val appSettings by com.example.domain.StudioPreferencesManager.settings.collectAsState()
      MyApplicationTheme(darkTheme = appSettings.isDarkTheme) {
        val viewModel: StudioViewModel = viewModel()
        val currentScreen by viewModel.currentScreen.collectAsState()

        // Preview playback must not survive the app going to the background: the master
        // playhead is VSYNC driven and freezes while ExoPlayer would keep playing audio.
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
          val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.onAppBackgrounded()
          }
          lifecycleOwner.lifecycle.addObserver(observer)
          onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        BackHandler(enabled = currentScreen != AppScreen.HOME) {
          when (currentScreen) {
            AppScreen.EDITOR -> {
              viewModel.saveCurrentProject()
              viewModel.navigateTo(AppScreen.HOME)
            }
            AppScreen.PROJECTS, AppScreen.TEMPLATES, AppScreen.CREATOR,
            AppScreen.NOTIFICATIONS, AppScreen.ACCOUNT, AppScreen.SETTINGS,
            AppScreen.AI_SUITE, AppScreen.EXPORTED_LIBRARY -> {
              viewModel.navigateTo(AppScreen.HOME)
            }
            AppScreen.HOME -> {}
          }
        }

        Surface(
          modifier = Modifier.fillMaxSize(),
          color = if (currentScreen == AppScreen.EDITOR) StudioDarkBg else com.example.ui.theme.LightPageBg
        ) {
          Crossfade(targetState = currentScreen, label = "screen_transition") { screen ->
            when (screen) {
              AppScreen.HOME -> HomeScreen(viewModel = viewModel)
              AppScreen.PROJECTS -> HomeScreen(viewModel = viewModel, initialTab = com.example.ui.components.home.HomeNavTab.PROJECTS)
              AppScreen.TEMPLATES -> TemplatesScreen(viewModel = viewModel)
              AppScreen.CREATOR -> CreatorScreen(viewModel = viewModel)
              AppScreen.NOTIFICATIONS -> NotificationsScreen(viewModel = viewModel)
              AppScreen.SETTINGS -> SettingsScreen(viewModel = viewModel)
              AppScreen.ACCOUNT -> AccountScreen(viewModel = viewModel)
              AppScreen.EDITOR -> EditorScreen(viewModel = viewModel)
              AppScreen.AI_SUITE -> AISuiteScreen(viewModel = viewModel)
              AppScreen.EXPORTED_LIBRARY -> ExportedVideosScreen(viewModel = viewModel)
            }
          }
        }
      }
    }
  }
}
