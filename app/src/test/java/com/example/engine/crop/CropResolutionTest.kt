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
