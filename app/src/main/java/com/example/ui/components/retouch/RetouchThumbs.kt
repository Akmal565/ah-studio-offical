package com.example.ui.components.retouch

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import com.example.engine.retouch.core.RetouchCategory
import com.example.engine.retouch.core.RetouchThumbGrid
import com.example.engine.retouch.core.RetouchToolSpec
import kotlin.math.cos
import kotlin.math.sin

/**
 * Retouch preset gallery thumbnails.
 *
 * Every catalog tool gets its own UNIQUE procedural visual demonstration - a stylized portrait
 * or concept scene that shows WHAT THE TOOL DOES (blemish targets, warp arrows, makeup regions,
 * light cones, body silhouettes...), replacing the generic per-category Material icon.
 *
 * Design/perf contract (visual preset gallery spec):
 *  - ZERO bitmap assets: thumbnails are Canvas vector draws, so there is nothing to decode,
 *    no decode-time jank, no bitmap allocations, no memory pressure while scrolling;
 *  - one consistent dark-navy premium look (#0B101C..#16203A gradient, skin/hair palette,
 *    cyan #38BDF8 demo marks) and one aspect ratio for every card;
 *  - no text inside thumbnails (the label lives below the card, up to two lines).
 *
 * Architecture protection: this file is PURE PRESENTATION. It does not touch any engine class;
 * tool selection still routes through the same ViewModel -> RetouchState -> RetouchFrameProcessor
 * -> RetouchStage path, so every preset stays connected to its real processing engine.
 *
 * Recipes are pure Kotlin data (no Compose types) so JVM tests can lock per-tool coverage and
 * uniqueness (RetouchThumbCoverageTest).
 */

/** Which base scene the painter draws. */
enum class ThumbScene { SKIN_FACE, WARP_FACE, EYES, SMILE, LIPS, MAKEUP_FACE, HAIR, BODY, LIGHT, CLEANUP, GLYPH }

