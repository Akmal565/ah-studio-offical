package com.example.engine.retouch.core

import com.example.engine.retouch.skin.SkinLookPresets
import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks [RetouchBadges] - the ONE "is this card applied?" decision for every gallery row.
 *
 * The panel used to answer that question in the Compose file (`toolIsApplied`), in the skin row
 * (`SkinLookPresets.isActive`) and in the relight row (`RetouchPresets.isLightLookActive`), with
 * three different notions of "applied" and no test able to reach any of them. Two things are
 * pinned here:
 *  1. the three questions are about three DIFFERENT stores (skin map / `skinLook` / `lighting`),
 *     so a value in one store can never badge a card that reads another;
 *  2. the id `"smooth"` exists in BOTH the catalog (a SKIN tool writing the skin map) and the
 *     skin-look table (a look writing `skinLook`) - the ambiguity that makes a single
 *     `isApplied(state, id)` API wrong, and why the two entry points must stay separate.
 */
class RetouchBadgesTest {

  private val face = RetouchState.FACE_PRIMARY

  private fun tool(id: String): RetouchToolSpec =
    RetouchCatalog.toolOf(id) ?: throw AssertionError("catalog is missing '$id'")

  // ---- 1. the id collision is real and is resolved by the two entry points ------------------

  @Test
  fun theSameIdExistsInBothNamespaces_andTheTwoEntryPointsNeverCrossBadge() {
    assertNotNull("catalog ships a SKIN tool 'smooth'", RetouchCatalog.toolOf("smooth"))
    assertNotNull("the skin-look table ships a look 'smooth'", SkinLookPresets.byId("smooth"))
    assertEquals(RetouchCategory.SKIN, tool("smooth").category)

    // A skin-look selection must NOT badge the catalog card, which reads the skin MAP.
    val lookOnly = RetouchState().withFaceState(
      face,
      SkinLookPresets.applyPreset(RetouchFaceState(), "smooth"),
    )
    assertFalse(
      "a selected skin LOOK must not badge the catalog 'smooth' tool card",
      RetouchBadges.galleryCardApplied(lookOnly, face, tool("smooth")),
    )
    assertTrue(
      "the look row badge reads skinLook",
      RetouchBadges.skinLookCardApplied(lookOnly.faceState(face), "smooth"),
    )

    // A manual skin-map value must NOT badge the skin-look card.
    val mapOnly = RetouchToolStores.write(RetouchState(), face, tool("smooth"), 0.6f)
    assertFalse(
      "a skin MAP value must not badge the skin-look card",
      RetouchBadges.skinLookCardApplied(mapOnly.faceState(face), "smooth"),
    )
    // ...and the catalog card for a SKIN tool badges on the SKIN MAP BEING THE RECIPE
    // (RetouchPresets.isSkinLookActive), not on "some value is set": a skin value that no preset
    // configuration describes is an edit with no recipe name, so no card may claim it. This is
    // the documented one-check-at-a-time contract for the Skin gallery; the honest
    // per-intensity badge belongs to every other category (case 2 below).
    assertFalse(
      "a value no recipe describes must not badge a SKIN catalog card",
      RetouchBadges.galleryCardApplied(mapOnly, face, tool("smooth")),
    )
    // The map matching a recipe EXACTLY does badge it - the state really is that preset.
    val exact = RetouchToolStores.write(RetouchState(), face, tool("smooth"), 0.55f)
    assertTrue(
      "a skin map equal to the 'smooth' recipe badges the 'smooth' catalog card",
      RetouchBadges.galleryCardApplied(exact, face, tool("smooth")),
    )
  }

  // ---- 2. per-tool badges are honest for the categories that really coexist -----------------

  @Test
  fun everyNonPresetToolBadgesOnItsOwnStoredValue() {
    for (spec in RetouchCatalog.ALL_TOOLS) {
      // SKIN and the relighting LOOK presets use the mutually-exclusive recipe badge, which is
      // covered by its own cases below; everything else must be a plain intensity badge.
      val presetLike = spec.category == RetouchCategory.SKIN ||
        (spec.category == RetouchCategory.RELIGHTING && spec.id in RetouchPresets.LIGHT_LOOK_TOOLS)
      if (presetLike) continue

      val neutralBadge = RetouchBadges.galleryCardApplied(RetouchState(), face, spec)
      assertFalse("${spec.id}: a neutral state must not badge", neutralBadge)

      val edited = if (spec.category == RetouchCategory.CLEANUP || spec.category == RetouchCategory.ADVANCED) {
        RetouchToolStores.writeClipLevel(RetouchState(), spec, 0.6f)
      } else {
        RetouchToolStores.write(RetouchState(), face, spec, 0.6f)
      }
      assertTrue(
        "${spec.id}: a stored value must badge through the same store the writer chose",
        RetouchBadges.galleryCardApplied(edited, face, spec),
      )
    }
  }

