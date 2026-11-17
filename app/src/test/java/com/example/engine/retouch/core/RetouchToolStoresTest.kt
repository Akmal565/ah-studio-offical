package com.example.engine.retouch.core

import com.example.engine.retouch.state.RetouchFaceState
import com.example.engine.retouch.state.RetouchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks [RetouchToolStores] - the ONE read/write/remove dispatch for every catalog tool.
 *
 * The dispatch used to be duplicated in four places (preset apply, preset remove, slider write,
 * slider reset), each with its own special cases: lip tools live in `lips`, `lip_color`'s ARGB in
 * `colors`, hair colours in `hair.colorArgb`, cleanup/advanced values on the CLIP state. A
 * divergence was invisible until a user found a dead control, so this suite drives every
 * shipped tool through write -> read -> remove and asserts the store the panel resets is the
 * store the engine renders.
 */
class RetouchToolStoresTest {

  private val face = RetouchState.FACE_PRIMARY

  private fun stateWith(tool: RetouchToolSpec, value: Float): RetouchState =
    RetouchToolStores.write(RetouchState(), face, tool, value)

  // ---- 1. write -> read round trip for every tool -------------------------------------------

  @Test
  fun everyToolRoundTripsItsValueThroughTheStoreItClaims() {
    for (tool in RetouchCatalog.ALL_TOOLS) {
      // Master Strength's neutral is 1.0, so 1.0 would be legal; 0.8 is a real edit for all.
      val value = 0.8f
      val state = if (tool.category == RetouchCategory.CLEANUP || tool.category == RetouchCategory.ADVANCED) {
        RetouchToolStores.writeClipLevel(RetouchState(), tool, value)
      } else {
        stateWith(tool, value)
      }
      assertEquals(
        "${tool.id}: value must read back from the store the writer chose",
        tool.clamp(value), RetouchToolStores.intensityOf(state, face, tool), 1e-5f,
      )
    }
  }

  @Test
  fun lipToolsGoToTheLipsMapAndEveryOtherEyesToolToEyes() {
    val lipIds = RetouchCatalog.LIP_TOOLS.map { it.id }.toSet()
    for (tool in RetouchCatalog.toolsOf(RetouchCategory.EYES_LIPS)) {
      val state = stateWith(tool, 0.5f)
      val fs = state.faceState(face)
      if (tool.id in lipIds) {
        assertEquals("${tool.id} must be stored in lips", 0.5f, fs.lips[tool.id] ?: -1f, 1e-5f)
        assertTrue("${tool.id} must not pollute eyes", fs.eyes[tool.id] == null)
      } else {
        assertEquals("${tool.id} must be stored in eyes", 0.5f, fs.eyes[tool.id] ?: -1f, 1e-5f)
        assertTrue("${tool.id} must not pollute lips", fs.lips[tool.id] == null)
      }
    }
  }

  @Test
  fun valuesAreClampedToTheToolRangeOnWrite() {
    for (tool in RetouchCatalog.ALL_TOOLS.filter { it.category != RetouchCategory.CLEANUP && it.category != RetouchCategory.ADVANCED }) {
      val state = stateWith(tool, 99f)
      assertEquals("${tool.id} must clamp to max", tool.max, RetouchToolStores.intensityOf(state, face, tool), 1e-5f)
      val low = stateWith(tool, -99f)
      assertEquals("${tool.id} must clamp to min", tool.min, RetouchToolStores.intensityOf(low, face, tool), 1e-5f)
    }
  }

  // ---- 2. remove is symmetric with write -----------------------------------------------------

  @Test
  fun removeClearsTheIntensityForEveryTool() {
    for (tool in RetouchCatalog.ALL_TOOLS) {
      val written = if (tool.category == RetouchCategory.CLEANUP || tool.category == RetouchCategory.ADVANCED) {
        RetouchToolStores.writeClipLevel(RetouchState(), tool, 0.7f)
      } else {
        stateWith(tool, 0.7f)
      }
      val removed = RetouchToolStores.remove(written, face, tool)
      // Master Strength's remove restores its NEUTRAL (1.0 = 100%), everything else goes to 0.
      val expected = if (tool.id == RetouchSliderMapping.MASTER_ID) 1f else 0f
      assertEquals(
        "${tool.id}: remove must restore the neutral value",
        expected, RetouchToolStores.intensityOf(removed, face, tool), 1e-6f,
      )
    }
  }

