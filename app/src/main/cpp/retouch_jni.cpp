// retouch_jni.cpp - Master Retouch native processing primitives (C++17).
//
// These are the CPU-side algorithms the retouch system needs that GLSL cannot express well:
//   1. Pyramid push-pull content-aware fill (Gortler et al. style) - real structure-propagating
//      inpainting for the Cleanup tools. NOT a blurred patch: the mask hole is filled level by
//      level from coarser scales, so image structure flows inward, then a short masked diffusion
//      relaxes the seams and the feathered write-back blends the fill into its surroundings.
//   2. Flood select - tap-point region growth by color distance for Smart Select.
//
// All functions operate on RGBA8888 byte arrays. The JNI class is
// com.example.engine.retouch.RetouchNative.

#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <cstdint>
#include <cmath>
#include <vector>
#include <algorithm>

#define LOG_TAG "RetouchJNI"
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kChannels = 4;

struct Mip {
    int w = 0, h = 0;
    std::vector<float> color;   // RGBA premultiplied by weight
    std::vector<float> weight;  // coverage
};

inline float maskAt(const std::vector<uint8_t>& mask, int mw, int mh, int x, int y) {
    if (x < 0 || y < 0 || x >= mw || y >= mh) return 0.f;
    return mask[y * mw + x] / 255.0f;
}

// Downsample by 2 with mask-weighted color averaging.
Mip downsample(const Mip& src) {
    Mip dst;
    dst.w = std::max(1, src.w / 2);
    dst.h = std::max(1, src.h / 2);
    dst.color.assign((size_t)dst.w * dst.h * kChannels, 0.f);
    dst.weight.assign((size_t)dst.w * dst.h, 0.f);
    for (int y = 0; y < dst.h; ++y) {
        for (int x = 0; x < dst.w; ++x) {
            float wsum = 0.f;
            float c[4] = {0.f, 0.f, 0.f, 0.f};
            for (int dy = 0; dy < 2; ++dy) {
                for (int dx = 0; dx < 2; ++dx) {
                    int sx = std::min(src.w - 1, x * 2 + dx);
                    int sy = std::min(src.h - 1, y * 2 + dy);
                    int si = sy * src.w + sx;
                    float w = src.weight[si];
                    if (w <= 0.f) continue;
                    wsum += w;
                    for (int ch = 0; ch < kChannels; ++ch) c[ch] += src.color[si * kChannels + ch] * w;
                }
            }
            int di = y * dst.w + x;
            if (wsum > 1e-6f) {
                for (int ch = 0; ch < kChannels; ++ch) dst.color[di * kChannels + ch] = c[ch] / wsum;
                dst.weight[di] = std::min(1.f, wsum / 4.f);
            }
        }
    }
    return dst;
}

// Upsample coarse level onto the finer level, filling holes (the "pull" pass).
void upsampleInto(const Mip& coarse, Mip& fine) {
    for (int y = 0; y < fine.h; ++y) {
        for (int x = 0; x < fine.w; ++x) {
            int fi = y * fine.w + x;
            if (fine.weight[fi] > 0.98f) continue;
            float cx = (x + 0.5f) * 0.5f - 0.5f;
            float cy = (y + 0.5f) * 0.5f - 0.5f;
            int x0 = (int)std::floor(cx), y0 = (int)std::floor(cy);
            int x1 = x0 + 1, y1 = y0 + 1;
            float fx = cx - x0, fy = cy - y0;
            x0 = std::max(0, std::min(coarse.w - 1, x0));
            x1 = std::max(0, std::min(coarse.w - 1, x1));
            y0 = std::max(0, std::min(coarse.h - 1, y0));
            y1 = std::max(0, std::min(coarse.h - 1, y1));
            const float w00 = (1 - fx) * (1 - fy), w10 = fx * (1 - fy);
            const float w01 = (1 - fx) * fy, w11 = fx * fy;
            float wsum = 0.f, c[4] = {0.f, 0.f, 0.f, 0.f};
            const int idx[4] = {y0 * coarse.w + x0, y0 * coarse.w + x1, y1 * coarse.w + x0, y1 * coarse.w + x1};
            const float wts[4] = {w00, w10, w01, w11};
            for (int k = 0; k < 4; ++k) {
                float w = coarse.weight[idx[k]] * wts[k];
                if (w <= 0.f) continue;
                wsum += w;
                for (int ch = 0; ch < kChannels; ++ch) c[ch] += coarse.color[idx[k] * kChannels + ch] * w;
            }
            if (wsum > 1e-6f) {
                // Blend only where the fine level has no data.
                float keep = fine.weight[fi];
                for (int ch = 0; ch < kChannels; ++ch) {
                    float filled = c[ch] / wsum;
                    fine.color[fi * kChannels + ch] =
                        fine.color[fi * kChannels + ch] * keep + filled * (1.f - keep);
                }
                fine.weight[fi] = std::min(1.f, keep + (1.f - keep) * 0.9f);
            }
        }
    }
}

