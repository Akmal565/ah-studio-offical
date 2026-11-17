package com.example.engine.text

/**
 * Registry for the Text Tools -> Animate gallery (CapCut-style In / Out / Combo).
 *
 * Every preset is bound to entrance/exit keys that [TextLayerRenderer.evaluateAnimation]
 * actually implements, so what the live ABCD thumbnail shows is exactly what the real
 * text clip plays in preview and export. There are no display-only or dummy presets:
 * TextAnimatePresetsTest proves each non-None preset changes the evaluated render state.
 *
 * Legacy keys ("Fade", "Slide Up", "Pop", ...) stored in existing projects keep resolving
 * through the same evaluator branches, so old clips animate unchanged.
 */
object TextAnimatePresets {

  enum class Category(val label: String, val tag: String) {
    IN("In", "animate_cat_in"),
    OUT("Out", "animate_cat_out"),
    COMBO("Combo", "animate_cat_combo")
  }

  /** One gallery card. [inKey]/[outKey] are the TextClip.animationIn / animationOut values.
   *  [specimen] is the word the live thumbnail renders - ABCD for the original set, AHS for
   *  the second wave of presets, per the gallery update request. */
  data class Preset(
    val key: String,
    val label: String,
    val inKey: String,
    val outKey: String,
    val category: Category,
    val specimen: String = "ABCD"
  )

  const val NONE_KEY = "None"

  // --- In: 1 None card + 35 entry animations -------------------------------------------------
  val IN: List<Preset> = listOf(
    Preset("None", "None", "None", "None", Category.IN),
    Preset("Fade In", "Fade In", "Fade In", "None", Category.IN),
    Preset("Zoom In", "Zoom In", "Zoom In", "None", Category.IN),
    Preset("Bounce In", "Bounce In", "Bounce In", "None", Category.IN),
    Preset("Slide Up In", "Slide Up In", "Slide Up In", "None", Category.IN),
    Preset("Slide Down In", "Slide Down In", "Slide Down In", "None", Category.IN),
    Preset("Slide Left In", "Slide Left In", "Slide Left In", "None", Category.IN),
    Preset("Slide Right In", "Slide Right In", "Slide Right In", "None", Category.IN),
    Preset("Pop In", "Pop In", "Pop In", "None", Category.IN),
    Preset("Spin In", "Spin In", "Spin In", "None", Category.IN),
    Preset("Flip In", "Flip In", "Flip In", "None", Category.IN),
    Preset("Typewriter In", "Typewriter In", "Typewriter In", "None", Category.IN),
    Preset("Blur In", "Blur In", "Blur In", "None", Category.IN),
    Preset("Shrink to Normal", "Shrink to Normal", "Shrink to Normal", "None", Category.IN),
    Preset("Glitch In", "Glitch In", "Glitch In", "None", Category.IN),
    Preset("Elastic In", "Elastic In", "Elastic In", "None", Category.IN),
    Preset("Rotate In", "Rotate In", "Rotate In", "None", Category.IN),
    Preset("3D Flip In", "3D Flip In", "3D Flip In", "None", Category.IN),
    Preset("Word Stagger In", "Word Stagger In", "Word Stagger In", "None", Category.IN),
    Preset("Mask Reveal In", "Mask Reveal In", "Mask Reveal In", "None", Category.IN),
    Preset("Neon Glow In", "Neon Glow In", "Neon Glow In", "None", Category.IN),
    Preset("Motion Blur In", "Motion Blur In", "Motion Blur In", "None", Category.IN),
    // Second wave (user-requested names, in the requested order; thumbnails render "AHS"):
    Preset("Festive Galaxy", "Festive Galaxy", "Festive Galaxy", "None", Category.IN, specimen = "AHS"),
    Preset("Beam Cursor", "Beam Cursor", "Beam Cursor", "None", Category.IN, specimen = "AHS"),
    Preset("Ghost Meeting", "Ghost Meeting", "Ghost Meeting", "None", Category.IN, specimen = "AHS"),
    Preset("Jelly Wave", "Jelly Wave", "Jelly Wave", "None", Category.IN, specimen = "AHS"),
    Preset("Melodic Wave", "Melodic Wave", "Melodic Wave", "None", Category.IN, specimen = "AHS"),
    Preset("Snowing In", "Snowing In", "Snowing In", "None", Category.IN, specimen = "AHS"),
    Preset("Glow Wipe", "Glow Wipe", "Glow Wipe", "None", Category.IN, specimen = "AHS"),
    Preset("Pop-Up Line", "Pop-Up Line", "Pop-Up Line", "None", Category.IN, specimen = "AHS"),
    Preset("Wispy Silk", "Wispy Silk", "Wispy Silk", "None", Category.IN, specimen = "AHS"),
    Preset("Dissolving Glitch", "Dissolving Glitch", "Dissolving Glitch", "None", Category.IN, specimen = "AHS"),
    Preset("Ghost Catcher", "Ghost Catcher", "Ghost Catcher", "None", Category.IN, specimen = "AHS"),
    Preset("Glitch Merge", "Glitch Merge", "Glitch Merge", "None", Category.IN, specimen = "AHS"),
    Preset("Particle Horizon", "Particle Horizon", "Particle Horizon", "None", Category.IN, specimen = "AHS"),
    Preset("Projection Slam", "Projection Slam", "Projection Slam", "None", Category.IN, specimen = "AHS")
  )