  // ---- 3. master strength is neutral at 1.0, not at 0 ----------------------------------------

  @Test
  fun masterStrengthBadgesOnlyWhenAwayFromItsNeutralOfOne() {
    val master = tool(RetouchSliderMapping.MASTER_ID)
    assertFalse(
      "identity master (1.0) is neutral and must not badge",
      RetouchBadges.galleryCardApplied(RetouchState(), face, master),
    )
    val boosted = RetouchState().copy(masterIntensity = 1.6f)
    assertTrue(
      "master moved >1.0 must badge",
      RetouchBadges.galleryCardApplied(boosted, face, master),
    )
    val cut = RetouchState().copy(masterIntensity = 0.5f)
    assertTrue(
      "master moved <1.0 must badge",
      RetouchBadges.galleryCardApplied(cut, face, master),
    )
  }

  // ---- 4. skin recipe badge: ONE card at a time, cleared by drift ----------------------------

  @Test
  fun skinRecipeBadgesExactlyOneCard_andDriftClearsIt() {
    val config = RetouchPresets.configFor("adaptive")
      ?: throw AssertionError("'adaptive' must have a preset configuration")
    val applied = RetouchPresets.applyToState(RetouchState(), face, config)
    val badged = RetouchCatalog.SKIN_TOOLS.filter {
      RetouchBadges.galleryCardApplied(applied, face, it)
    }
    assertEquals(
      "one preset tap must badge exactly ONE catalog card (got ${badged.map { it.id }})",
      1,
      badged.size,
    )
    assertEquals(
      "the badged card is the preset that was tapped (a shared value key such as 'smooth' " +
        "must not light the bare Smooth card too)",
      "adaptive",
      badged.single().id,
    )

    // A manual slider edit on a key the recipe owns moves the state off the recipe.
    val drifted = RetouchToolStores.write(applied, face, tool("smooth"), 0.9f)
    assertFalse(
      "drifting a recipe value must clear the badge (the UI must not claim a preset it no longer is)",
      RetouchBadges.galleryCardApplied(drifted, face, tool("adaptive")),
    )
  }

  // ---- 5. relighting looks are mutually exclusive, and a selected positional light counts -----

  @Test
  fun relightLookBadgesExclusively_andHonoursTheSelectedLight() {
    val studio = tool("studio")
    val lightConfig = RetouchPresets.configFor("studio")
      ?: throw AssertionError("'studio' must have a light-look configuration")
    val applied = RetouchPresets.applyToState(RetouchState(), face, lightConfig)
    val badged = RetouchPresets.LIGHT_LOOK_TOOLS.filter { id ->
      val spec = RetouchCatalog.toolOf(id) ?: return@filter false
      RetouchBadges.galleryCardApplied(applied, face, spec)
    }
    assertEquals(
      "exactly one light look may be badged (got $badged)",
      listOf("studio"),
      badged,
    )

    // A positional light carrying lookId == tool id badges that look even before it is applied
    // to the state - the badge then describes the light the user is editing.
    assertTrue(
      "a selected light's look must badge its card",
      RetouchBadges.galleryCardApplied(RetouchState(), face, studio, selectedLightLookId = "studio"),
    )
    assertFalse(
      "an unrelated selected look must not badge this card",
      RetouchBadges.galleryCardApplied(RetouchState(), face, studio, selectedLightLookId = "soft"),
    )
  }

  // ---- 6. a badged look row is exactly the applied look ------------------------------------

  @Test
  fun lookRowBadgesExactlyTheActiveLook() {
    val picked = SkinLookPresets.applyPreset(RetouchFaceState(), "golden")
    val badged = SkinLookPresets.ALL.filter { RetouchBadges.skinLookCardApplied(picked, it.id) }
    assertEquals(
      "one look row card is badged (got ${badged.map { it.id }})",
      listOf("golden"),
      badged.map { it.id },
    )
    assertFalse(
      "clearing the look clears every badge",
      SkinLookPresets.ALL.any { RetouchBadges.skinLookCardApplied(SkinLookPresets.clearPreset(picked), it.id) },
    )
  }

  // ---- 7. isEdited is the single non-neutrality rule ----------------------------------------

  @Test
  fun isEditedMatchesTheSliderMappingLaw() {
    for (spec in RetouchCatalog.ALL_TOOLS) {
      val neutral = if (RetouchSliderMapping.isMaster(spec)) 1f else 0f
      assertFalse("${spec.id}: neutral must not be edited", RetouchBadges.isEdited(spec, neutral))
      assertEquals(
        "${spec.id}: isEdited must be the slider law's own answer",
        RetouchSliderMapping.isEdited(spec, 0.6f),
        RetouchBadges.isEdited(spec, 0.6f),
      )
    }
  }
}