/** Overlay marks composited on top of the scene (accent-colored demo annotations). */
sealed interface ThumbMark {
  data class Arrow(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : ThumbMark
  data class Dashes(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : ThumbMark
  data class DotM(val x: Float, val y: Float, val r: Float, val color: Long) : ThumbMark
  data class Sparkle(val x: Float, val y: Float, val r: Float) : ThumbMark
  data class Marquee(val l: Float, val t: Float, val r: Float, val b: Float) : ThumbMark
  data class Swipe(val pts: List<Float>, val width: Float, val color: Long) : ThumbMark
  data class ConeM(val x: Float, val y: Float, val angleDeg: Float, val spreadDeg: Float, val len: Float, val warm: Float) : ThumbMark
  data class SplitLine(val x: Float) : ThumbMark
  data class Ring(val x: Float, val y: Float, val r: Float, val color: Long = ACCENT, val width: Float = 1.4f) : ThumbMark
  data class SwatchDrop(val x: Float, val y: Float, val color: Long) : ThumbMark
  data class GlyphM(val id: Int, val x: Float, val y: Float, val s: Float = 1f) : ThumbMark
}

/** One tool's visual demo (pure data). `p` are named scene parameters, `c` named ARGB colors. */
data class RetouchThumbRecipe(
  val scene: ThumbScene,
  val p: Map<String, Float> = emptyMap(),
  val c: Map<String, Long> = emptyMap(),
  val marks: List<ThumbMark> = emptyList(),
)

// --- shared palette (ARGB) ----------------------------------------------------------------------

const val ACCENT = 0xFF38BDF8L
private const val ACCENT_SOFT = 0xFF7DD3FCL
private const val SKIN = 0xFFC99C82L
private const val SKIN_DEEP = 0xFFB98B72L
private const val HAIR_DARK = 0xFF241A14L
private const val HAIR_AUBURN = 0xFF6E3A24L
private const val HAIR_BLOND = 0xFFB08C5AL
private const val LIP = 0xFF9A524AL
private const val LIP_RED = 0xFFB03050L
private const val LIP_ROSE = 0xFFD45A6EL
private const val SPOT_RED = 0xFFC25B4EL
private const val WHITE = 0xFFF1F5F9L

/** Scene parameter helper: compact `recipe(SKIN_FACE, "blemish" to 1f, ...)` construction. */
private fun recipe(scene: ThumbScene, vararg p: Pair<String, Float>, marks: List<ThumbMark> = emptyList(), colors: Map<String, Long> = emptyMap()) =
  RetouchThumbRecipe(scene, p.toMap() + mapOf<String, Float>(), colors, marks)

/**
 * Maps every retouch tool id to its unique visual demo. Returns `null` for an unknown id
 * (the painter falls back to a neutral glyph scene; the coverage test asserts no nulls).
 */
object RetouchThumbs {

  fun recipeFor(toolId: String): RetouchThumbRecipe? = when (toolId) {
    // --- SKIN ----------------------------------------------------------------------------------
    "smooth" -> recipe(ThumbScene.SKIN_FACE, "smooth" to 1f, "pores" to 0.35f, "glow" to 0.2f,
      marks = listOf(ThumbMark.SplitLine(50f)))
    "blemish" -> recipe(ThumbScene.SKIN_FACE, "blemish" to 1f,
      marks = listOf(ThumbMark.Marquee(36f, 22f, 54f, 40f), ThumbMark.Arrow(64f, 14f, 56f, 24f)))
    "acne" -> recipe(ThumbScene.SKIN_FACE, "acne" to 1f,
      marks = listOf(ThumbMark.Ring(63f, 36f, 7f), ThumbMark.Arrow(76f, 18f, 66f, 32f)))
    "pores" -> recipe(ThumbScene.SKIN_FACE, "pores" to 1f,
      marks = listOf(ThumbMark.Ring(37f, 34f, 8f, ACCENT, 1.1f)))
    "wrinkle" -> recipe(ThumbScene.SKIN_FACE, "wrinkle" to 1f,
      marks = listOf(ThumbMark.Arrow(58f, 16f, 44f, 18f)))
    "texture_restore" -> recipe(ThumbScene.SKIN_FACE, "pores" to 0.55f, "detail" to 1f,
      marks = listOf(ThumbMark.Sparkle(38f, 30f, 4.5f), ThumbMark.Sparkle(62f, 40f, 3.6f)))
    "tone_even" -> recipe(ThumbScene.SKIN_FACE, "toneUneven" to 1f,
      marks = listOf(ThumbMark.SplitLine(50f)))
    "dark_circle" -> recipe(ThumbScene.SKIN_FACE, "darkCircle" to 1f,
      marks = listOf(ThumbMark.Arrow(37f, 40f, 43f, 36f), ThumbMark.Arrow(63f, 40f, 57f, 36f)))
    "localized" -> recipe(ThumbScene.SKIN_FACE,
      marks = listOf(ThumbMark.Swipe(listOf(34f, 40f, 42f, 36f, 52f, 38f, 60f, 34f), 5.5f, ACCENT)))
    "adaptive" -> recipe(ThumbScene.SKIN_FACE, "smooth" to 0.55f, "pores" to 0.45f,
      marks = listOf(ThumbMark.GlyphM(7, 82f, 14f, 1f)))
    "detail" -> recipe(ThumbScene.SKIN_FACE, "detail" to 1f,
      marks = listOf(ThumbMark.Sparkle(40f, 28f, 4f), ThumbMark.Sparkle(60f, 38f, 3.2f), ThumbMark.Sparkle(50f, 20f, 2.6f)))
    "natural" -> recipe(ThumbScene.SKIN_FACE, "smooth" to 0.45f, "glow" to 0.45f, "smile" to 0.6f,
      marks = listOf(ThumbMark.Sparkle(68f, 20f, 2.8f)))
    "low_freq" -> recipe(ThumbScene.SKIN_FACE, "smooth" to 1f,
      marks = listOf(ThumbMark.GlyphM(0, 82f, 14f, 1f), ThumbMark.SplitLine(50f)))
    "high_freq" -> recipe(ThumbScene.SKIN_FACE, "detail" to 1f, "pores" to 0.3f,
      marks = listOf(ThumbMark.GlyphM(1, 82f, 14f, 1f)))

    // --- FACE ----------------------------------------------------------------------------------
    "slim" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(22f, 32f, 31f, 32f), ThumbMark.Arrow(78f, 32f, 69f, 32f),
      ThumbMark.Arrow(24f, 42f, 32f, 40f), ThumbMark.Arrow(76f, 42f, 68f, 40f)))
    "jawline" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(30f, 52f, 37f, 48f), ThumbMark.Arrow(70f, 52f, 63f, 48f)))
    "cheekbone" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(33f, 40f, 39f, 35f), ThumbMark.Arrow(67f, 40f, 61f, 35f),
      ThumbMark.Sparkle(41f, 33f, 2.6f), ThumbMark.Sparkle(59f, 33f, 2.6f)))
    "chin" -> recipe(ThumbScene.WARP_FACE, marks = listOf(ThumbMark.Arrow(50f, 46f, 50f, 57f)))
    "forehead" -> recipe(ThumbScene.WARP_FACE, marks = listOf(ThumbMark.Arrow(50f, 18f, 50f, 8f)))
    "nose_slim" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(46f, 30f, 48f, 38f), ThumbMark.Arrow(54f, 30f, 52f, 38f)))
    "nose_bridge" -> recipe(ThumbScene.WARP_FACE, marks = listOf(ThumbMark.Arrow(50f, 40f, 50f, 28f)))
    "nose_tip" -> recipe(ThumbScene.WARP_FACE, marks = listOf(ThumbMark.Arrow(50f, 44f, 50f, 38f)))
    "face_symmetry" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Dashes(50f, 8f, 50f, 56f), ThumbMark.DotM(38f, 30f, 1.6f, ACCENT), ThumbMark.DotM(62f, 30f, 1.6f, ACCENT)))
    "face_width" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(14f, 28f, 26f, 28f), ThumbMark.Arrow(86f, 28f, 74f, 28f)))
    "face_height" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(50f, 2f, 50f, 10f), ThumbMark.Arrow(50f, 60f, 50f, 52f)))
    "proportion" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Dashes(30f, 14f, 70f, 14f), ThumbMark.Dashes(30f, 30f, 70f, 30f),
      ThumbMark.Dashes(30f, 46f, 70f, 46f), ThumbMark.DotM(50f, 30f, 1.8f, ACCENT_SOFT)))
    "cheek" -> recipe(ThumbScene.WARP_FACE, marks = listOf(
      ThumbMark.Arrow(28f, 36f, 35f, 37f), ThumbMark.Arrow(72f, 36f, 65f, 37f)))
    "contour" -> recipe(ThumbScene.SKIN_FACE, "contour" to 1f)

    // --- EYES & LIPS ---------------------------------------------------------------------------
    "brighten" -> recipe(ThumbScene.EYES, "bright" to 1f)
    "sharpen" -> recipe(ThumbScene.EYES, "detail" to 1f,
      marks = listOf(ThumbMark.Sparkle(32f, 30f, 3.4f), ThumbMark.Sparkle(68f, 30f, 3.4f)))
    "iris" -> recipe(ThumbScene.EYES, "irisRing" to 1f)
    "size" -> recipe(ThumbScene.EYES, marks = listOf(
      ThumbMark.Arrow(14f, 30f, 20f, 30f), ThumbMark.Arrow(50f, 30f, 44f, 30f),
      ThumbMark.Arrow(50f, 30f, 56f, 30f), ThumbMark.Arrow(86f, 30f, 80f, 30f)))
    "eye_shape" -> recipe(ThumbScene.EYES, marks = listOf(
      ThumbMark.Arrow(22f, 36f, 26f, 31f), ThumbMark.Arrow(78f, 36f, 74f, 31f)))
    "bag_removal" -> recipe(ThumbScene.EYES, "bag" to 1f,
      marks = listOf(ThumbMark.Arrow(36f, 48f, 30f, 44f), ThumbMark.Arrow(64f, 48f, 70f, 44f)))
    "eyelid" -> recipe(ThumbScene.EYES, "lid" to 1f)
    "eye_symmetry" -> recipe(ThumbScene.EYES, marks = listOf(ThumbMark.Dashes(50f, 10f, 50f, 52f)))
    "glow" -> recipe(ThumbScene.EYES, "halo" to 1f)
    "iris_detail" -> recipe(ThumbScene.EYES, "irisRing" to 1f, "radial" to 1f)
    "white_correction" -> recipe(ThumbScene.EYES, "whiteFix" to 1f)
    // PR#1 follow-up: the four requested look/tool additions must cover the WHOLE catalog
    // (RetouchThumbCoverageTest) - natural_eye shows the restrained combined eye look.
    "natural_eye" -> recipe(ThumbScene.EYES, "bright" to 0.55f, "whiteFix" to 0.5f, "irisRing" to 0.4f,
      marks = listOf(ThumbMark.Sparkle(50f, 20f, 2.4f)))
    "eyelash" -> recipe(ThumbScene.EYES, "lashes" to 1f)

    "whitening" -> recipe(ThumbScene.SMILE, "shade" to 0.6f,
      marks = listOf(ThumbMark.Sparkle(50f, 16f, 3.4f), ThumbMark.Arrow(74f, 8f, 62f, 14f)))
    "brightening" -> recipe(ThumbScene.SMILE, "shade" to 0.3f, "bright" to 1f)
    "teeth_detail" -> recipe(ThumbScene.SMILE, "shade" to 0.2f, "detail" to 1f,
      marks = listOf(ThumbMark.Sparkle(42f, 22f, 2.6f), ThumbMark.Sparkle(58f, 22f, 2.6f)))
    "natural_tone" -> recipe(ThumbScene.SMILE, "warm" to 1f)

    "lip_color" -> recipe(ThumbScene.LIPS, colors = mapOf("lip" to LIP_RED),
      marks = listOf(ThumbMark.SwatchDrop(80f, 14f, LIP_RED)))
    "plump" -> recipe(ThumbScene.LIPS, marks = listOf(
      ThumbMark.Arrow(24f, 32f, 30f, 32f), ThumbMark.Arrow(76f, 32f, 70f, 32f),
      ThumbMark.Arrow(50f, 52f, 50f, 46f)))
    "lip_shape" -> recipe(ThumbScene.LIPS, marks = listOf(
      ThumbMark.Arrow(40f, 22f, 46f, 26f), ThumbMark.Arrow(60f, 22f, 54f, 26f)))
    "lip_smooth" -> recipe(ThumbScene.LIPS, "smooth" to 1f)
    "definition" -> recipe(ThumbScene.LIPS, "def" to 1f)
    "gloss" -> recipe(ThumbScene.LIPS, "gloss" to 1f)
    "lip_brightness" -> recipe(ThumbScene.LIPS, "bright" to 1f)
    "lip_symmetry" -> recipe(ThumbScene.LIPS, marks = listOf(ThumbMark.Dashes(50f, 18f, 50f, 50f)))

    // --- MAKEUP --------------------------------------------------------------------------------
    "foundation" -> recipe(ThumbScene.MAKEUP_FACE, "foundation" to 1f)
    "blush" -> recipe(ThumbScene.MAKEUP_FACE, "blush" to 1f)
    "lipstick" -> recipe(ThumbScene.MAKEUP_FACE, "lipstick" to 1f, colors = mapOf("lip" to LIP_RED))
    "lip_tint" -> recipe(ThumbScene.MAKEUP_FACE, "lipstick" to 0.45f, colors = mapOf("lip" to LIP_ROSE))
    "eyeliner" -> recipe(ThumbScene.MAKEUP_FACE, "liner" to 1f)
    "eyeshadow" -> recipe(ThumbScene.MAKEUP_FACE, "shadow" to 1f)
    "eyebrow_shape" -> recipe(ThumbScene.MAKEUP_FACE, marks = listOf(
      ThumbMark.Arrow(38f, 20f, 44f, 18f), ThumbMark.Arrow(62f, 20f, 56f, 18f)))
    "eyebrow_color" -> recipe(ThumbScene.MAKEUP_FACE, "browFill" to 1f)
    "contouring" -> recipe(ThumbScene.MAKEUP_FACE, "contour" to 1f)
    "highlighting" -> recipe(ThumbScene.MAKEUP_FACE, "highlight" to 1f,
      marks = listOf(ThumbMark.Sparkle(50f, 26f, 2.8f)))
    "face_glow" -> recipe(ThumbScene.MAKEUP_FACE, "glow" to 1f)
    "nose_contour" -> recipe(ThumbScene.MAKEUP_FACE, "noseSide" to 1f)
    "cheek_contour" -> recipe(ThumbScene.MAKEUP_FACE, "cheekArc" to 1f)
    "makeup_custom" -> recipe(ThumbScene.MAKEUP_FACE,
      marks = listOf(ThumbMark.Swipe(listOf(30f, 42f, 40f, 38f, 52f, 40f), 4.5f, ACCENT),
        ThumbMark.SwatchDrop(80f, 12f, 0xFFE8A0B4L), ThumbMark.SwatchDrop(80f, 22f, 0xFFB03050L)))
    // Translucent foundation + cheek tint + lip stain - the three-layer natural makeup look.
    "natural_makeup" -> recipe(ThumbScene.MAKEUP_FACE, "foundation" to 0.5f, "blush" to 0.45f,
      "lipstick" to 0.4f, colors = mapOf("lip" to 0xFFD96A7AL))

    // --- HAIR ----------------------------------------------------------------------------------
    "hair_smooth" -> recipe(ThumbScene.HAIR, "sleek" to 1f)
    "flyaway" -> recipe(ThumbScene.HAIR, "flyaway" to 1f,
      marks = listOf(ThumbMark.Arrow(20f, 18f, 28f, 14f), ThumbMark.Arrow(80f, 18f, 72f, 14f)))
    "volume" -> recipe(ThumbScene.HAIR, marks = listOf(
      ThumbMark.Arrow(16f, 30f, 8f, 26f), ThumbMark.Arrow(84f, 30f, 92f, 26f),
      ThumbMark.Arrow(20f, 44f, 12f, 44f), ThumbMark.Arrow(80f, 44f, 88f, 44f)))
    "shine" -> recipe(ThumbScene.HAIR, "shine" to 1f)
    "hair_color" -> recipe(ThumbScene.HAIR, colors = mapOf("hair" to HAIR_AUBURN),
      marks = listOf(ThumbMark.SwatchDrop(82f, 14f, HAIR_AUBURN)))
    "hairline" -> recipe(ThumbScene.HAIR, marks = listOf(ThumbMark.Arrow(50f, 24f, 50f, 32f)))
    "grey_coverage" -> recipe(ThumbScene.HAIR, "grey" to 1f, marks = listOf(ThumbMark.SplitLine(50f)))
    "density" -> recipe(ThumbScene.HAIR, "density" to 1f)
    "frizz" -> recipe(ThumbScene.HAIR, "frizz" to 1f, marks = listOf(ThumbMark.SplitLine(50f)))
    "detail_recovery" -> recipe(ThumbScene.HAIR, "detail" to 1f,
      marks = listOf(ThumbMark.Sparkle(34f, 16f, 2.6f), ThumbMark.Sparkle(66f, 18f, 2.6f)))
    "root_color" -> recipe(ThumbScene.HAIR, "root" to 1f, colors = mapOf("hair" to 0xFF3E2A1EL),
      marks = listOf(ThumbMark.SwatchDrop(82f, 14f, 0xFF3E2A1EL)))
    "highlight" -> recipe(ThumbScene.HAIR, "streaks" to 1f, colors = mapOf("hair" to HAIR_BLOND))

    // --- BODY ----------------------------------------------------------------------------------
    "body_slim" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(26f, 32f, 34f, 32f), ThumbMark.Arrow(74f, 32f, 66f, 32f)))
    "waist" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(24f, 36f, 35f, 36f), ThumbMark.Arrow(76f, 36f, 65f, 36f)))
    "shoulders" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(18f, 20f, 28f, 20f), ThumbMark.Arrow(82f, 20f, 72f, 20f)))
    "arm_slim" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(20f, 28f, 26f, 30f), ThumbMark.Arrow(80f, 28f, 74f, 30f)))
    "leg_length" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(44f, 60f, 44f, 50f), ThumbMark.Arrow(56f, 60f, 56f, 50f)))
    "posture" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Dashes(30f, 18f, 70f, 18f), ThumbMark.Arrow(38f, 22f, 34f, 19f)))
    "neck" -> recipe(ThumbScene.BODY, marks = listOf(ThumbMark.Arrow(50f, 20f, 50f, 13f)))
    "body_proportion" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Dashes(28f, 18f, 72f, 18f), ThumbMark.Dashes(30f, 36f, 70f, 36f),
      ThumbMark.Dashes(32f, 46f, 68f, 46f)))
    "hip" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(22f, 46f, 31f, 46f), ThumbMark.Arrow(78f, 46f, 69f, 46f)))
    "leg_shape" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(40f, 52f, 44f, 54f), ThumbMark.Arrow(60f, 52f, 56f, 54f)))
    "arm_shape" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(18f, 34f, 25f, 36f), ThumbMark.Arrow(82f, 34f, 75f, 36f)))
    "curve" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(26f, 36f, 34f, 36f), ThumbMark.Arrow(74f, 44f, 66f, 44f)))
    "shoulder_adjust" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Dashes(28f, 22f, 72f, 18f), ThumbMark.Arrow(32f, 24f, 30f, 20f)))
    "custom" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.DotM(38f, 34f, 2.2f, ACCENT), ThumbMark.DotM(50f, 40f, 2.2f, ACCENT),
      ThumbMark.Arrow(50f, 40f, 60f, 36f)))
    // Height adjust: both tracked legs stretched upward from the ankles (pose-anchored).
    "height_adjust" -> recipe(ThumbScene.BODY, marks = listOf(
      ThumbMark.Arrow(44f, 64f, 44f, 46f), ThumbMark.Arrow(56f, 64f, 56f, 46f),
      ThumbMark.Dashes(36f, 70f, 64f, 70f)))

    // --- RELIGHTING ----------------------------------------------------------------------------
    "relighting" -> recipe(ThumbScene.LIGHT, marks = listOf(
      ThumbMark.ConeM(88f, 4f, 135f, 26f, 70f, 0.25f), ThumbMark.GlyphM(7, 88f, 4f, 0.9f)))
    "face_light" -> recipe(ThumbScene.LIGHT, "frontal" to 1f)
    "shadow_recovery" -> recipe(ThumbScene.LIGHT, "darkSide" to 1f,
      marks = listOf(ThumbMark.Arrow(28f, 30f, 38f, 30f)))
    "highlight_control" -> recipe(ThumbScene.LIGHT, "hotSpot" to 1f,
      marks = listOf(ThumbMark.Ring(62f, 24f, 8f, ACCENT_SOFT, 1.2f)))
    "studio" -> recipe(ThumbScene.LIGHT, marks = listOf(
      ThumbMark.ConeM(6f, 6f, 55f, 16f, 55f, 0.3f),
      ThumbMark.ConeM(94f, 6f, 125f, 16f, 55f, -0.2f),
      ThumbMark.ConeM(50f, 0f, 90f, 14f, 48f, 0.15f)))
    "soft" -> recipe(ThumbScene.LIGHT, marks = listOf(ThumbMark.ConeM(50f, 2f, 90f, 34f, 58f, 0.2f)))
    "directional" -> recipe(ThumbScene.LIGHT, marks = listOf(ThumbMark.ConeM(88f, 8f, 140f, 10f, 66f, 0.35f)))
    "cinematic" -> recipe(ThumbScene.LIGHT, marks = listOf(
      ThumbMark.ConeM(86f, 4f, 138f, 12f, 62f, 0.55f),
      ThumbMark.ConeM(14f, 6f, 48f, 10f, 55f, -0.45f)))
    "light_natural" -> recipe(ThumbScene.LIGHT, marks = listOf(ThumbMark.ConeM(60f, 0f, 100f, 30f, 56f, 0.1f)))
    "relight_3d" -> recipe(ThumbScene.LIGHT, "grid" to 1f,
      marks = listOf(ThumbMark.ConeM(86f, 6f, 135f, 20f, 60f, 0.2f)))
    "background_balance" -> recipe(ThumbScene.LIGHT, "bgMatch" to 1f)
    "face_exposure" -> recipe(ThumbScene.LIGHT, "frontal" to 0.55f, marks = listOf(ThumbMark.GlyphM(10, 84f, 12f, 1f)))
    "portrait_contrast" -> recipe(ThumbScene.LIGHT, marks = listOf(ThumbMark.GlyphM(11, 84f, 12f, 1f)))
    "light_temperature" -> recipe(ThumbScene.LIGHT, "tempBar" to 1f)
    // Look presets added with the light-look replace contract - each needs its own UNIQUE
    // cone demo (RetouchThumbCoverageTest): warm/cool are mirrored amber/cool keys.
    "warm_light" -> recipe(ThumbScene.LIGHT, marks = listOf(ThumbMark.ConeM(50f, 0f, 90f, 26f, 58f, 0.45f)))
    "cool_light" -> recipe(ThumbScene.LIGHT, marks = listOf(ThumbMark.ConeM(50f, 0f, 90f, 26f, 58f, -0.4f)))
    "bright_face" -> recipe(ThumbScene.LIGHT, "frontal" to 0.8f,
      marks = listOf(ThumbMark.Sparkle(50f, 26f, 3f)))
    "portrait_light" -> recipe(ThumbScene.LIGHT, marks = listOf(
      ThumbMark.ConeM(20f, 4f, 60f, 18f, 52f, 0.3f),
      ThumbMark.ConeM(80f, 4f, 120f, 18f, 52f, 0.1f)))

    // --- CLEANUP -------------------------------------------------------------------------------
    "remove_objects" -> recipe(ThumbScene.CLEANUP, "blob" to 1f, "marquee" to 1f,
      marks = listOf(ThumbMark.Sparkle(66f, 26f, 3.6f)))
    "face_spots" -> recipe(ThumbScene.CLEANUP, "spots" to 1f)
    "stray_hair" -> recipe(ThumbScene.CLEANUP, "strays" to 1f)
    "background_distraction" -> recipe(ThumbScene.CLEANUP, "bgBlobs" to 1f)
    "inpainting" -> recipe(ThumbScene.CLEANUP, "diffuse" to 1f)
    "object_eraser" -> recipe(ThumbScene.CLEANUP, "eraser" to 1f)
    "smart_select" -> recipe(ThumbScene.CLEANUP, "lasso" to 1f)
    "content_fill" -> recipe(ThumbScene.CLEANUP, "checker" to 1f)
    "detail_reconstruction" -> recipe(ThumbScene.CLEANUP, "checker" to 0.5f,
      marks = listOf(ThumbMark.Sparkle(44f, 30f, 4f), ThumbMark.Sparkle(56f, 38f, 3f)))
    "background_repair" -> recipe(ThumbScene.CLEANUP, "feather" to 1f)
    "local_removal" -> recipe(ThumbScene.CLEANUP, "smallSpot" to 1f)
    "brush" -> recipe(ThumbScene.CLEANUP, "brushStroke" to 1f)

    // --- ADVANCED ------------------------------------------------------------------------------
    "master" -> recipe(ThumbScene.GLYPH, marks = listOf(ThumbMark.GlyphM(9, 50f, 30f, 2.2f)))
    "sculpt_refine" -> recipe(ThumbScene.GLYPH, marks = listOf(
      ThumbMark.DotM(50f, 30f, 4f, ACCENT), ThumbMark.Arrow(30f, 14f, 42f, 24f),
      ThumbMark.Arrow(70f, 46f, 58f, 36f)))
    "mask_feather" -> recipe(ThumbScene.GLYPH, marks = listOf(ThumbMark.GlyphM(2, 50f, 30f, 2.2f)))
    "temporal" -> recipe(ThumbScene.GLYPH, marks = listOf(ThumbMark.GlyphM(6, 50f, 30f, 2.2f)))

    else -> null
  }

  /** Convenience for panel code: never null, unknown ids fall back to a neutral glyph. */
  fun forTool(spec: RetouchToolSpec): RetouchThumbRecipe = recipeFor(spec.id)
    ?: recipe(ThumbScene.GLYPH, marks = listOf(ThumbMark.GlyphM(4, 50f, 30f, 2f)))

  /** Tools whose recipe is a per-face demo (used by tests to keep the portrait set honest). */
  fun categoryUsesScene(category: RetouchCategory): ThumbScene = when (category) {
    RetouchCategory.SKIN -> ThumbScene.SKIN_FACE
    RetouchCategory.FACE -> ThumbScene.WARP_FACE
    RetouchCategory.EYES_LIPS -> ThumbScene.EYES
    RetouchCategory.MAKEUP -> ThumbScene.MAKEUP_FACE
    RetouchCategory.HAIR -> ThumbScene.HAIR
    RetouchCategory.BODY -> ThumbScene.BODY
    RetouchCategory.RELIGHTING -> ThumbScene.LIGHT
    RetouchCategory.CLEANUP -> ThumbScene.CLEANUP
    RetouchCategory.ADVANCED -> ThumbScene.GLYPH
  }
}

