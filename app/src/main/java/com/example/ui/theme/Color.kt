package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// Premier Cut Lightweight Theme Palette
val LightPageBg = Color(0xFFF8F7F3) // Soft off-white background
val LightCardBg = Color(0xFFFFFFFF) // Crisp white card background
val LightCardBorder = Color(0xFFE5E7EB) // Subtle card border
val LightTextPrimary = Color(0xFF1F2937) // Dark neutral primary text
val LightTextSecondary = Color(0xFF6B7280) // Soft gray secondary text
val LightTextTertiary = Color(0xFF9CA3AF) // Muted gray text
val PremierAccent = Color(0xFF0284C7) // Professional brand accent
val PremierAccentLight = Color(0xFFE0F2FE) // Soft accent background
val PremierAccentDark = Color(0xFF0369A1) // Deep accent
val LightDivider = Color(0xFFF3F4F6) // Subtle divider

// AH Video Studio Pro Dark Theme Palette
val StudioBlack = Color(0xFF070B14)
val StudioDark = Color(0xFF0F1523)
val StudioDarkBg = Color(0xFF070B14) // Deep rich dark background
val StudioSurface = Color(0xFF0F172A) // Clean slate dark card surface
val StudioSurfaceVariant = Color(0xFF1E293B) // High-contrast slate surface / toolbar
val StudioBorder = Color(0xFF1E293B) // Clean dark border
val StudioBorderLight = Color(0xFF334155) // Subtle highlight border

// Sky Blue & Neon Cyan Accent Palette
val StudioPrimary = Color(0xFF1E68F6)
val SkyBlue = Color(0xFF00C2FF) // Electric Sky Blue
val SkyBlueLight = Color(0xFF38BDF8) // Sky Blue 400
val SkyBlueContainer = Color(0xFF1E293B) // Dark container
val CyanAccent = Color(0xFF00C2FF) // Vibrant Cyan accent
val CyanAccentDark = Color(0xFF0284C7) // Sky Blue dark accent
val PurpleAccent = Color(0xFFA855F7)
val PinkAccent = Color(0xFFEC4899)
val AmberAccent = Color(0xFFF59E0B)
val GoldAccent = Color(0xFFEAB308)
val GreenAccent = Color(0xFF10B981)
val RedAccent = Color(0xFFEF4444)
val RoseAccent = Color(0xFFF43F5E)

// Text Colors (Crisp White & Light Slate text on dark surfaces)
val TextPrimary = Color(0xFFF8FAFC) // Crisp white primary text
// DP-13: canonical muted-slate secondary text color. Several tool panels used to
// re-declare a private "TextSecondary/TextMuted" per file; MotionTrackingPanel had drifted to
// 0xFF9BA6B5 while this value was what the production screens render, so the theme value wins
// and the panel now references this token.
val TextSecondary = Color(0xFF94A3B8) // Slate secondary text
val TextTertiary = Color(0xFF64748B) // Muted slate tertiary text

// DP-13: selected-state accents. Two panels reuse the name "SelectedBorder" with DIFFERENT
// values because the looks are intentional per panel (green selection in the text-template
// grid vs cyan selection in the text-effects gallery). They are kept as two honestly-named
// tokens here instead of being merged into one wrong shared value.
val TemplateGridSelectedFill = Color(0xFF10B981).copy(alpha = 0.22f) // TextTemplateGrid selected-card fill
val TemplateGridSelectedBorder = Color(0xFF10B981) // TextTemplateGrid selected-card border (green)
val TextEffectsSelectedBorder = Color(0xFF22D3EE) // TextEffectsGallery selected-card border (Effects-spec cyan)
val TextEffectsSelectedGlow = Color(0xFF7DD3FC) // TextEffectsGallery selected-card glow

// DP-13: shared text-tool family. AddTextPanel / TextAnimatorPanel / TextAnimateGallery /
// TextTemplateGrid each re-declared these hex values as private per-file constants with
// IDENTICAL values everywhere they render, so one token per color replaces the copies
// (no visual change - the value rendered per site is unchanged).
val TextToolAccent = Color(0xFF10B981) // emerald accent (same hex as GreenAccent, panel styling role)
val TextToolAccentSoft = Color(0xFF34D399) // soft emerald active/hover tint
val TextToolChipIdle = Color(0xFF0F2C2C) // idle chip fill
val TextToolChipIdleBorder = Color(0xFF194444) // idle chip border
val TextToolPanelFill = Color(0xFF0E2530) // shared dark card/panel fill
val TextToolCardBorder = Color(0xFF1A4557) // shared card border (gallery + template grid)
val TextToolThumbBg = Color(0xFF07141C) // shared thumbnail backing (gallery + template grid)

// DP-13: "blue + green studio" tool-panel chrome. FilterToolsPanel and ArEffectSelectorPanel
// re-declared the same constant names with slightly DIFFERENT background/border hex values and
// BOTH variants are rendered in production today, so they stay as two honestly-named token
// sets instead of being merged into one wrong shared value. The accent + bright-text colors
// are byte-identical in both panels, so those are single shared tokens.
val PanelTextBright = Color(0xFFF1F5F9) // bright panel heading/body text (both blue-green panels)
val BlueGreenEmerald = Color(0xFF00D1B2) // emerald accent (both blue-green panels)
val BlueGreenCyan = Color(0xFF00B4D8) // cyan accent (both blue-green panels)
// Filter tools (FilterToolsPanel) variant:
val FilterPanelBgTop = Color(0xFF0B1F27)
val FilterPanelBgBottom = Color(0xFF07171C)
val FilterPanelBorder = Color(0xFF133C45)
val FilterPanelCardBg = Color(0xFF0E232B)
// AR effects selector (ArEffectSelectorPanel) variant:
val ArPanelBgTop = Color(0xFF091E26)
val ArPanelBgBottom = Color(0xFF06151B)
val ArPanelBorder = Color(0xFF133B44)
val ArPanelCardBg = Color(0xFF0D252E)
val ArPanelSectionBg = Color(0xFF07171E)

// Track Colors
val VideoTrackColor = Color(0xFF1E68F6)
val AudioTrackColor = Color(0xFF10B981)
val TextTrackColor = Color(0xFFF59E0B)
val EffectTrackColor = Color(0xFFA855F7)
val StickerTrackColor = Color(0xFFEC4899)
val OverlayTrackColor = Color(0xFF00C2FF)


