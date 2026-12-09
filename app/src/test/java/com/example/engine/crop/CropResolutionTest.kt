package com.example.engine.crop

import com.example.domain.model.CropSettings
import com.example.domain.model.VideoClip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CropResolutionTest {
  private val clip = VideoClip(name = "Photo")

  @Test fun missingAndFullFrameCropsResolveToNoCrop() {
    assertNull(resolvedCropOf(clip))
    assertNull(resolvedCropOf(clip.copy(crop = CropSettings())))
  }

  @Test fun resolvingTheCommittedCropNormalizesWithoutChangingTheClip() {
    val crop = CropSettings(left = 0.1f, rotationDegrees = 60f)
    val stored = clip.copy(crop = crop)
    assertEquals(crop.copy(rotationDegrees = CropSettings.MAX_ROTATION), resolvedCropOf(stored))
    assertEquals(crop, stored.crop)
  }


  @Test fun previewSessionSuppressesDraftAndCommittedCropForThatClipOnly() {
    val stored = clip.copy(crop = CropSettings(left = 0.15f))
    val otherStored = clip.copy(id = "other-clip", crop = CropSettings(top = 0.2f))
    try {
      CropEditSession.begin(stored.id)
      CropDraftRegistry.publish(stored.id, CropSettings(right = 0.1f))
      // The framed clip's crop is hidden (draft AND committed) so the preview shows the full source.
      assertNull(resolvedCropForPresentation(stored, includeDrafts = true))
      // Every OTHER clip still renders its own crop.
      assertEquals(otherStored.crop, resolvedCropForPresentation(otherStored, includeDrafts = true))
    } finally {
      CropEditSession.end()
      CropDraftRegistry.clear(stored.id)
    }
    // Closing the tool restores the committed window.
    assertEquals(CropSettings(left = 0.15f), resolvedCropForPresentation(stored, includeDrafts = true))
  }

  @Test fun previewSessionNeverChangesTheExportRead() {
    val stored = clip.copy(crop = CropSettings(left = 0.15f))
    try {
      CropEditSession.begin(stored.id)
      CropDraftRegistry.publish(stored.id, CropSettings(right = 0.1f))
      // Export presents with includeCropDrafts = false: the session must not leak into a file, so
      // the committed crop is still what an export reads.
      assertEquals(CropSettings(left = 0.15f), resolvedCropForPresentation(stored, includeDrafts = false))
      assertEquals(CropSettings(left = 0.15f), resolvedCropOf(stored, includeDrafts = false))
    } finally {
      CropEditSession.end()
      CropDraftRegistry.clear(stored.id)
    }
  }

  @Test fun clearingADraftRevealsTheCommittedWindow() {
    val crop = CropSettings(left = 0.1f)
    val stored = clip.copy(crop = crop)
    val draft = CropSettings(top = 0.2f)
    try {
      CropDraftRegistry.publish(stored.id, draft)
      assertEquals(draft, resolvedCropOf(stored))
    } finally {
      CropDraftRegistry.clear(stored.id)
    }
    assertEquals(crop, resolvedCropOf(stored))
  }
}