// ================================================================================================
// PAINTER - Compose DrawScope rendering of the recipes above. Design grid: RetouchThumbGrid
// (100 x 64 units) - the ONE place the grid and its card aspect ratio are declared.
// ================================================================================================

/** Draws a thumbnail recipe into the current bounds. */
fun DrawScope.drawRetouchThumb(r: RetouchThumbRecipe) {
  drawBackground()
  val p = r.p
  val c = r.c
  when (r.scene) {
    ThumbScene.SKIN_FACE -> drawSkinFace(p, c)
    ThumbScene.WARP_FACE -> drawHead()
    ThumbScene.EYES -> drawEyesScene(p)
    ThumbScene.SMILE -> drawSmileScene(p)
    ThumbScene.LIPS -> drawLipsScene(p, c)
    ThumbScene.MAKEUP_FACE -> drawMakeupFace(p, c)
    ThumbScene.HAIR -> drawHairScene(p, c)
    ThumbScene.BODY -> drawBodyScene()
    ThumbScene.LIGHT -> drawLightScene(p)
    ThumbScene.CLEANUP -> drawCleanupScene(p)
    ThumbScene.GLYPH -> Unit
  }
  r.marks.forEach { drawMark(it) }
}

// --- grid helpers (100 x 64 design space) --------------------------------------------------------

