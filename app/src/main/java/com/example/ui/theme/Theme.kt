package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The default studio scheme - the appearance every existing user sees. FK-01: this scheme was
 * previously used for BOTH appearance settings (the darkTheme parameter was ignored), which made
 * the Settings toggle a no-op; it is now the isDarkTheme=false branch.
 */
private val StudioColorScheme = darkColorScheme(
  primary = CyanAccent,
  onPrimary = Color.Black,
  primaryContainer = StudioSurfaceVariant,
  onPrimaryContainer = CyanAccent,
  secondary = PurpleAccent,
  onSecondary = Color.White,
  secondaryContainer = StudioSurfaceVariant,
  onSecondaryContainer = PurpleAccent,
  tertiary = PinkAccent,
  onTertiary = Color.White,
  background = StudioDarkBg,
  onBackground = TextPrimary,
  surface = StudioSurface,
  onSurface = TextPrimary,
  surfaceVariant = StudioSurfaceVariant,
  onSurfaceVariant = TextSecondary,
  outline = StudioBorder,
  error = RedAccent,
  onError = Color.White
)

/**
 * FK-01: the real second appearance. Selecting "Dark" in Settings now switches to a true-black
 * OLED scheme (deeper background, dimmer surfaces and text) instead of doing nothing. The
 * default studio look is preserved for isDarkTheme=false.
 */
private val StudioTrueBlackScheme = darkColorScheme(
  primary = CyanAccent,
  onPrimary = Color.Black,
  primaryContainer = Color(0xFF111827),
  onPrimaryContainer = CyanAccent,
  secondary = PurpleAccent,
  onSecondary = Color.White,
  secondaryContainer = Color(0xFF111827),
  onSecondaryContainer = PurpleAccent,
  tertiary = PinkAccent,
  onTertiary = Color.White,
  background = Color.Black,
  onBackground = Color(0xFFD7DEE8),
  surface = Color(0xFF06080D),
  onSurface = Color(0xFFD7DEE8),
  surfaceVariant = Color(0xFF111827),
  onSurfaceVariant = Color(0xFF7C8798),
  outline = Color(0xFF1B2230),
  error = RedAccent,
  onError = Color.White
)

@Composable
fun MyApplicationTheme(
  darkTheme: Boolean = false,
  dynamicColor: Boolean = false,
  content: @Composable () -> Unit,
) {
  // FK-01: the appearance setting now reaches the theme. false = the existing studio scheme
  // (default look unchanged); true = the true-black scheme above.
  MaterialTheme(
    colorScheme = if (darkTheme) StudioTrueBlackScheme else StudioColorScheme,
    typography = Typography,
    content = content
  )
}