  // --- Out: 1 None card + 10 exit animations -------------------------------------------------
  val OUT: List<Preset> = listOf(
    Preset("None", "None", "None", "None", Category.OUT),
    Preset("Up Out", "Up Out", "None", "Up Out", Category.OUT),
    Preset("Down Out", "Down Out", "None", "Down Out", Category.OUT),
    Preset("Pop Out", "Pop Out", "None", "Pop Out", Category.OUT),
    Preset("Bounce Out", "Bounce Out", "None", "Bounce Out", Category.OUT),
    Preset("Spin Out", "Spin Out", "None", "Spin Out", Category.OUT),
    Preset("Flip Out", "Flip Out", "None", "Flip Out", Category.OUT),
    Preset("Typewriter Out", "Typewriter Out", "None", "Typewriter Out", Category.OUT),
    Preset("Blur Out", "Blur Out", "None", "Blur Out", Category.OUT),
    Preset("Shrink Out", "Shrink Out", "None", "Shrink Out", Category.OUT),
    Preset("Glitch Out", "Glitch Out", "None", "Glitch Out", Category.OUT)
  )

  // --- Combo: 1 None card + 19 in+out pairs --------------------------------------------------
  val COMBO: List<Preset> = listOf(
    Preset("None", "None", "None", "None", Category.COMBO),
    Preset("Zoom In + Zoom Out", "Zoom In + Zoom Out", "Zoom In", "Zoom Out", Category.COMBO),
    Preset("Bounce In + Bounce Out", "Bounce In + Bounce Out", "Bounce In", "Bounce Out", Category.COMBO),
    Preset("Slide Up + Slide Down", "Slide Up + Slide Down", "Slide Up In", "Down Out", Category.COMBO),
    Preset("Fade In + Fade Out", "Fade In + Fade Out", "Fade In", "Fade Out", Category.COMBO),
    Preset("Pop In + Pop Out", "Pop In + Pop Out", "Pop In", "Pop Out", Category.COMBO),
    Preset("Spin In + Spin Out", "Spin In + Spin Out", "Spin In", "Spin Out", Category.COMBO),
    Preset("Blur In + Blur Out", "Blur In + Blur Out", "Blur In", "Blur Out", Category.COMBO),
    Preset("Elastic In + Fade Out", "Elastic In + Fade Out", "Elastic In", "Fade Out", Category.COMBO),
    Preset("Glitch In + Glitch Out", "Glitch In + Glitch Out", "Glitch In", "Glitch Out", Category.COMBO),
    Preset("Typewriter In + Fade Out", "Typewriter In + Fade Out", "Typewriter In", "Fade Out", Category.COMBO),
    Preset("Slide Left In + Slide Right Out", "Slide Left In + Slide Right Out", "Slide Left In", "Slide Right Out", Category.COMBO),
    Preset("Slide Down In + Slide Up Out", "Slide Down In + Slide Up Out", "Slide Down In", "Up Out", Category.COMBO),
    Preset("Rotate In + Rotate Out", "Rotate In + Rotate Out", "Rotate In", "Rotate Out", Category.COMBO),
    Preset("Elastic In + Elastic Out", "Elastic In + Elastic Out", "Elastic In", "Elastic Out", Category.COMBO),
    Preset("3D Flip In + 3D Flip Out", "3D Flip In + 3D Flip Out", "3D Flip In", "3D Flip Out", Category.COMBO),
    Preset("Word Stagger In + Word Stagger Out", "Word Stagger In + Out", "Word Stagger In", "Word Stagger Out", Category.COMBO),
    Preset("Mask Reveal In + Mask Wipe Out", "Mask Reveal In + Wipe Out", "Mask Reveal In", "Mask Wipe Out", Category.COMBO),
    Preset("Neon Glow In + Neon Flicker Out", "Neon Glow In + Flicker Out", "Neon Glow In", "Neon Flicker Out", Category.COMBO),
    Preset("Motion Blur In + Motion Blur Out", "Motion Blur In + Out", "Motion Blur In", "Motion Blur Out", Category.COMBO)
  )

  fun byCategory(category: Category): List<Preset> = when (category) {
    Category.IN -> IN
    Category.OUT -> OUT
    Category.COMBO -> COMBO
  }
}