private fun DrawScope.gx(x: Float) = x * RetouchThumbGrid.scaleX(size.width)
private fun DrawScope.gy(y: Float) = y * RetouchThumbGrid.scaleY(size.height)
private fun DrawScope.gs(v: Float) = v * RetouchThumbGrid.unit(size.height)
private fun DrawScope.col(argb: Long) = Color(argb.toInt())
private fun DrawScope.colA(argb: Long, alpha: Float) = Color(argb.toInt()).copy(alpha = alpha)

private fun DrawScope.drawBackground() {
  drawRect(Brush.verticalGradient(listOf(Color(0xFF1A2438), Color(0xFF0B101C))))
}

private fun stroke(color: Color, w: Float) = Stroke(width = w, cap = StrokeCap.Round)
private val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 3.4f), 0f)

// --- the shared stylized head (front portrait) ----------------------------------------------------

private fun DrawScope.drawHead(smile: Float = 0f, skinTone: Long = SKIN, hairTone: Long = HAIR_DARK) {
  val cx = 50f
  val cy = 30f
  val rx = 19f
  val ry = 24f
  // shoulders / shirt
  val shirt = Path().apply {
    moveTo(gx(22f), gy(64f))
    quadraticBezierTo(gx(30f), gy(52f), gx(44f), gy(50f))
    lineTo(gx(56f), gy(50f))
    quadraticBezierTo(gx(70f), gy(52f), gx(78f), gy(64f))
    close()
  }
  drawPath(shirt, colA(0xFF3B4A68L, 0.9f))
  // neck
  drawRoundRect(colA(SKIN_DEEP, 0.95f), Offset(gx(45.5f), gy(46f)), Size(gs(9f), gs(12f)), CornerRadius(gs(3f)))
  // head
  drawOval(col(skinTone), Offset(gx(cx - rx), gy(cy - ry)), Size(gs(rx * 2), gs(ry * 2)))
  // ears
  drawCircle(colA(skinTone, 0.95f), gs(2.4f), Offset(gx(cx - rx), gy(cy + 2f)))
  drawCircle(colA(skinTone, 0.95f), gs(2.4f), Offset(gx(cx + rx), gy(cy + 2f)))
  // hair cap
  val hair = Path().apply {
    moveTo(gx(cx - rx - 1.5f), gy(cy + 1f))
    quadraticBezierTo(gx(cx - rx - 3f), gy(cy - ry - 2.5f), gx(cx), gy(cy - ry - 1.5f))
    quadraticBezierTo(gx(cx + rx + 3f), gy(cy - ry - 2.5f), gx(cx + rx + 1.5f), gy(cy + 1f))
    quadraticBezierTo(gx(cx + rx * 0.55f), gy(cy - ry * 0.52f), gx(cx), gy(cy - ry * 0.5f))
    quadraticBezierTo(gx(cx - rx * 0.55f), gy(cy - ry * 0.52f), gx(cx - rx - 1.5f), gy(cy + 1f))
    close()
  }
  drawPath(hair, col(hairTone))
  // brows
  drawLine(colA(0xFF2A1D17L, 0.9f), Offset(gx(cx - 10f), gy(cy - 5f)), Offset(gx(cx - 4f), gy(cy - 5.8f)), gs(1.5f), StrokeCap.Round)
  drawLine(colA(0xFF2A1D17L, 0.9f), Offset(gx(cx + 4f), gy(cy - 5.8f)), Offset(gx(cx + 10f), gy(cy - 5f)), gs(1.5f), StrokeCap.Round)
  // eyes
  listOf(-1f, 1f).forEach { s ->
    val ex = cx + 7f * s
    drawOval(Color(0xFFF6F1EA), Offset(gx(ex - 3.2f), gy(cy - 1.8f)), Size(gs(6.4f), gs(4f)))
    drawCircle(Color(0xFF3A2A20), gs(1.55f), Offset(gx(ex), gy(cy + 0.2f)))
    drawCircle(Color(0xFF141414), gs(0.75f), Offset(gx(ex), gy(cy + 0.2f)))
    drawCircle(Color(0xFFFFFFFF).copy(alpha = 0.85f), gs(0.45f), Offset(gx(ex - 0.6f), gy(cy - 0.5f)))
    drawArc(colA(0xFF2A1D17L, 0.55f), 200f, 140f, false, Offset(gx(ex - 3.2f), gy(cy - 2.4f)), Size(gs(6.4f), gs(4f)), style = stroke(Color(0xFF2A1D17), 0.8f))
  }
  // nose
  drawLine(colA(0xFFB2826AL, 0.85f), Offset(gx(cx), gy(cy + 3f)), Offset(gx(cx - 1f), gy(cy + 8.5f)), gs(1.2f), StrokeCap.Round)
  drawArc(colA(0xFFB2826AL, 0.85f), 20f, 140f, false, Offset(gx(cx - 2.4f), gy(cy + 7f)), Size(gs(4.8f), gs(3.2f)), style = stroke(Color(0xFFB2826A), 1.1f))
  // lips (smile lifts the corners)
  val ly = cy + 14.5f
  val lift = smile * 1.6f
  val lips = Path().apply {
    moveTo(gx(cx - 5f), gy(ly + lift * 0.4f))
    quadraticBezierTo(gx(cx - 2.5f), gy(ly - 1.6f), gx(cx), gy(ly - 1f))
    quadraticBezierTo(gx(cx + 2.5f), gy(ly - 1.6f), gx(cx + 5f), gy(ly + lift * 0.4f))
    quadraticBezierTo(gx(cx), gy(ly + 4f + lift), gx(cx - 5f), gy(ly + lift * 0.4f))
    close()
  }
  drawPath(lips, colA(LIP, 0.92f))
}

// --- scene: skin face ----------------------------------------------------------------------------