// Masked Jacobi diffusion (relaxes the pull seams inside the hole only).
void diffuse(Mip& m, const std::vector<uint8_t>& maskBytes, int mw, int mh, int iterations) {
    for (int it = 0; it < iterations; ++it) {
        std::vector<float> prev = m.color;
        for (int y = 1; y < m.h - 1; ++y) {
            for (int x = 1; x < m.w - 1; ++x) {
                int mi = y * m.w + x;
                float hole = maskAt(maskBytes, mw, mh,
                    x * mw / std::max(1, m.w), y * mh / std::max(1, m.h));
                if (hole <= 0.02f) continue;
                int i = mi * kChannels;
                int l = (y * m.w + x - 1) * kChannels;
                int r = (y * m.w + x + 1) * kChannels;
                int u = ((y - 1) * m.w + x) * kChannels;
                int d = ((y + 1) * m.w + x) * kChannels;
                for (int ch = 0; ch < kChannels; ++ch) {
                    m.color[i + ch] = 0.25f * (prev[l + ch] + prev[r + ch] + prev[u + ch] + prev[d + ch]);
                }
            }
        }
    }
}

} // namespace

extern "C" {

/**
 * Content-aware fill of the masked region.
 * rgba: w*h*4 bytes (modified in place). mask: mw*mh bytes (0..255 = hole probability).
 */
JNIEXPORT void JNICALL
Java_com_example_engine_retouch_RetouchNative_nativePyramidFill(
    JNIEnv* env, jobject, jbyteArray jrgba, jint w, jint h, jbyteArray jmask, jint mw, jint mh,
    jint iterations) {
    // Audit E18 hardening: 64-bit size math (w*h*4 overflows int for absurd dimensions),
    // allocation guards, and null checks on GetByteArrayElements (returns nullptr on OOM -
    // dereferencing that is a native SIGSEGV no Kotlin try/catch can recover from).
    if (w <= 0 || h <= 0 || mw <= 0 || mh <= 0) return;
    const int64_t rgbaNeed = (int64_t)w * h * kChannels;
    const int64_t maskNeed = (int64_t)mw * mh;
    if (rgbaNeed > (int64_t)1 << 31 || maskNeed > (int64_t)1 << 31) return;  // absurd size guard
    const jsize rgbaLen = env->GetArrayLength(jrgba);
    if (rgbaLen < 0 || (int64_t)rgbaLen < rgbaNeed) return;
    const jsize maskLen = env->GetArrayLength(jmask);
    if (maskLen < 0 || (int64_t)maskLen < maskNeed) return;

    auto* rgba = env->GetByteArrayElements(jrgba, nullptr);
    if (rgba == nullptr) return;
    auto* mask = env->GetByteArrayElements(jmask, nullptr);
    if (mask == nullptr) {
        env->ReleaseByteArrayElements(jrgba, rgba, JNI_ABORT);
        return;
    }

    // Build the finest mip from the source image, treating unmasked pixels as known data.
    Mip base;
    base.w = w; base.h = h;
    base.color.assign((size_t)w * h * kChannels, 0.f);
    base.weight.assign((size_t)w * h, 0.f);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int i = y * w + x;
            int mi = (int)((float)y / h * mh) * mw + (int)((float)x / w * mw);
            float m = 1.f - (mask[mi] / 255.0f); // known = 1 - hole
            base.weight[i] = m;
            for (int ch = 0; ch < kChannels; ++ch) {
                base.color[i * kChannels + ch] =
                    ((uint8_t*)rgba)[i * kChannels + ch] / 255.0f * m;
            }
        }
    }

    // PUSH: build the pyramid.
    std::vector<Mip> pyramid;
    pyramid.push_back(base);
    while (pyramid.back().w > 2 && pyramid.back().h > 2 && pyramid.size() < 12) {
        pyramid.push_back(downsample(pyramid.back()));
    }
    // PULL: coarse-to-finite hole filling.
    for (int lvl = (int)pyramid.size() - 2; lvl >= 0; --lvl) {
        upsampleInto(pyramid[lvl + 1], pyramid[lvl]);
    }

    // Masked diffusion on the base level to relax seams.
    std::vector<uint8_t> maskCopy((size_t)mw * mh);
    memcpy(maskCopy.data(), mask, (size_t)mw * mh);
    diffuse(pyramid[0], maskCopy, mw, mh, std::max(2, iterations));

    // Write back with a feathered boundary.
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int i = y * w + x;
            int mi = (int)((float)y / h * mh) * mw + (int)((float)x / w * mw);
            float m = mask[mi] / 255.0f;
            if (m <= 0.004f) continue;
            for (int ch = 0; ch < 3; ++ch) {
                float filled = pyramid[0].color[i * kChannels + ch];
                float orig = ((uint8_t*)rgba)[i * kChannels + ch] / 255.0f;
                // Feather: full fill where m=1, original where m=0.
                float v = orig * (1.f - m) + filled * m;
                ((uint8_t*)rgba)[i * kChannels + ch] = (uint8_t)std::round(std::min(1.f, std::max(0.f, v)) * 255.f);
            }
        }
    }

    env->ReleaseByteArrayElements(jrgba, rgba, 0);
    env->ReleaseByteArrayElements(jmask, mask, JNI_ABORT);
}