  @Test
  fun removeAndWriteRestoreIdentityForEveryTool() {
    for (tool in RetouchCatalog.ALL_TOOLS) {
      var state = RetouchState()
      state = if (tool.category == RetouchCategory.CLEANUP || tool.category == RetouchCategory.ADVANCED) {
        RetouchToolStores.writeClipLevel(state, tool, 0.6f)
      } else {
        RetouchToolStores.write(state, face, tool, 0.6f)
      }
      state = RetouchToolStores.remove(state, face, tool)
      assertTrue("${tool.id}: write -> remove must be identity, got $state", state.isIdentity())
    }
  }

  @Test
  fun removingAColourToolAlsoClearsItsColour() {
    val foundation = RetouchCatalog.toolOf("foundation")!!
    var state = stateWith(foundation, 0.6f)
    state = state.withFaceState(
      face,
      state.faceState(face).copy(makeup = state.faceState(face).makeup.copy(colors = mapOf("foundation" to 0xFFE3B79CL))),
    )
    val removed = RetouchToolStores.remove(state, face, foundation)
    assertTrue(
      "a reset must drop the ARGB too, or the layer keeps rendering",
      removed.faceState(face).makeup.colors["foundation"] == null,
    )
  }

  @Test
  fun removingAHairColourToolClearsTheHairArgbButOtherHairToolsDoNot() {
    val hairColor = RetouchCatalog.toolOf("hair_color")!!
    val hairShine = RetouchCatalog.toolOf("shine")!!
    var state = stateWith(hairColor, 0.6f)
    state = state.withFaceState(face, state.faceState(face).copy(hair = state.faceState(face).hair.copy(colorArgb = 0xFF3E2E22)))
    assertTrue(RetouchToolStores.remove(state, face, hairColor).faceState(face).hair.colorArgb == null)
    assertNotEquals(
      "a non-colour hair tool must not wipe the user's hair colour",
      null, RetouchToolStores.remove(state, face, hairShine).faceState(face).hair.colorArgb,
    )
  }

  @Test
  fun removingOneToolLeavesTheOthersAlone() {
    var state = stateWith(RetouchCatalog.toolOf("smooth")!!, 0.7f)
    state = stateWith(RetouchCatalog.toolOf("blemish")!!, 0.4f)
    state = RetouchToolStores.remove(state, face, RetouchCatalog.toolOf("smooth")!!)
    val fs = state.faceState(face)
    assertEquals(0f, fs.skin["smooth"] ?: 0f, 1e-6f)
    assertEquals(0.4f, fs.skin["blemish"]!!, 1e-5f)
  }

  // ---- 3. clip-level stores ------------------------------------------------------------------

  @Test
  fun cleanupValuesLiveOnTheClipNotTheFace() {
    val remove = RetouchCatalog.toolOf("remove_objects")!!
    val state = RetouchToolStores.writeClipLevel(RetouchState(), remove, 0.7f)
    assertEquals(0.7f, state.cleanup.intensityOf("remove_objects"), 1e-5f)
    assertTrue("cleanup must not create a face entry", state.faces.isEmpty())
    val cleared = RetouchToolStores.removeClipLevel(state, remove)
    assertEquals(0f, cleared.cleanup.intensityOf("remove_objects"), 1e-6f)
    assertTrue(cleared.isIdentity())
  }

  @Test
  fun masterStrengthWritesTheTwoStopRangeAndResetsToOne() {
    val master = RetouchCatalog.toolOf(RetouchSliderMapping.MASTER_ID)!!
    val boosted = RetouchToolStores.writeClipLevel(RetouchState(), master, 1.8f)
    assertEquals(1.8f, boosted.masterIntensity, 1e-5f)
    val reset = RetouchToolStores.removeClipLevel(boosted, master)
    assertEquals("master reset must restore the neutral 100%, not 0", 1f, reset.masterIntensity, 1e-6f)
  }

  @Test
  fun advancedToolsKeepTheirSignedRange() {
    val feather = RetouchCatalog.toolOf("mask_feather")!!
    val state = RetouchToolStores.writeClipLevel(RetouchState(), feather, -0.5f)
    assertEquals(-0.5f, state.advanced["mask_feather"]!!, 1e-5f)
    assertEquals(-0.5f, RetouchToolStores.intensityOf(state, face, feather), 1e-5f)
    assertTrue(RetouchToolStores.removeClipLevel(state, feather).advanced.isEmpty())
  }