private fun DrawScope.drawSkinFace(p: Map<String, Float>, c: Map<String, Long>) {
  drawHead(p["smile"] ?: 0f, c["skinTone"] ?: SKIN, c["hairTone"] ?: HAIR_DARK)
  val blemish = p["blemish"] ?: 0f
  val acne = p["acne"] ?: 0f
  val wrinkle = p["wrinkle"] ?: 0f
  val darkCircle = p["darkCircle"] ?: 0f
  val toneUneven = p["toneUneven"] ?: 0f
  val pores = p["pores"] ?: 0f
  val smooth = p["smooth"] ?: 0f
  val detail = p["detail"] ?: 0f
  val glow = p["glow"] ?: 0f
  val contour = p["contour"] ?: 0f

  if (toneUneven > 0f) {
    // uneven patch on the left cheek
    drawOval(colA(0xFFA87150L, 0.4f), Offset(gx(33f), gy(30f)), Size(gs(13f), gs(16f)))
  }
  if (smooth > 0f) {
    // soft "retouched" veil over the left half
    drawRect(colA(0xFFD8AE93L, 0.16f * smooth), Offset(0f, 0f), Size(gx(50f), size.height))
  }
  if (blemish > 0f) {
    listOf(40f to 34f, 46f to 38f, 38f to 26f).forEach { (x, y) ->
      drawCircle(colA(SPOT_RED, 0.8f), gs(1.5f), Offset(gx(x), gy(y)))
    }
  }
  if (acne > 0f) {
    drawCircle(colA(SPOT_RED, 0.9f), gs(2.6f), Offset(gx(63f), gy(36f)))
    drawCircle(colA(0xFFE8B4AAL, 0.9f), gs(0.9f), Offset(gx(62.4f), gy(35.4f)))
    drawCircle(colA(SPOT_RED, 0.7f), gs(1.8f), Offset(gx(57f), gy(42f)))
  }
  if (wrinkle > 0f) {
    listOf(1f, 2f, 3f).forEach { i ->
      drawArc(colA(0xFF8A5A46L, 0.55f), 200f, 140f, false,
        Offset(gx(42f), gy(14f + i * 2.6f)), Size(gs(16f), gs(5f)),
        style = stroke(Color(0xFF8A5A46), 0.9f))
    }
    drawArc(colA(0xFF8A5A46L, 0.4f), 120f, 60f, false, Offset(gx(58f), gy(36f)), Size(gs(7f), gs(7f)), style = stroke(Color(0xFF8A5A46), 0.9f))
  }
  if (darkCircle > 0f) {
    drawArc(colA(0xFF6E4A3EL, 0.55f), 0f, 180f, false, Offset(gx(40f), gy(31f)), Size(gs(7.6f), gs(4.6f)), style = stroke(Color(0xFF6E4A3E), 2.2f))
    drawArc(colA(0xFF6E4A3EL, 0.55f), 0f, 180f, false, Offset(gx(52.4f), gy(31f)), Size(gs(7.6f), gs(4.6f)), style = stroke(Color(0xFF6E4A3E), 2.2f))
  }
  if (pores > 0f) {
    // micro-texture stipple on the cheeks
    val dots = listOf(36f to 30f, 40f to 34f, 34f to 38f, 44f to 28f, 60f to 32f, 64f to 36f, 58f to 40f, 66f to 28f, 42f to 42f, 62f to 44f)
    dots.forEach { (x, y) ->
      drawCircle(colA(0xFF8A5A46L, 0.3f * pores), gs(0.55f), Offset(gx(x), gy(y)))
    }
  }
  if (detail > 0f) {
    drawRect(colA(0xFFFFFFFFL, 0.08f), Offset(gx(30f), gy(26f)), Size(gs(40f), gs(22f)))
  }
  if (glow > 0f) {
    drawCircle(Brush.radialGradient(listOf(Color(0xFFFFE8C8).copy(alpha = 0.35f * glow), Color.Transparent), Offset(gx(50f), gy(30f)), gs(30f)), gs(30f), Offset(gx(50f), gy(30f)))
  }
  if (contour > 0f) {
    drawArc(colA(0xFF8A5A46L, 0.5f * contour), 90f, 90f, false, Offset(gx(24f), gy(20f)), Size(gs(26f), gs(30f)), style = stroke(Color(0xFF8A5A46), 4.5f))
    drawArc(colA(0xFF8A5A46L, 0.5f * contour), 0f, 90f, false, Offset(gx(50f), gy(20f)), Size(gs(26f), gs(30f)), style = stroke(Color(0xFF8A5A46), 4.5f))
  }
}

// --- scene: eyes closeup -------------------------------------------------------------------------

private fun DrawScope.drawEyesScene(p: Map<String, Float>) {
  val bright = p["bright"] ?: 0f
  val bag = p["bag"] ?: 0f
  val lid = p["lid"] ?: 0f
  val halo = p["halo"] ?: 0f
  val whiteFix = p["whiteFix"] ?: 0f
  val lashes = p["lashes"] ?: 0f
  val irisRing = p["irisRing"] ?: 0f
  val radial = p["radial"] ?: 0f

  fun eye(cxx: Float) {
    val almond = Path().apply {
      moveTo(gx(cxx - 12f), gy(32f))
      quadraticBezierTo(gx(cxx), gy(21f), gx(cxx + 12f), gy(32f))
      quadraticBezierTo(gx(cxx), gy(42f), gx(cxx - 12f), gy(32f))
      close()
    }
    // socket shading
    drawCircle(colA(0xFF6E4A3EL, 0.18f), gs(14f), Offset(gx(cxx), gy(31f)))
    clipPath(almond) {
      val sclera = if (whiteFix > 0f) Color(0xFFFAF7F0) else Color(0xFFEFE6DA)
      drawPath(almond, sclera)
      if (whiteFix > 0f) drawRect(colA(0xFFF6D9A8L, 0.5f), Offset(gx(cxx - 12f), gy(21f)), Size(gs(24f), gs(21f)))
      drawCircle(Color(0xFF4A6E8C), gs(4.8f), Offset(gx(cxx), gy(32.5f)))
      drawCircle(Color(0xFF1E1410), gs(2.1f), Offset(gx(cxx), gy(32.5f)))
      drawCircle(Color(0xFFFFFFFF), gs(1f), Offset(gx(cxx - 1.8f), gy(30.6f)))
      if (radial > 0f) {
        for (i in 0 until 12) {
          val a = Math.toRadians((i * 30).toDouble())
          drawLine(colA(0xFF2E4A66L, 0.7f), Offset(gx(cxx + (cos(a) * 2.6f).toFloat()), gy(32.5f + (sin(a) * 2.6f).toFloat())),
            Offset(gx(cxx + (cos(a) * 4.4f).toFloat()), gy(32.5f + (sin(a) * 4.4f).toFloat())), gs(0.5f))
        }
      }
    }
    if (irisRing > 0f) {
      drawCircle(colA(ACCENT, 0.85f), gs(5.4f), Offset(gx(cxx), gy(32.5f)), style = stroke(Color(ACCENT.toInt()), 1.1f))
    }
    drawPath(almond, Color(0xFF2A1D17), style = stroke(Color(0xFF2A1D17), 1.3f))
    // upper lid crease
    drawArc(colA(0xFF6E4A3EL, 0.4f + 0.4f * lid), 195f, 150f, false, Offset(gx(cxx - 12f), gy(20f)), Size(gs(24f), gs(13f)), style = stroke(Color(0xFF6E4A3E), 1f))
    if (lashes > 0f) {
      listOf(-9f to 22.5f, -4f to 20.8f, 2f to 20.6f, 7f to 22f).forEach { (dx, dy) ->
        drawLine(Color(0xFF1E1410), Offset(gx(cxx + dx), gy(dy)), Offset(gx(cxx + dx - 1.6f), gy(dy - 4.2f)), gs(1.1f), StrokeCap.Round)
      }
    }
    if (bag > 0f) {
      drawArc(colA(0xFF6E4A3EL, 0.55f), 15f, 150f, false, Offset(gx(cxx - 9f), gy(40f)), Size(gs(18f), gs(9f)), style = stroke(Color(0xFF6E4A3E), 2.4f))
    }
    if (bright > 0f || halo > 0f) {
      val a = 0.22f * bright + 0.3f * halo
      drawCircle(Brush.radialGradient(listOf(Color(0xFFFFE8C8).copy(alpha = a), Color.Transparent), Offset(gx(cxx), gy(32f)), gs(16f)), gs(16f), Offset(gx(cxx), gy(32f)))
    }
  }
  eye(32f)
  eye(68f)
}

// --- scene: smile (teeth) ------------------------------------------------------------------------

private fun DrawScope.drawSmileScene(p: Map<String, Float>) {
  val shade = p["shade"] ?: 0f
  val bright = p["bright"] ?: 0f
  val detail = p["detail"] ?: 0f
  val warm = p["warm"] ?: 0f
  // lower-face framing
  drawOval(colA(SKIN, 0.35f), Offset(gx(6f), gy(-12f)), Size(gs(88f), gs(70f)))
  // mouth opening
  val mouth = Path().apply {
    moveTo(gx(30f), gy(28f))
    quadraticBezierTo(gx(50f), gy(22f), gx(70f), gy(28f))
    quadraticBezierTo(gx(50f), gy(50f), gx(30f), gy(28f))
    close()
  }
  drawPath(mouth, Color(0xFF4A2A28))
  clipPath(mouth) {
    // upper + lower lip bands over the teeth
    val tooth = if (warm > 0f) Color(0xFFF2E3C4) else if (shade > 0f) Color(0xFFD9C9A8) else Color(0xFFF7F3EA)
    drawRect(tooth, Offset(gx(32f), gy(26f)), Size(gx(36f), gy(13f)))
    // tooth separations (micro detail)
    if (detail > 0f) {
      for (i in 1..5) drawLine(colA(0xFFB8A888L, 0.7f), Offset(gx(32f + i * 6f), gy(26f)), Offset(gx(32f + i * 6f), gy(38f)), gs(0.6f))
    }
    if (shade > 0f) drawRect(colA(0xFF8A6E4EL, 0.35f * shade), Offset(gx(32f), gy(26f)), Size(gx(36f), gy(13f)))
    if (bright > 0f) drawRect(colA(0xFFFFFFFFL, 0.22f * bright), Offset(gx(32f), gy(26f)), Size(gx(36f), gy(13f)))
  }
  // lips around the smile
  drawArc(colA(LIP, 0.95f), 195f, 150f, false, Offset(gx(26f), gy(20f)), Size(gs(48f), gs(20f)), style = stroke(Color(LIP.toInt()), 5f))
  drawArc(colA(LIP, 0.95f), 15f, 150f, false, Offset(gx(26f), gy(18f)), Size(gs(48f), gs(24f)), style = stroke(Color(LIP.toInt()), 6f))
}

// --- scene: lips closeup -------------------------------------------------------------------------