/**
 * Flood select: grows a region from (sx, sy) where color distance to the seed color stays
 * within tolerance. Returns a mw*mh mask (0/255).
 */
JNIEXPORT jbyteArray JNICALL
Java_com_example_engine_retouch_RetouchNative_nativeFloodSelect(
    JNIEnv* env, jobject, jbyteArray jrgba, jint w, jint h, jint sx, jint sy, jfloat tolerance) {
    // Bounds guards first: every access below indexes rgba as w*h*kChannels, and a negative
    // w/h would underflow the size_t allocations. A mismatched buffer here used to be an
    // out-of-bounds read = native SIGSEGV, which no Kotlin try/catch can recover from.
    // Audit E18: 64-bit size math + null check on GetByteArrayElements (OOM returns nullptr).
    if (w <= 0 || h <= 0) return nullptr;
    const int64_t rgbaNeed = (int64_t)w * h * kChannels;
    if (rgbaNeed > (int64_t)1 << 31) return nullptr;  // absurd size guard
    const jsize rgbaLen = env->GetArrayLength(jrgba);
    if (rgbaLen < 0 || (int64_t)rgbaLen < rgbaNeed) return nullptr;
    auto* rgba = env->GetByteArrayElements(jrgba, nullptr);
    if (rgba == nullptr) return nullptr;
    std::vector<uint8_t> visited((size_t)w * h, 0);
    std::vector<uint8_t> out((size_t)w * h, 0);
    if (sx >= 0 && sy >= 0 && sx < w && sy < h) {
        int si = (sy * w + sx) * kChannels;
        float sc[3] = {((uint8_t*)rgba)[si] / 255.f, ((uint8_t*)rgba)[si + 1] / 255.f,
                       ((uint8_t*)rgba)[si + 2] / 255.f};
        std::vector<int> stack;
        stack.reserve((size_t)w * h / 8);
        stack.push_back(sy * w + sx);
        visited[sy * w + sx] = 1;
        float tol2 = tolerance * tolerance * 3.f;
        while (!stack.empty()) {
            int idx = stack.back(); stack.pop_back();
            int x = idx % w, y = idx / w;
            int i = idx * kChannels;
            float dr = ((uint8_t*)rgba)[i] / 255.f - sc[0];
            float dg = ((uint8_t*)rgba)[i + 1] / 255.f - sc[1];
            float db = ((uint8_t*)rgba)[i + 2] / 255.f - sc[2];
            if (dr * dr + dg * dg + db * db > tol2) continue;
            out[idx] = 255;
            if (x > 0 && !visited[idx - 1]) { visited[idx - 1] = 1; stack.push_back(idx - 1); }
            if (x < w - 1 && !visited[idx + 1]) { visited[idx + 1] = 1; stack.push_back(idx + 1); }
            if (y > 0 && !visited[idx - w]) { visited[idx - w] = 1; stack.push_back(idx - w); }
            if (y < h - 1 && !visited[idx + w]) { visited[idx + w] = 1; stack.push_back(idx + w); }
        }
    }
    env->ReleaseByteArrayElements(jrgba, rgba, JNI_ABORT);
    jbyteArray result = env->NewByteArray((jsize)out.size());
    env->SetByteArrayRegion(result, 0, (jsize)out.size(), (jbyte*)out.data());
    return result;
}

} // extern "C"
