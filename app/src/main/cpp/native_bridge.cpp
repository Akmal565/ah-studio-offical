#include <jni.h>
#include <android/log.h>
#include <vector>
#include "render/NextGenGpuCompositionEngine.h"

#define NATIVE_RENDER_LOG_TAG "NativeRenderBridgeJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, NATIVE_RENDER_LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, NATIVE_RENDER_LOG_TAG, __VA_ARGS__)

static constexpr int LAYER_STRIDE = 36;

static inline ah_engine::NextGenGpuCompositionEngine* getEngine(jlong handle) {
    return reinterpret_cast<ah_engine::NextGenGpuCompositionEngine*>(handle);
}

// Kotlin owns EGL. Never issue GL commands using an engine from another thread/context.
static inline ah_engine::NextGenGpuCompositionEngine* getCurrentEngine(JNIEnv* env, jlong handle) {
    auto* engine = getEngine(handle);
    if (engine && !engine->hasCurrentContext()) {
        LOGE("Native engine %p used without its owning EGL context/thread", engine);
        jclass type = env->FindClass("java/lang/IllegalStateException");
        if (type) env->ThrowNew(type, "Native renderer requires its owning EGL context on the render thread");
        return nullptr;
    }
    return engine;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeInit(JNIEnv* env, jobject, jint width, jint height) {
    auto* engine = new ah_engine::NextGenGpuCompositionEngine();
    if (!engine->init()) {
        delete engine;
        return 0L;
    }
    engine->resize(width, height);
    LOGI("Native Engine instance %p initialized (%dx%d)", engine, width, height);
    return reinterpret_cast<jlong>(engine);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeResize(JNIEnv* env, jobject, jlong handle, jint width, jint height) {
    auto* engine = getCurrentEngine(env, handle);
    if (engine && engine->isInitialized()) {
        engine->resize(width, height);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeRenderFrame(JNIEnv* env, jobject, jlong handle, jfloatArray data, jint count) {
    auto* engine = getCurrentEngine(env, handle);
    if (!engine || !engine->isInitialized() || !data || count <= 0) return;
    if (env->GetArrayLength(data) < count * LAYER_STRIDE) return;
    jfloat* p = env->GetFloatArrayElements(data, nullptr); if (!p) return;
    std::vector<ah_engine::RenderLayer> layers; layers.reserve(count);
    for (int i = 0; i < count; i++) {
        const int b = i * LAYER_STRIDE; ah_engine::RenderLayer l;
        l.id = static_cast<uint32_t>(p[b]); l.textureId = static_cast<GLuint>(p[b+1]); if (!l.textureId) continue;
        l.type = static_cast<ah_engine::LayerType>(static_cast<int>(p[b+2])); l.isVisible = p[b+3] > 0.5f; l.zOrder = static_cast<int>(p[b+4]);
        l.posX = p[b+5]; l.posY = p[b+6]; l.scaleX = p[b+7]; l.scaleY = p[b+8]; l.rotation = p[b+9]; l.width = p[b+10]; l.height = p[b+11]; l.opacity = p[b+12];
        l.uOffset = p[b+13]; l.vOffset = p[b+14]; l.uScale = p[b+15]; l.vScale = p[b+16]; l.blendMode = static_cast<ah_engine::BlendMode>(static_cast<int>(p[b+17]));
        l.useCustomMatrix = p[b+18] > 0.5f; if (l.useCustomMatrix) for (int m = 0; m < 16; m++) l.transformMatrix[m] = p[b+19+m];
        l.isExternal = p[b+35] > 0.5f;
        layers.push_back(l);
    }
    env->ReleaseFloatArrayElements(data, p, JNI_ABORT);
    engine->renderFrame(layers);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeRenderExternalTexture(JNIEnv* env, jobject, jlong handle, jint textureId, jfloatArray matrixArray) {
    auto* engine = getCurrentEngine(env, handle);
    if (!engine || !engine->isInitialized() || textureId <= 0) return;
    float matrix[16]; const float* ptr = nullptr;
    if (matrixArray && env->GetArrayLength(matrixArray) >= 16) {
        jfloat* p = env->GetFloatArrayElements(matrixArray, nullptr);
        if (p) {
            for (int i = 0; i < 16; i++) matrix[i] = p[i];
            env->ReleaseFloatArrayElements(matrixArray, p, JNI_ABORT);
            ptr = matrix;
        }
    }
    engine->renderExternalTexture(static_cast<GLuint>(textureId), ptr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeBeginOffscreen(JNIEnv* env, jobject, jlong handle) {
    auto* engine = getCurrentEngine(env, handle);
    if (!engine || !engine->isInitialized()) return JNI_FALSE;
    return engine->beginOffscreen() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeEndOffscreen(JNIEnv* env, jobject, jlong handle) {
    auto* engine = getCurrentEngine(env, handle);
    return (engine && engine->isInitialized()) ? static_cast<jint>(engine->endOffscreen()) : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeApplyEffect(
    JNIEnv* env, jobject, jlong handle, jint effectType, jfloat intensity, jfloat param1, jfloat param2, jfloat timeMs) {
    auto* engine = getCurrentEngine(env, handle);
    if (!engine || !engine->isInitialized()) return;
    ah_engine::NativeEffectPass pass;
    pass.type = static_cast<ah_engine::NativeEffectType>(effectType);
    pass.intensity = intensity;
    pass.param1 = param1;
    pass.param2 = param2;
    pass.timeMs = timeMs;
    engine->applyEffectPass(pass);
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeGetLastFrameMs(JNIEnv* env, jobject, jlong handle) {
    auto* engine = getCurrentEngine(env, handle);
    return (engine && engine->isInitialized()) ? engine->stats().lastFrameMs : 0.0f;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeOnContextLost(JNIEnv* env, jobject, jlong handle) {
    auto* engine = getEngine(handle);
    if (engine) engine->onContextLost();
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_engine_composition_gpu_NativeRenderBridge_nativeRelease(JNIEnv* env, jobject, jlong handle) {
    auto* engine = getEngine(handle);
    if (!engine) return;
    if (engine->isInitialized()) {
        // Kotlin owns EGL. When its context is no longer current (release after the GL thread
        // is gone) the context owns the GL resources and frees them itself; reset the handles
        // instead of issuing GL calls on a dead context. The C++ instance MUST be deleted on
        // every path — the old early-return here (getCurrentEngine also THROWS when no context
        // is current, skipping the delete) leaked the native allocation permanently.
        if (engine->hasCurrentContext()) {
            engine->release();
        } else {
            engine->onContextLost();
        }
    }
    LOGI("Native Engine instance %p cleanly released", engine);
    delete engine;
}