private fun DrawScope.drawLipsScene(p: Map<String, Float>, c: Map<String, Long>) {
  val lipColor = c["lip"] ?: LIP
  val smooth = p["smooth"] ?: 0f
  val def = p["def"] ?: 0f
  val gloss = p["gloss"] ?: 0f
  val bright = p["bright"] ?: 0f
  // framing face oval
  drawOval(colA(SKIN, 0.3f), Offset(gx(14f), gy(-16f)), Size(gs(72f), gs(96f)))
  val upper = Path().apply {
    moveTo(gx(26f), gy(34f))
    quadraticBezierTo(gx(36f), gy(22f), gx(46f), gy(28f))
    quadraticBezierTo(gx(50f), gy(30f), gx(54f), gy(28f))
    quadraticBezierTo(gx(64f), gy(22f), gx(74f), gy(34f))
    close()
  }
  val lower = Path().apply {
    moveTo(gx(26f), gy(34f))
    quadraticBezierTo(gx(50f), gy(52f), gx(74f), gy(34f))
    quadraticBezierTo(gx(50f), gy(42f), gx(26f), gy(34f))
    close()
  }
  drawPath(upper, colA(lipColor, if (smooth > 0f) 0.75f else 0.92f))
  drawPath(lower, colA(lipColor, if (smooth > 0f) 0.75f else 0.92f))
  if (def > 0f) {
    drawPath(upper, colA(0xFF6E1B2EL, 0.85f), style = stroke(Color(0xFF6E1B2E), 1.4f))
    drawPath(lower, colA(0xFF6E1B2EL, 0.85f), style = stroke(Color(0xFF6E1B2E), 1.4f))
  }
  if (gloss > 0f) {
    drawOval(colA(0xFFFFFFFFL, 0.55f * gloss), Offset(gx(42f), gy(36f)), Size(gs(14f), gs(5f)))
  }
  if (bright > 0f) drawPath(lower, colA(0xFFFFFFFFL, 0.16f * bright))
  // lip texture
  if (smooth < 1f) {
    for (i in 0..2) {
      drawLine(colA(0xFF000000L, 0.12f), Offset(gx(38f + i * 8f), gy(35f)), Offset(gx(40f + i * 8f), gy(40f)), gs(0.6f))
    }
  }
}

// --- scene: makeup face --------------------------------------------------------------------------

private fun DrawScope.drawMakeupFace(p: Map<String, Float>, c: Map<String, Long>) {
  drawHead(smile = 0.35f)
  val foundation = p["foundation"] ?: 0f
  val blush = p["blush"] ?: 0f
  val lipstick = p["lipstick"] ?: 0f
  val liner = p["liner"] ?: 0f
  val shadow = p["shadow"] ?: 0f
  val browFill = p["browFill"] ?: 0f
  val contour = p["contour"] ?: 0f
  val highlight = p["highlight"] ?: 0f
  val glow = p["glow"] ?: 0f
  val noseSide = p["noseSide"] ?: 0f
  val cheekArc = p["cheekArc"] ?: 0f
  val lipColor = c["lip"] ?: LIP_RED

  if (foundation > 0f) drawOval(colA(0xFFF5D6BEL, 0.28f * foundation), Offset(gx(31f), gy(6f)), Size(gs(38f), gs(48f)))
  if (blush > 0f) {
    drawCircle(colA(0xFFF4A0A0L, 0.5f * blush), gs(4.5f), Offset(gx(38f), gy(37f)))
    drawCircle(colA(0xFFF4A0A0L, 0.5f * blush), gs(4.5f), Offset(gx(62f), gy(37f)))
  }
  if (lipstick > 0f) drawOval(colA(lipColor, 0.85f * lipstick), Offset(gx(45f), gy(42.5f)), Size(gs(10f), gs(5.5f)))
  if (liner > 0f) {
    drawArc(Color(0xFF101010), 200f, 140f, false, Offset(gx(37f), gy(26f)), Size(gs(7f), gs(4.6f)), style = stroke(Color(0xFF101010), 1.3f))
    drawArc(Color(0xFF101010), 200f, 140f, false, Offset(gx(57f), gy(26f)), Size(gs(7f), gs(4.6f)), style = stroke(Color(0xFF101010), 1.3f))
  }
  if (shadow > 0f) {
    drawArc(colA(0xFF6B4A6EL, 0.55f * shadow), 200f, 140f, false, Offset(gx(36f), gy(21f)), Size(gs(9f), gs(7f)))
    drawArc(colA(0xFF6B4A6EL, 0.55f * shadow), 200f, 140f, false, Offset(gx(56f), gy(21f)), Size(gs(9f), gs(7f)))
  }
  if (browFill > 0f) {
    drawLine(colA(0xFF2E1E14L, 0.95f), Offset(gx(39f), gy(23.4f)), Offset(gx(46f), gy(22.4f)), gs(2.1f), StrokeCap.Round)
    drawLine(colA(0xFF2E1E14L, 0.95f), Offset(gx(54f), gy(22.4f)), Offset(gx(61f), gy(23.4f)), gs(2.1f), StrokeCap.Round)
  }
  if (contour > 0f) {
    drawArc(colA(0xFF7A4A38L, 0.4f * contour), 110f, 60f, false, Offset(gx(24f), gy(18f)), Size(gs(26f), gs(34f)), style = stroke(Color(0xFF7A4A38), 4f))
    drawArc(colA(0xFF7A4A38L, 0.4f * contour), 10f, 60f, false, Offset(gx(50f), gy(18f)), Size(gs(26f), gs(34f)), style = stroke(Color(0xFF7A4A38), 4f))
  }
  if (highlight > 0f) {
    drawCircle(colA(0xFFFFF2D8L, 0.6f * highlight), gs(2.2f), Offset(gx(41f), gy(33f)))
    drawCircle(colA(0xFFFFF2D8L, 0.6f * highlight), gs(2.2f), Offset(gx(59f), gy(33f)))
    drawCircle(colA(0xFFFFF2D8L, 0.6f * highlight), gs(1.8f), Offset(gx(50f), gy(18f)))
  }
  if (glow > 0f) {
    drawCircle(Brush.radialGradient(listOf(Color(0xFFFFE8C8).copy(alpha = 0.35f * glow), Color.Transparent), Offset(gx(50f), gy(30f)), gs(28f)), gs(28f), Offset(gx(50f), gy(30f)))
  }
  if (noseSide > 0f) {
    drawLine(colA(0xFF7A4A38L, 0.5f * noseSide), Offset(gx(47.4f), gy(30f)), Offset(gx(48.4f), gy(37.5f)), gs(1.8f), StrokeCap.Round)
    drawLine(colA(0xFF7A4A38L, 0.5f * noseSide), Offset(gx(52.6f), gy(30f)), Offset(gx(51.6f), gy(37.5f)), gs(1.8f), StrokeCap.Round)
  }
  if (cheekArc > 0f) {
    drawArc(colA(0xFF7A4A38L, 0.45f * cheekArc), 20f, 110f, false, Offset(gx(33f), gy(33f)), Size(gs(10f), gs(8f)), style = stroke(Color(0xFF7A4A38), 2.2f))
    drawArc(colA(0xFF7A4A38L, 0.45f * cheekArc), 50f, 110f, false, Offset(gx(57f), gy(33f)), Size(gs(10f), gs(8f)), style = stroke(Color(0xFF7A4A38), 2.2f))
  }
}

// --- scene: hair ---------------------------------------------------------------------------------

private fun DrawScope.drawHairScene(p: Map<String, Float>, c: Map<String, Long>) {
  val hairTone = c["hair"] ?: HAIR_AUBURN
  val sleek = p["sleek"] ?: 0f
  val flyaway = p["flyaway"] ?: 0f
  val shine = p["shine"] ?: 0f
  val grey = p["grey"] ?: 0f
  val density = p["density"] ?: 0f
  val frizz = p["frizz"] ?: 0f
  val detail = p["detail"] ?: 0f
  val root = p["root"] ?: 0f
  val streaks = p["streaks"] ?: 0f

  // head
  drawOval(col(SKIN), Offset(gx(34f), gy(20f)), Size(gs(32f), gs(40f)))
  // hair mass
  val hair = Path().apply {
    moveTo(gx(20f), gy(56f))
    cubicTo(gx(14f), gy(34f), gx(22f), gy(8f), gx(50f), gy(7f))
    cubicTo(gx(78f), gy(8f), gx(86f), gy(34f), gx(80f), gy(56f))
    quadraticBezierTo(gx(74f), gy(44f), gx(72f), gy(30f))
    quadraticBezierTo(gx(62f), gy(20f), gx(50f), gy(20f))
    quadraticBezierTo(gx(38f), gy(20f), gx(28f), gy(30f))
    quadraticBezierTo(gx(26f), gy(44f), gx(20f), gy(56f))
    close()
  }
  drawPath(hair, col(hairTone))
  if (root > 0f) {
    clipPath(hair) { drawRect(colA(0xFF1E1E24L, 0.75f), Offset(gx(14f), gy(4f)), Size(gx(72f), gy(14f))) }
  }
  if (grey > 0f) {
    clipPath(hair) { drawRect(colA(0xFFC8C4BCL, 0.5f), Offset(gx(14f), gy(4f)), Size(gx(36f), gy(56f))) }
  }
  // strands
  val strandAlpha = 0.25f + 0.35f * density + 0.25f * detail
  for (i in 0..4) {
    val x = 28f + i * 11f
    drawArc(colA(0xFFFFFFFFL, if (sleek > 0f) 0.10f else strandAlpha.coerceAtMost(0.6f)), 190f, 140f, false,
      Offset(gx(x - 4f), gy(8f)), Size(gs(20f), gs(34f)), style = stroke(Color(0xFFFFFFFF), 0.8f))
  }
  if (frizz > 0f) {
    for (i in 0..2) {
      val x = 22f + i * 6f
      drawLine(colA(0xFF000000L, 0.35f), Offset(gx(x), gy(14f + i * 3f)), Offset(gx(x + 2f), gy(11f + i * 3f)), gs(1f), StrokeCap.Round)
      drawLine(colA(0xFF000000L, 0.35f), Offset(gx(x + 2f), gy(11f + i * 3f)), Offset(gx(x + 1f), gy(8f + i * 3f)), gs(1f), StrokeCap.Round)
    }
  }
  if (flyaway > 0f) {
    listOf(24f to 12f, 30f to 9f, 74f to 12f, 68f to 9f).forEach { (x, y) ->
      drawLine(colA(hairTone, 0.9f), Offset(gx(x), gy(y)), Offset(gx(x - 3f), gy(y - 5f)), gs(1f), StrokeCap.Round)
    }
  }
  if (shine > 0f) {
    drawArc(Brush.horizontalGradient(listOf(Color.Transparent, Color(0xFFFFF2D8).copy(alpha = 0.55f * shine), Color.Transparent)), 180f, 80f, false,
      Offset(gx(28f), gy(8f)), Size(gs(44f), gs(26f)), style = stroke(Color.Transparent, 5f))
  }
  if (streaks > 0f) {
    for (i in 0..1) {
      drawArc(colA(0xFFE8D8B0L, 0.7f), 200f, 60f, false, Offset(gx(30f + i * 26f), gy(10f)), Size(gs(24f), gs(36f)), style = stroke(Color(0xFFE8D8B0), 2f))
    }
  }
  // face hint under the hair
  drawArc(colA(0xFF6E4A3EL, 0.5f), 20f, 140f, false, Offset(gx(38f), gy(24f)), Size(gs(24f), gs(28f)), style = stroke(Color(0xFF6E4A3E), 1f))
  drawCircle(colA(0xFF2A1D17L, 0.85f), gs(1.5f), Offset(gx(43f), gy(36f)))
  drawCircle(colA(0xFF2A1D17L, 0.85f), gs(1.5f), Offset(gx(57f), gy(36f)))
  drawArc(colA(LIP, 0.9f), 20f, 140f, false, Offset(gx(45f), gy(44f)), Size(gs(10f), gs(6f)), style = stroke(Color(LIP.toInt()), 1.6f))
}

