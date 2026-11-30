// LOCAL VERIFICATION ONLY. Allows compiling the REAL CompositionRenderGraph assembler without an
// Android SDK/GLES context. No GPU render is simulated: calling render() fails explicitly. Pixel
// evidence must come from LayerOrderRenderParityTest on a device, never from this harness.
package com.example.engine.composition.gpu

import com.example.domain.model.ChromaKeySettings
import com.example.domain.model.FilterSettings
import com.example.domain.model.VideoAdjustments
import com.example.engine.composition.ComposedFrame

class TransitionSourceTexture(val textureId: Int, val isOes: Boolean, val texMatrix: FloatArray?)
class ChromaBackgroundFrame

class GpuCompositionRenderer {
  class RenderReport

  fun render(
    frame: ComposedFrame,
    mainTextureId: Int,
    isMainOes: Boolean,
    mainTexMatrix: FloatArray?,
    overlayTextures: Map<String, Int>,
    overlayTexMatrices: Map<String, FloatArray>,
    overlayIsOes: Map<String, Boolean>,
    viewportWidth: Int,
    viewportHeight: Int,
    timelineAdjustments: VideoAdjustments,
    timelineFilter: FilterSettings,
    chromaKey: ChromaKeySettings,
    chromaBackgroundFrame: ChromaBackgroundFrame?,
    cutoutBackgroundFrame: ChromaBackgroundFrame?,
    canvasBackgroundColor: Long?,
    flipYForEncoder: Boolean,
    flipXForEncoder: Boolean,
    transitionBefore: TransitionSourceTexture?,
    transitionAfter: TransitionSourceTexture?,
    deterministicMasks: Boolean
  ): RenderReport = error("A real GLES context is required; the JVM assembly harness must not render")
}
