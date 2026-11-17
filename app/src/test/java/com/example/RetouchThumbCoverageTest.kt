package com.example

import com.example.engine.retouch.core.RetouchCatalog
import com.example.ui.components.retouch.RetouchThumbs
import com.example.ui.components.retouch.ThumbScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Visual preset gallery contract: EVERY catalog tool must map to its own visual demo recipe,
 * and no two tools of the same category may render the SAME demo (that was the original bug -
 * every preset showed the identical generic leaf icon). Pure JVM - recipes are plain data.
 */
class RetouchThumbCoverageTest {

  @Test
  fun `every catalog tool has a thumbnail recipe`() {
    val missing = RetouchCatalog.ALL_TOOLS.filter { RetouchThumbs.recipeFor(it.id) == null }
    assertTrue("Tools without a visual demo recipe: ${missing.map { it.id }}", missing.isEmpty())
  }

  @Test
  fun `recipes are unique within each category`() {
    RetouchCatalog.PANEL_CATEGORIES.forEach { cat ->
      val tools = RetouchCatalog.toolsOf(cat)
      val dupes = tools.map { RetouchThumbs.recipeFor(it.id)!! }
        .groupingBy { it }.eachCount().filter { it.value > 1 }
      assertTrue(
        "Category ${cat.id} renders identical demos for: " +
          dupes.keys.joinToString { t -> tools.filter { RetouchThumbs.recipeFor(it.id) == t }.joinToString { it.id } },
        dupes.isEmpty(),
      )
    }
  }

  @Test
  fun `recipes differ across categories too (no shared generic card)`() {
    val all = RetouchCatalog.ALL_TOOLS.map { RetouchThumbs.recipeFor(it.id)!! }
    val dupes = all.groupingBy { it }.eachCount().filter { it.value > 1 }
    assertTrue("Identical demo recipes across categories: $dupes", dupes.isEmpty())
  }

  @Test
  fun `key tools use their expected demonstration scene`() {
    assertEquals(ThumbScene.SKIN_FACE, RetouchThumbs.recipeFor("smooth")!!.scene)
    assertEquals(ThumbScene.SKIN_FACE, RetouchThumbs.recipeFor("blemish")!!.scene)
    assertEquals(ThumbScene.SKIN_FACE, RetouchThumbs.recipeFor("dark_circle")!!.scene)
    assertEquals(ThumbScene.WARP_FACE, RetouchThumbs.recipeFor("slim")!!.scene)
    assertEquals(ThumbScene.WARP_FACE, RetouchThumbs.recipeFor("nose_slim")!!.scene)
    assertEquals(ThumbScene.EYES, RetouchThumbs.recipeFor("brighten")!!.scene)
    assertEquals(ThumbScene.SMILE, RetouchThumbs.recipeFor("whitening")!!.scene)
    assertEquals(ThumbScene.LIPS, RetouchThumbs.recipeFor("lip_color")!!.scene)
    assertEquals(ThumbScene.MAKEUP_FACE, RetouchThumbs.recipeFor("foundation")!!.scene)
    assertEquals(ThumbScene.HAIR, RetouchThumbs.recipeFor("hair_color")!!.scene)
    assertEquals(ThumbScene.BODY, RetouchThumbs.recipeFor("waist")!!.scene)
    assertEquals(ThumbScene.LIGHT, RetouchThumbs.recipeFor("studio")!!.scene)
    assertEquals(ThumbScene.CLEANUP, RetouchThumbs.recipeFor("smart_select")!!.scene)
    assertEquals(ThumbScene.GLYPH, RetouchThumbs.recipeFor("master")!!.scene)
  }

  @Test
  fun `unknown id returns null and forTool falls back to a neutral demo`() {
    assertEquals(null, RetouchThumbs.recipeFor("definitely_not_a_tool"))
    assertNotNull(RetouchThumbs.forTool(RetouchCatalog.toolOf("smooth")!!))
  }
}