// --- scene: body silhouette ----------------------------------------------------------------------

private fun DrawScope.drawBodyScene() {
  val body = colA(0xFF46587AL, 0.95f)
  // head
  drawCircle(body, gs(6f), Offset(gx(50f), gy(10f)))
  // torso
  val torso = Path().apply {
    moveTo(gx(38f), gy(18f))
    lineTo(gx(62f), gy(18f))
    lineTo(gx(59f), gy(34f))
    lineTo(gx(61f), gy(44f))
    lineTo(gx(39f), gy(44f))
    lineTo(gx(41f), gy(34f))
    close()
  }
  drawPath(torso, body)
  // arms
  drawLine(body, Offset(gx(38f), gy(19f)), Offset(gx(28f), gy(42f)), gs(4.4f), StrokeCap.Round)
  drawLine(body, Offset(gx(62f), gy(19f)), Offset(gx(72f), gy(42f)), gs(4.4f), StrokeCap.Round)
  // legs
  drawLine(body, Offset(gx(45f), gy(44f)), Offset(gx(43f), gy(62f)), gs(5.2f), StrokeCap.Round)
  drawLine(body, Offset(gx(55f), gy(44f)), Offset(gx(57f), gy(62f)), gs(5.2f), StrokeCap.Round)
}

// --- scene: light --------------------------------------------------------------------------------

private fun DrawScope.drawLightScene(p: Map<String, Float>) {
  drawHead()
  val frontal = p["frontal"] ?: 0f
  val darkSide = p["darkSide"] ?: 0f
  val hotSpot = p["hotSpot"] ?: 0f
  val grid = p["grid"] ?: 0f
  val bgMatch = p["bgMatch"] ?: 0f
  val tempBar = p["tempBar"] ?: 0f

  if (darkSide > 0f) drawRect(colA(0xFF0A1020L, 0.45f), Offset(0f, 0f), Size(gx(36f), size.height))
  if (frontal > 0f) {
    drawCircle(Brush.radialGradient(listOf(Color(0xFFFFE8C8).copy(alpha = 0.4f * frontal), Color.Transparent), Offset(gx(50f), gy(30f)), gs(30f)), gs(30f), Offset(gx(50f), gy(30f)))
  }
  if (hotSpot > 0f) {
    drawCircle(colA(0xFFFFF2D8L, 0.5f), gs(3.5f), Offset(gx(62f), gy(24f)))
  }
  if (grid > 0f) {
    for (i in 0..5) drawLine(colA(ACCENT, 0.25f), Offset(gx(20f + i * 12f), gy(4f)), Offset(gx(20f + i * 12f), gy(60f)), gs(0.5f))
    for (i in 0..4) drawLine(colA(ACCENT, 0.25f), Offset(gx(20f), gy(4f + i * 13f)), Offset(gx(80f), gy(4f + i * 13f)), gs(0.5f))
  }
  if (bgMatch > 0f) {
    drawRect(colA(0xFFD8E4F0L, 0.10f), Offset(0f, 0f), Size(size.width, gy(20f)))
    drawRect(colA(0xFF0A1020L, 0.25f), Offset(0f, gy(20f)), Size(size.width, size.height - gy(20f)))
  }
  if (tempBar > 0f) {
    drawRoundRect(Brush.horizontalGradient(listOf(Color(0xFFF0A858), Color(0xFFF1F5F9), Color(0xFF58A8F0))),
      Offset(gx(18f), gy(57f)), Size(gx(64f), gy(4f)), CornerRadius(gs(2f)))
  }
}

// --- scene: cleanup ------------------------------------------------------------------------------

private fun DrawScope.drawCleanupScene(p: Map<String, Float>) {
  // a "photo" card area
  drawRoundRect(colA(0xFF223048L, 0.9f), Offset(gx(6f), gy(8f)), Size(gx(88f), gy(48f)), CornerRadius(gs(3f)))
  val blob = p["blob"] ?: 0f
  val marquee = p["marquee"] ?: 0f
  val spots = p["spots"] ?: 0f
  val strays = p["strays"] ?: 0f
  val bgBlobs = p["bgBlobs"] ?: 0f
  val diffuse = p["diffuse"] ?: 0f
  val eraser = p["eraser"] ?: 0f
  val lasso = p["lasso"] ?: 0f
  val checker = p["checker"] ?: 0f
  val feather = p["feather"] ?: 0f
  val smallSpot = p["smallSpot"] ?: 0f
  val brushStroke = p["brushStroke"] ?: 0f

  // subject hint (person) inside the card
  drawCircle(colA(0xFF46587AL, 0.6f), gs(8f), Offset(gx(70f), gy(24f)))
  drawRoundRect(colA(0xFF46587AL, 0.6f), Offset(gx(60f), gy(34f)), Size(gs(20f), gs(22f)), CornerRadius(gs(5f)))

  if (blob > 0f) drawOval(colA(0xFF8A6E4EL, 0.85f), Offset(gx(22f), gy(24f)), Size(gs(18f), gs(13f)))
  if (spots > 0f) listOf(30f to 30f, 38f to 26f, 34f to 36f).forEach { (x, y) -> drawCircle(colA(SPOT_RED, 0.85f), gs(1.6f), Offset(gx(x), gy(y))) }
  if (strays > 0f) listOf(24f to 18f, 30f to 14f, 40f to 16f).forEach { (x, y) -> drawLine(colA(0xFF241A14L, 0.85f), Offset(gx(x), gy(y)), Offset(gx(x + 5f), gy(y - 6f)), gs(1.2f), StrokeCap.Round) }
  if (bgBlobs > 0f) { drawCircle(colA(0xFF6E5A3EL, 0.7f), gs(3.4f), Offset(gx(20f), gy(16f))); drawCircle(colA(0xFF6E5A3EL, 0.7f), gs(2.4f), Offset(gx(46f), gy(14f))) }
  if (diffuse > 0f) { drawCircle(colA(0xFF6E5A3EL, 0.7f), gs(6f), Offset(gx(31f), gy(30f))); listOf(24f to 24f, 38f to 24f, 24f to 36f, 38f to 36f).forEach { (x, y) -> drawCircle(colA(ACCENT, 0.6f), gs(1.2f), Offset(gx(x), gy(y))) } }
  if (lasso > 0f) drawOval(colA(0xFFB03050L, 0.5f), Offset(gx(22f), gy(22f)), Size(gs(20f), gs(16f)))
  if (checker > 0f) {
    for (i in 0..2) for (j in 0..1) {
      if ((i + j) % 2 == 0) drawRect(colA(0xFFB8C4D8L, 0.5f), Offset(gx(24f + i * 6f), gy(24f + j * 6f)), Size(gs(6f), gs(6f)))
    }
  }
  if (feather > 0f) {
    drawCircle(Brush.radialGradient(listOf(colA(0xFFB8C4D8L, 0.55f), Color.Transparent), Offset(gx(31f), gy(30f)), gs(12f)), gs(12f), Offset(gx(31f), gy(30f)))
  }
  if (smallSpot > 0f) drawCircle(colA(0xFF8A6E4EL, 0.85f), gs(3f), Offset(gx(31f), gy(30f)))
  if (brushStroke > 0f) drawLine(colA(ACCENT, 0.75f), Offset(gx(20f), gy(36f)), Offset(gx(46f), gy(24f)), gs(6f), StrokeCap.Round)
  if (marquee > 0f || lasso > 0f) {
    drawRoundRect(colA(ACCENT, 0.9f), Offset(gx(18f), gy(18f)), Size(gx(30f), gy(24f)), CornerRadius(gs(2f)), style = Stroke(gs(1.2f), pathEffect = dash))
  }
  if (eraser > 0f) {
    drawRoundRect(colA(0xFFF1A8B8L, 0.95f), Offset(gx(48f), gy(40f)), Size(gs(14f), gs(7f)), CornerRadius(gs(1.5f)))
    drawRoundRect(colA(0xFF7A8AA0L, 0.95f), Offset(gx(48f), gy(44f)), Size(gs(14f), gs(3f)), CornerRadius(gs(1f)))
  }
}

// --- marks ----------------------------------------------------------------------------------------