  // ---- 4. colour store routing ----------------------------------------------------------------

  @Test
  fun colourStoreRoutingMatchesWhereTheEngineReadsTheArgb() {
    for (tool in RetouchCatalog.ALL_TOOLS.filter { it.needsColor }) {
      val store = RetouchToolStores.colorStoreOf(tool)
      when (tool.id) {
        "lip_color" -> assertEquals("lip_color must write the lips store", RetouchToolStores.STORE_LIPS, store)
        else -> if (tool.category == RetouchCategory.HAIR) {
          assertEquals("${tool.id} must write the hair store", RetouchToolStores.STORE_HAIR, store)
        } else {
          assertEquals("${tool.id} must write the makeup store", RetouchToolStores.STORE_MAKEUP, store)
        }
      }
    }
    // ... and tools that need no colour are never routed anywhere surprising.
    val smooth = RetouchCatalog.toolOf("smooth")!!
    assertEquals(RetouchToolStores.STORE_MAKEUP, RetouchToolStores.colorStoreOf(smooth))
  }

  /**
   * The store IDS are a contract between three files that never see each other at compile time:
   * this object (which names the stores), `StudioViewModel.setRetouchColor` (which writes them)
   * and `RetouchPanel.currentColorOf` (which reads them back for the selected swatch). A typo in
   * any one of them fails silently - the swatch just never shows as selected, or the colour
   * never reaches the engine - so the pinning happens here instead of on a device.
   */
  @Test
  fun colourStoreIdsRoundTripThroughTheStoreTheyName() {
    val colourTools = RetouchCatalog.ALL_TOOLS.filter { it.needsColor }
    assertTrue("the catalog ships colour tools", colourTools.isNotEmpty())
    for (tool in colourTools) {
      val store = RetouchToolStores.colorStoreOf(tool)
      val argb = 0xFF123456L
      // Mirror of StudioViewModel.setRetouchColor: same store ids, same destinations.
      val fs = when (store) {
        RetouchToolStores.STORE_LIPS -> RetouchFaceState(colors = mapOf(tool.id to argb))
        RetouchToolStores.STORE_MAKEUP ->
          RetouchFaceState(makeup = RetouchFaceState().makeup.copy(colors = mapOf(tool.id to argb)))
        RetouchToolStores.STORE_HAIR -> RetouchFaceState(hair = RetouchFaceState().hair.copy(colorArgb = argb))
        else -> throw AssertionError("${tool.id}: unknown colour store '$store'")
      }
      // Mirror of RetouchPanel.currentColorOf: read it back the way the swatch row does.
      val readBack = when (store) {
        RetouchToolStores.STORE_LIPS -> fs.colors[tool.id]
        RetouchToolStores.STORE_HAIR -> fs.hair.colorArgb
        else -> fs.makeup.colors[tool.id]
      }
      assertEquals("${tool.id}: the swatch must read back the ARGB it wrote", argb, readBack)
      // A reset clears exactly that store, so the control cannot stay half-applied.
      val afterReset = RetouchToolStores.remove(RetouchState().withFaceState(face, fs), face, tool)
      val readAfter = when (store) {
        RetouchToolStores.STORE_LIPS -> afterReset.faceState(face).colors[tool.id]
        RetouchToolStores.STORE_HAIR -> afterReset.faceState(face).hair.colorArgb
        else -> afterReset.faceState(face).makeup.colors[tool.id]
      }
      assertEquals("${tool.id}: reset must drop the colour it wrote", null, readAfter)
    }
  }

  // ---- 5. identity semantics -----------------------------------------------------------------

  @Test
  fun writingANeutralValueStillLeavesAStateTheFaceCodecCanDrop() {
    val smooth = RetouchCatalog.toolOf("smooth")!!
    val zero = stateWith(smooth, 0f)
    // withFaceState() drops an identity face, so a freshly opened panel stays "no retouch".
    assertTrue("a zero write must not make the clip look retouched", zero.isIdentity())
    assertEquals(RetouchFaceState(), zero.faceState(face))
  }
}
