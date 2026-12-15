#ifndef RENDER_TYPES_H
#define RENDER_TYPES_H

// DP-16: shared render types extracted from the deleted dead GpuRenderEngine.{h,cpp}.
// The live NextGenGpuCompositionEngine (and native_bridge) still consume BlendMode,
// RenderLayer, LayerType and FrameBufferObject - only the dead GpuRenderEngine class
// itself (a GL_TEXTURE_2D-only engine never on the export path) was removed from the
// build. This header carries no implementation, only the type definitions.

#include <GLES3/gl3.h>
#include <vector>
#include <cstdint>

namespace ah_engine {

enum class BlendMode {
    NORMAL = 0,
    ADDITIVE = 1,
    MULTIPLY = 2,
    SCREEN = 3,
    PREMULTIPLIED = 4
};

enum class LayerType {
    BASE_VIDEO = 0,
    VIDEO = 1,
    IMAGE_STICKER = 2,
    EFFECT_OVERLAY = 3,
    TEXT = 4
};

struct RenderLayer {
    uint32_t id{0};
    GLuint textureId{0};
    LayerType type{LayerType::BASE_VIDEO};
    bool isVisible{true};
    int zOrder{0};

    float posX{0.0f};      // Center X in normalized viewport [-1.0, 1.0]
    float posY{0.0f};      // Center Y in normalized viewport [-1.0, 1.0]
    float scaleX{1.0f};
    float scaleY{1.0f};
    float rotation{0.0f};  // Rotation in degrees
    float width{1.0f};     // Normalized width relative to canvas [0.0 - 1.0]
    float height{1.0f};    // Normalized height relative to canvas [0.0 - 1.0]
    float opacity{1.0f};

    // UV Coordinates / Mapping
    float uOffset{0.0f};
    float vOffset{0.0f};
    float uScale{1.0f};
    float vScale{1.0f};

    BlendMode blendMode{BlendMode::NORMAL};

    // Custom transform matrix (4x4 column-major). Used if useCustomMatrix == true
    float transformMatrix[16];
    bool useCustomMatrix{false};
    // True only for a live SurfaceTexture / samplerExternalOES id. Kotlin converts
    // decoder OES frames to GL_TEXTURE_2D before compose, so this stays false there.
    bool isExternal{false};
};

struct FrameBufferObject {
    GLuint fboId{0};
    GLuint textureId{0};
    int width{0};
    int height{0};
    bool isValid{false};
};

} // namespace ah_engine

#endif // RENDER_TYPES_H