private fun DrawScope.drawMark(m: ThumbMark) {
  when (m) {
    is ThumbMark.Arrow -> {
      drawLine(colA(ACCENT, 0.95f), Offset(gx(m.x1), gy(m.y1)), Offset(gx(m.x2), gy(m.y2)), gs(1.5f), StrokeCap.Round)
      val ang = Math.atan2((m.y2 - m.y1).toDouble(), (m.x2 - m.x1).toDouble())
      val hl = 4.2f
      val h1x = m.x2 - (hl * cos(ang)).toFloat() + (hl * 0.5f * sin(ang)).toFloat()
      val h1y = m.y2 - (hl * sin(ang)).toFloat() - (hl * 0.5f * cos(ang)).toFloat()
      val h2x = m.x2 - (hl * cos(ang)).toFloat() - (hl * 0.5f * sin(ang)).toFloat()
      val h2y = m.y2 - (hl * sin(ang)).toFloat() + (hl * 0.5f * cos(ang)).toFloat()
      val head = Path().apply {
        moveTo(gx(m.x2), gy(m.y2)); lineTo(gx(h1x), gy(h1y)); lineTo(gx(h2x), gy(h2y)); close()
      }
      drawPath(head, colA(ACCENT, 0.95f))
    }
    is ThumbMark.Dashes -> drawLine(colA(ACCENT_SOFT, 0.85f), Offset(gx(m.x1), gy(m.y1)), Offset(gx(m.x2), gy(m.y2)), gs(1.1f), pathEffect = dash)
    is ThumbMark.DotM -> drawCircle(col(m.color), gs(m.r), Offset(gx(m.x), gy(m.y)))
    is ThumbMark.Sparkle -> {
      val cx = gx(m.x); val cy = gy(m.y); val r = gs(m.r)
      drawLine(colA(0xFFFFE8B0L, 0.95f), Offset(cx - r, cy), Offset(cx + r, cy), gs(0.9f), StrokeCap.Round)
      drawLine(colA(0xFFFFE8B0L, 0.95f), Offset(cx, cy - r), Offset(cx, cy + r), gs(0.9f), StrokeCap.Round)
      drawLine(colA(0xFFFFE8B0L, 0.6f), Offset(cx - r * 0.45f, cy - r * 0.45f), Offset(cx + r * 0.45f, cy + r * 0.45f), gs(0.7f), StrokeCap.Round)
      drawLine(colA(0xFFFFE8B0L, 0.6f), Offset(cx - r * 0.45f, cy + r * 0.45f), Offset(cx + r * 0.45f, cy - r * 0.45f), gs(0.7f), StrokeCap.Round)
    }
    is ThumbMark.Marquee -> drawRoundRect(colA(ACCENT, 0.9f), Offset(gx(m.l), gy(m.t)), Size(gx(m.r) - gx(m.l), gy(m.b) - gy(m.t)), CornerRadius(gs(1.5f)), style = Stroke(gs(1.1f), pathEffect = dash))
    is ThumbMark.Swipe -> {
      val path = Path()
      m.pts.forEachIndexed { i, v ->
        if (i % 2 == 0) { if (i == 0) path.moveTo(gx(v), gy(m.pts[i + 1])) else path.lineTo(gx(v), gy(m.pts[i + 1])) }
      }
      drawPath(path, colA(m.color, 0.8f), style = stroke(Color(m.color.toInt()), gs(m.width)))
    }
    is ThumbMark.ConeM -> {
      val src = Offset(gx(m.x), gy(m.y))
      val a = Math.toRadians(m.angleDeg.toDouble())
      val spread = Math.toRadians(m.spreadDeg.toDouble())
      val len = gs(m.len)
      val warm = m.warm
      val tint = if (warm >= 0f) Color(0xFFFFDFA8) else Color(0xFFA8D8FF)
      val alpha = if (kotlin.math.abs(warm) > 0.4f) 0.30f else 0.20f
      val cone = Path().apply {
        moveTo(src.x, src.y)
        lineTo(src.x + (cos(a - spread) * len).toFloat(), src.y + (sin(a - spread) * len).toFloat())
        lineTo(src.x + (cos(a + spread) * len).toFloat(), src.y + (sin(a + spread) * len).toFloat())
        close()
      }
      drawPath(cone, tint.copy(alpha = alpha))
      drawLine(tint.copy(alpha = 0.5f), src, Offset(src.x + (cos(a) * len).toFloat(), src.y + (sin(a) * len).toFloat()), gs(1f))
    }
    is ThumbMark.SplitLine -> drawLine(colA(ACCENT, 0.9f), Offset(gx(m.x), gy(4f)), Offset(gx(m.x), gy(60f)), gs(1.4f), pathEffect = dash)
    is ThumbMark.Ring -> drawCircle(col(m.color), gs(m.r), Offset(gx(m.x), gy(m.y)), style = stroke(Color(m.color.toInt()), gs(m.width)))
    is ThumbMark.SwatchDrop -> {
      drawRoundRect(col(m.color), Offset(gx(m.x - 6f), gy(m.y - 4f)), Size(gs(12f), gs(8f)), CornerRadius(gs(2.5f)))
      drawRoundRect(Color(0xFFFFFFFF).copy(alpha = 0.25f), Offset(gx(m.x - 6f), gy(m.y - 4f)), Size(gs(12f), gs(8f)), CornerRadius(gs(2.5f)), style = Stroke(gs(0.7f)))
    }
    is ThumbMark.GlyphM -> drawGlyph(m.id, m.x, m.y, m.s)
  }
}

/** Small concept glyphs: 0 soft waves, 1 sharp waves, 2 feather, 4 brush, 6 temporal, 7 sun/auto, 9 master dial, 10 exposure, 11 contrast. */
private fun DrawScope.drawGlyph(id: Int, x: Float, y: Float, s: Float) {
  val c = Offset(gx(x), gy(y))
  val r = gs(7f * s)
  when (id) {
    0 -> for (i in 0..2) drawArc(colA(ACCENT, 0.8f), 180f, 180f, false, Offset(c.x - r, c.y - r * 0.4f + i * r * 0.45f), Size(gs(14f * s), gs(4f * s)), style = stroke(colA(ACCENT, 0.8f), 1.2f))
    1 -> for (i in 0..2) drawArc(colA(ACCENT_SOFT, 0.9f), 180f, 90f, false, Offset(c.x - r + i * r * 0.5f, c.y - r * 0.4f + i * r * 0.45f), Size(gs(7f * s), gs(4f * s)), style = stroke(colA(ACCENT_SOFT, 0.9f), 1.2f))
    2 -> { drawCircle(colA(ACCENT, 0.15f), r, c); drawCircle(colA(ACCENT, 0.7f), r, c, style = stroke(colA(ACCENT, 0.7f), 1.2f)); drawCircle(colA(ACCENT_SOFT, 0.35f), r * 0.55f, c, style = stroke(colA(ACCENT_SOFT, 0.35f), 1f)) }
    4 -> { drawLine(colA(ACCENT, 0.9f), Offset(c.x - r * 0.6f, c.y + r * 0.6f), Offset(c.x + r * 0.4f, c.y - r * 0.4f), gs(2.2f * s), StrokeCap.Round); drawCircle(colA(ACCENT_SOFT, 0.85f), r * 0.45f, Offset(c.x - r * 0.7f, c.y + r * 0.7f)) }
    6 -> { listOf(-1f, 0f, 1f).forEach { i -> drawRoundRect(colA(ACCENT, if (i == 0f) 0.9f else 0.45f), Offset(c.x + i * r * 0.8f - r * 0.3f, c.y - r * 0.55f), Size(gs(5f * s), gs(11f * s)), CornerRadius(gs(1.2f))) } }
    7 -> { drawCircle(colA(0xFFFFD88AL, 0.9f), r * 0.45f, c); for (i in 0 until 8) { val a = Math.toRadians((i * 45).toDouble()); drawLine(colA(0xFFFFD88AL, 0.85f), Offset(c.x + (cos(a) * r * 0.62f).toFloat(), c.y + (sin(a) * r * 0.62f).toFloat()), Offset(c.x + (cos(a) * r * 0.95f).toFloat(), c.y + (sin(a) * r * 0.95f).toFloat()), gs(1.1f), StrokeCap.Round) } }
    9 -> { drawCircle(colA(ACCENT, 0.9f), r * 0.7f, c, style = stroke(colA(ACCENT, 0.9f), 1.4f)); drawLine(colA(ACCENT_SOFT, 0.95f), c, Offset(c.x, c.y - r * 0.7f), gs(1.3f), StrokeCap.Round); drawLine(colA(ACCENT_SOFT, 0.7f), c, Offset(c.x + r * 0.5f, c.y + r * 0.2f), gs(1.1f), StrokeCap.Round) }
    10 -> { drawCircle(colA(ACCENT, 0.85f), r * 0.62f, c, style = stroke(colA(ACCENT, 0.85f), 1.3f)); drawLine(colA(ACCENT_SOFT, 0.95f), Offset(c.x - r * 0.32f, c.y), Offset(c.x + r * 0.32f, c.y), gs(1.3f), StrokeCap.Round); drawLine(colA(ACCENT_SOFT, 0.95f), Offset(c.x, c.y - r * 0.32f), Offset(c.x, c.y + r * 0.32f), gs(1.3f), StrokeCap.Round) }
    11 -> { drawLine(colA(ACCENT, 0.5f), Offset(c.x - r * 0.8f, c.y + r * 0.7f), Offset(c.x - r * 0.1f, c.y - r * 0.7f), gs(1.2f)); drawLine(colA(ACCENT_SOFT, 0.9f), Offset(c.x - r * 0.1f, c.y - r * 0.7f), Offset(c.x + r * 0.8f, c.y + r * 0.7f), gs(1.2f)) }
  }
}
