#include <jni.h>
#include "whisper/whisper.h"

#ifdef __ANDROID__
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#define WHISPER_TAG "AHWhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, WHISPER_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, WHISPER_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, WHISPER_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) do { fprintf(stdout, "[AHWhisperJNI] " __VA_ARGS__); fprintf(stdout, "\n"); } while (0)
#define LOGW(...) do { fprintf(stderr, "[AHWhisperJNI WARN] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define LOGE(...) do { fprintf(stderr, "[AHWhisperJNI ERROR] " __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

namespace {

struct WhisperHandle {
    whisper_context * ctx = nullptr;
    std::mutex mutex;
    std::atomic<bool> abort_requested{false};
};

struct WordItem {
    std::string word;
    int64_t start_us = 0;
    int64_t end_us = 0;
    float confidence = 1.0f;
};

struct SegmentItem {
    std::string text;
    int64_t start_us = 0;
    int64_t end_us = 0;
    float confidence = 1.0f;
    std::vector<WordItem> words;
};

// Returns true when `bytes` ends on a complete UTF-8 codepoint boundary
// (never in the middle of a 2-, 3-, or 4-byte sequence).
bool hasCompleteUtf8Tail(const std::string & bytes) {
    if (bytes.empty()) return true;
    const int n = static_cast<int>(bytes.size());
    int cont = 0;
    for (int i = n - 1; i >= 0 && cont < 4; --i) {
        const auto b = static_cast<unsigned char>(bytes[i]);
        if ((b & 0x80u) == 0u) {
            return cont == 0;
        }
        if ((b & 0xC0u) == 0x80u) {
            ++cont;
            continue;
        }
        // Leading byte found; verify total sequence length == cont + 1.
        int expected_total = 0;
        if ((b & 0xE0u) == 0xC0u) expected_total = 2;
        else if ((b & 0xF0u) == 0xE0u) expected_total = 3;
        else if ((b & 0xF8u) == 0xF0u) expected_total = 4;
        else return false;
        return (cont + 1) == expected_total;
    }
    return false;
}

// Sanitizes arbitrary byte sequences into valid UTF-8 (drops orphan/incomplete BPE bytes
// rather than injecting ugly U+FFFD replacement diamonds into rendered captions)
// and escapes JSON special characters. Also escapes non-BMP codepoints as UTF-16 surrogate
// pairs so JNI NewStringUTF (Modified UTF-8) handles every character safely.
void appendJsonEscapedUtf8(std::string & out, const std::string & raw) {
    const auto * s = reinterpret_cast<const unsigned char *>(raw.data());
    const size_t len = raw.size();
    size_t i = 0;
    char hex_buf[16];
    while (i < len) {
        const unsigned char b0 = s[i];
        if (b0 < 0x80u) {
            switch (b0) {
                case '"':  out += "\\\""; break;
                case '\\': out += "\\\\"; break;
                case '\b': out += "\\b"; break;
                case '\f': out += "\\f"; break;
                case '\n': out += "\\n"; break;
                case '\r': out += "\\r"; break;
                case '\t': out += "\\t"; break;
                default:
                    if (b0 < 0x20u) {
                        std::snprintf(hex_buf, sizeof(hex_buf), "\\u%04x", static_cast<unsigned int>(b0));
                        out += hex_buf;
                    } else {
                        out.push_back(static_cast<char>(b0));
                    }
                    break;
            }
            ++i;
        } else if ((b0 & 0xE0u) == 0xC0u && i + 1 < len && (s[i + 1] & 0xC0u) == 0x80u) {
            const uint32_t cp = ((b0 & 0x1Fu) << 6) | (s[i + 1] & 0x3Fu);
            if (cp >= 0x80u) {
                out.append(reinterpret_cast<const char *>(s + i), 2);
            }
            i += 2;
        } else if ((b0 & 0xF0u) == 0xE0u && i + 2 < len &&
                   (s[i + 1] & 0xC0u) == 0x80u && (s[i + 2] & 0xC0u) == 0x80u) {
            const uint32_t cp = ((b0 & 0x0Fu) << 12) |
                                ((s[i + 1] & 0x3Fu) << 6) |
                                (s[i + 2] & 0x3Fu);
            if (cp >= 0x800u && !(cp >= 0xD800u && cp <= 0xDFFFu)) {
                out.append(reinterpret_cast<const char *>(s + i), 3);
            }
            i += 3;
        } else if ((b0 & 0xF8u) == 0xF0u && i + 3 < len &&
                   (s[i + 1] & 0xC0u) == 0x80u &&
                   (s[i + 2] & 0xC0u) == 0x80u &&
                   (s[i + 3] & 0xC0u) == 0x80u) {
            uint32_t cp = ((b0 & 0x07u) << 18) |
                          ((s[i + 1] & 0x3Fu) << 12) |
                          ((s[i + 2] & 0x3Fu) << 6) |
                          (s[i + 3] & 0x3Fu);
            if (cp >= 0x10000u && cp <= 0x10FFFFu) {
                cp -= 0x10000u;
                const uint32_t hi = 0xD800u + (cp >> 10);
                const uint32_t lo = 0xDC00u + (cp & 0x3FFu);
                std::snprintf(hex_buf, sizeof(hex_buf), "\\u%04x\\u%04x", hi, lo);
                out += hex_buf;
            }
            i += 4;
        } else {
            ++i;
        }
    }
}

std::string trimAsciiWhitespace(const std::string & str) {
    size_t start = 0;
    while (start < str.size() && (str[start] == ' ' || str[start] == '\t' || str[start] == '\n' || str[start] == '\r')) {
        ++start;
    }
    size_t end = str.size();
    while (end > start && (str[end - 1] == ' ' || str[end - 1] == '\t' || str[end - 1] == '\n' || str[end - 1] == '\r')) {
        --end;
    }
    return str.substr(start, end - start);
}

bool isCjkCodepointStart(const std::string & bytes) {
    if (bytes.size() < 3) return false;
    const auto b0 = static_cast<unsigned char>(bytes[0]);
    const auto b1 = static_cast<unsigned char>(bytes[1]);
    const auto b2 = static_cast<unsigned char>(bytes[2]);
    if ((b0 & 0xF0u) != 0xE0u || (b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u) return false;
    const uint32_t cp = ((b0 & 0x0Fu) << 12) | ((b1 & 0x3Fu) << 6) | (b2 & 0x3Fu);
    return (cp >= 0x3040u && cp <= 0x30FFu) || // Hiragana / Katakana
           (cp >= 0x3400u && cp <= 0x9FFFu) || // CJK Unified Ideographs
           (cp >= 0xAC00u && cp <= 0xD7AFu);   // Hangul Syllables
}

// Only discard exact non-speech markers, never arbitrary bracketed utterances.
bool isNonSpeechArtifact(const std::string & text) {
    return text.empty() || text == "[BLANK_AUDIO]" || text == "[Music]" ||
           text == "[music]" || text == "(music)" || text == "[Silence]" ||
           text == "\xE2\x99\xAA";
}

std::string normalizeLangCode(const std::string & raw) {
    if (raw.empty()) return "auto";
    std::string lower;
    lower.reserve(raw.size());
    for (char c : raw) {
        if (c == '-' || c == '_') break;
        lower.push_back(static_cast<char>(std::tolower(static_cast<unsigned char>(c))));
    }
    if (lower.empty() || lower == "auto" || lower == "und") return "auto";
    if (whisper_lang_id(lower.c_str()) >= 0) return lower;
    return "auto";
}

#ifdef __ANDROID__
size_t assetRead(void * ctx, void * output, size_t read_size) {
    return static_cast<size_t>(AAsset_read(static_cast<AAsset *>(ctx), output, read_size));
}

bool assetEof(void * ctx) {
    return AAsset_getRemainingLength64(static_cast<AAsset *>(ctx)) <= 0;
}

void assetClose(void * ctx) {
    if (ctx != nullptr) {
        AAsset_close(static_cast<AAsset *>(ctx));
    }
}
#endif

struct CallbackBridge {
    WhisperHandle * handle = nullptr;
    JNIEnv * env = nullptr;
    jobject callback_obj = nullptr;
    jmethodID on_progress_mid = nullptr;
    // Total decoded audio length in microseconds for the current whisper_full call.
    // Used by the per-segment progress callback to map segment timestamps -> 0..100.
    int64_t total_audio_us = 0;
    // Highest percentage forwarded so far. whisper.cpp's window-level progress callback only
    // fires at each 30s window boundary (0% and 100% for a 10s clip!), while the per-segment
    // callback fires after every decoded segment. Merging both through a monotonic max keeps
    // the UI progress bar alive on short clips without ever moving backwards.
    int last_percent = 0;
};

bool whisperAbortCallback(void * user_data) {
    auto * bridge = static_cast<CallbackBridge *>(user_data);
    if (bridge == nullptr || bridge->handle == nullptr) return false;
    return bridge->handle->abort_requested.load(std::memory_order_relaxed);
}

// Forwards `percent` (0..100) to the Java WhisperProgressCallback, but only when it moves the
// monotonic high-water mark forward. Never reports 100: the Kotlin pipeline emits its own
// terminal 1.0f progress after whisper_full returns, so an early 100% here would make the UI
// look finished while decoding is still running.
void reportMonotonicProgress(CallbackBridge * bridge, int percent) {
    if (bridge == nullptr || bridge->env == nullptr || bridge->callback_obj == nullptr || bridge->on_progress_mid == nullptr) {
        return;
    }
    if (bridge->handle != nullptr && bridge->handle->abort_requested.load(std::memory_order_relaxed)) {
        return;
    }
    const int clamped = std::clamp(percent, 0, 98);
    if (clamped <= bridge->last_percent) {
        return;
    }
    bridge->last_percent = clamped;
    bridge->env->CallVoidMethod(bridge->callback_obj, bridge->on_progress_mid, static_cast<jint>(clamped));
    if (bridge->env->ExceptionCheck()) {
        bridge->env->ExceptionClear();
    }
}

void whisperProgressCallback(struct whisper_context * /*ctx*/, struct whisper_state * /*state*/, int progress, void * user_data) {
    reportMonotonicProgress(static_cast<CallbackBridge *>(user_data), progress);
}

// Per-segment progress: fires after every decoded segment (multiple times per second of audio
// on real speech), fixing the "stuck at 0% for the whole clip" ghost progress that the
// 30s-window progress callback causes on short clips.
void whisperNewSegmentCallback(struct whisper_context * ctx, struct whisper_state * /*state*/, int /*n_new*/, void * user_data) {
    auto * bridge = static_cast<CallbackBridge *>(user_data);
    if (bridge == nullptr || bridge->total_audio_us <= 0 || ctx == nullptr) {
        return;
    }
    const int n_segments = whisper_full_n_segments(ctx);
    if (n_segments <= 0) {
        return;
    }
    // whisper timestamps are centiseconds (10 ms); segment t1 == end of the newest decoded audio.
    const int64_t latest_end_us = static_cast<int64_t>(whisper_full_get_segment_t1(ctx, n_segments - 1)) * int64_t(10000);
    if (latest_end_us <= 0) {
        return;
    }
    const int percent = static_cast<int>((latest_end_us * int64_t(100) + bridge->total_audio_us / 2) / bridge->total_audio_us);
    reportMonotonicProgress(bridge, percent);
}

std::string serializeResultJson(const std::string & detected_lang, const std::vector<SegmentItem> & segments) {
    std::string out;
    out.reserve(256 + segments.size() * 192);
    out += "{\"language\":\"";
    appendJsonEscapedUtf8(out, detected_lang);
    out += "\",\"segments\":[";
    for (size_t i = 0; i < segments.size(); ++i) {
        if (i > 0) out.push_back(',');
        const auto & seg = segments[i];
        out += "{\"text\":\"";
        appendJsonEscapedUtf8(out, seg.text);
        out += "\",\"startUs\":";
        out += std::to_string(seg.start_us);
        out += ",\"endUs\":";
        out += std::to_string(seg.end_us);
        out += ",\"confidence\":";
        char conf_buf[32];
        std::snprintf(conf_buf, sizeof(conf_buf), "%.4f", seg.confidence);
        out += conf_buf;
        out += ",\"words\":[";
        for (size_t w = 0; w < seg.words.size(); ++w) {
            if (w > 0) out.push_back(',');
            const auto & word = seg.words[w];
            out += "{\"word\":\"";
            appendJsonEscapedUtf8(out, word.word);
            out += "\",\"startUs\":";
            out += std::to_string(word.start_us);
            out += ",\"endUs\":";
            out += std::to_string(word.end_us);
            out += ",\"confidence\":";
            std::snprintf(conf_buf, sizeof(conf_buf), "%.4f", word.confidence);
            out += conf_buf;
            out.push_back('}');
        }
        out += "]}";
    }
    out += "]}";
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeInitFromAsset(
        JNIEnv * env,
        jclass /*clazz*/,
        jobject asset_manager_java,
        jstring asset_path_java) {
#ifdef __ANDROID__
    if (asset_manager_java == nullptr || asset_path_java == nullptr) {
        LOGE("nativeInitFromAsset received null argument");
        return 0L;
    }
    AAssetManager * mgr = AAssetManager_fromJava(env, asset_manager_java);
    if (mgr == nullptr) {
        LOGE("AAssetManager_fromJava returned null");
        return 0L;
    }
    const char * path_chars = env->GetStringUTFChars(asset_path_java, nullptr);
    if (path_chars == nullptr) return 0L;
    std::string asset_path(path_chars);
    env->ReleaseStringUTFChars(asset_path_java, path_chars);

    AAsset * asset = AAssetManager_open(mgr, asset_path.c_str(), AASSET_MODE_STREAMING);
    if (asset == nullptr) {
        LOGW("Whisper model asset not found: %s", asset_path.c_str());
        return 0L;
    }

    whisper_model_loader loader{};
    loader.context = asset;
    loader.read = &assetRead;
    loader.eof = &assetEof;
    loader.close = &assetClose;

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;
    cparams.dtw_token_timestamps = false;

    whisper_context * ctx = whisper_init_with_params(&loader, cparams);
    if (ctx == nullptr) {
        LOGE("whisper_init_with_params failed for asset %s", asset_path.c_str());
        return 0L;
    }

    auto * handle = new WhisperHandle();
    handle->ctx = ctx;
    LOGI("Loaded Whisper context from asset '%s' (multilingual=%d)", asset_path.c_str(), whisper_is_multilingual(ctx));
    return reinterpret_cast<jlong>(handle);
#else
    (void) env;
    (void) asset_manager_java;
    (void) asset_path_java;
    return 0L;
#endif
}

JNIEXPORT jlong JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeInitFromFile(
        JNIEnv * env,
        jclass /*clazz*/,
        jstring model_path_java) {
    if (model_path_java == nullptr) return 0L;
    const char * path_chars = env->GetStringUTFChars(model_path_java, nullptr);
    if (path_chars == nullptr) return 0L;
    std::string model_path(path_chars);
    env->ReleaseStringUTFChars(model_path_java, path_chars);

    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;
    cparams.dtw_token_timestamps = false;

    whisper_context * ctx = whisper_init_from_file_with_params(model_path.c_str(), cparams);
    if (ctx == nullptr) {
        LOGE("whisper_init_from_file_with_params failed for '%s'", model_path.c_str());
        return 0L;
    }

    auto * handle = new WhisperHandle();
    handle->ctx = ctx;
    LOGI("Loaded Whisper context from file '%s' (multilingual=%d)", model_path.c_str(), whisper_is_multilingual(ctx));
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeCancel(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle_ptr) {
    if (handle_ptr == 0L) return;
    auto * handle = reinterpret_cast<WhisperHandle *>(handle_ptr);
    handle->abort_requested.store(true, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeFree(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle_ptr) {
    if (handle_ptr == 0L) return;
    auto * handle = reinterpret_cast<WhisperHandle *>(handle_ptr);
    handle->abort_requested.store(true, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(handle->mutex);
        if (handle->ctx != nullptr) {
            whisper_free(handle->ctx);
            handle->ctx = nullptr;
        }
    }
    delete handle;
}

JNIEXPORT jboolean JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeIsMultilingual(
        JNIEnv * /*env*/,
        jclass /*clazz*/,
        jlong handle_ptr) {
    if (handle_ptr == 0L) return JNI_FALSE;
    auto * handle = reinterpret_cast<WhisperHandle *>(handle_ptr);
    std::lock_guard<std::mutex> lock(handle->mutex);
    if (handle->ctx == nullptr) return JNI_FALSE;
    return whisper_is_multilingual(handle->ctx) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeSystemInfo(
        JNIEnv * env,
        jclass /*clazz*/) {
    const char * info = whisper_print_system_info();
    return env->NewStringUTF(info != nullptr ? info : "");
}

JNIEXPORT jstring JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeDetectLanguage(
        JNIEnv * env,
        jclass /*clazz*/,
        jlong handle_ptr,
        jfloatArray samples_java,
        jint num_threads) {
    if (handle_ptr == 0L || samples_java == nullptr) {
        return env->NewStringUTF("en");
    }
    auto * handle = reinterpret_cast<WhisperHandle *>(handle_ptr);
    std::lock_guard<std::mutex> lock(handle->mutex);
    if (handle->ctx == nullptr || !whisper_is_multilingual(handle->ctx)) {
        return env->NewStringUTF("en");
    }

    const jsize total_len = env->GetArrayLength(samples_java);
    if (total_len <= 0) {
        return env->NewStringUTF("en");
    }
    // Probe up to the first 6 seconds (96,000 samples @ 16 kHz) for fast language ID.
    const jsize probe_len = std::min<jsize>(total_len, WHISPER_SAMPLE_RATE * 6);
    std::vector<float> pcm(static_cast<size_t>(probe_len));
    env->GetFloatArrayRegion(samples_java, 0, probe_len, pcm.data());
    if (pcm.size() < 17600) {
        pcm.resize(17600, 0.0f);
    }

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = std::clamp(static_cast<int>(num_threads), 1, 8);
    params.detect_language = true;
    params.language = "auto";
    params.audio_ctx = 0; // Reset state->exp_n_audio_ctx cleanly before encoder run
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.print_special = false;

    // Ensure state->exp_n_audio_ctx is reset before whisper_lang_auto_detect_with_state runs.
    if (whisper_pcm_to_mel(handle->ctx, pcm.data(), static_cast<int>(pcm.size()), params.n_threads) != 0) {
        return env->NewStringUTF("en");
    }
    std::vector<float> probs(static_cast<size_t>(whisper_lang_max_id() + 1), 0.0f);
    const int lang_id = whisper_lang_auto_detect(handle->ctx, 0, params.n_threads, probs.data());
    const char * lang_str = (lang_id >= 0) ? whisper_lang_str(lang_id) : "en";
    return env->NewStringUTF(lang_str != nullptr ? lang_str : "en");
}

JNIEXPORT jstring JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeTranscribeEx(
        JNIEnv * env,
        jclass /*clazz*/,
        jlong handle_ptr,
        jfloatArray samples_java,
        jint num_threads,
        jstring language_java,
        jboolean translate,
        jboolean word_timestamps,
        jint max_segment_chars,
        jint beam_size,
        jint max_tokens_limit,
        jobject progress_callback) {
    if (handle_ptr == 0L || samples_java == nullptr) {
        jclass error_class = env->FindClass("java/lang/IllegalStateException");
        if (error_class != nullptr) {
            env->ThrowNew(error_class, "Whisper inference unavailable, failed, or cancelled; no transcript produced");
            env->DeleteLocalRef(error_class);
        }
        return nullptr;
    }

    auto * handle = reinterpret_cast<WhisperHandle *>(handle_ptr);
    std::lock_guard<std::mutex> lock(handle->mutex);
    if (handle->ctx == nullptr) {
        jclass error_class = env->FindClass("java/lang/IllegalStateException");
        if (error_class != nullptr) {
            env->ThrowNew(error_class, "Whisper inference unavailable, failed, or cancelled; no transcript produced");
            env->DeleteLocalRef(error_class);
        }
        return nullptr;
    }
    handle->abort_requested.store(false, std::memory_order_relaxed);

    const jsize n_samples = env->GetArrayLength(samples_java);
    if (n_samples <= 0) {
        jclass error_class = env->FindClass("java/lang/IllegalStateException");
        if (error_class != nullptr) {
            env->ThrowNew(error_class, "Whisper inference unavailable, failed, or cancelled; no transcript produced");
            env->DeleteLocalRef(error_class);
        }
        return nullptr;
    }

    std::vector<float> pcm(static_cast<size_t>(n_samples));
    env->GetFloatArrayRegion(samples_java, 0, n_samples, pcm.data());
    if (pcm.size() < 17600) {
        pcm.resize(17600, 0.0f);
    }

    std::string raw_lang = "auto";
    if (language_java != nullptr) {
        const char * lang_chars = env->GetStringUTFChars(language_java, nullptr);
        if (lang_chars != nullptr) {
            raw_lang.assign(lang_chars);
            env->ReleaseStringUTFChars(language_java, lang_chars);
        }
    }

    whisper_context * ctx = handle->ctx;
    std::string lang_code = whisper_is_multilingual(ctx) ? normalizeLangCode(raw_lang) : std::string("en");
    const bool translate_flag = (translate == JNI_TRUE) && whisper_is_multilingual(ctx);

    // Explicit user language is authoritative. Code-switching does not authorize a
    // language override: multilingual decoding can emit Latin words with language=ur.
    // whisper_full handles detection only when the caller explicitly requests auto.

    // Beam search baseline (default 5); accuracy must be measured on real recordings.
    // beam_size <= 1 reproduces the legacy greedy path (benchmark mode).
    const bool use_beam = (beam_size > 1);
    const whisper_sampling_strategy strategy =
            use_beam ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY;
    whisper_full_params params = whisper_full_default_params(strategy);
    params.strategy = strategy;
    if (use_beam) {
        // whisper.cpp 1.6.2 beam_search exposes beam_size only (patience is not implemented).
        params.beam_search.beam_size = std::clamp(static_cast<int>(beam_size), 2, 8);
    } else {
        params.greedy.best_of = 1;
    }
    params.n_threads = std::clamp(static_cast<int>(num_threads), 1, 8);
    params.language = lang_code.c_str();
    params.detect_language = false; // auto is handled by whisper_full when language == "auto"
    params.translate = translate_flag;
    params.no_context = true;
    params.single_segment = false;
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.print_special = false;
    params.suppress_blank = true;
    params.suppress_non_speech_tokens = true;
    // Keep the upstream fallback ladder and no-speech threshold as the baseline.
    params.temperature = 0.0f;
    params.temperature_inc = 0.2f;
    params.no_speech_thold = 0.6f;
    params.entropy_thold = 2.4f;
    // 96 (legacy) silently TRUNCATED dense speech slices: a 20s island needs far more than 96
    // tokens, so whisper stopped decoding mid-sentence and whole word groups went missing.
    // 0 = whisper.cpp "no limit"; hallucination is still bounded by the entropy/logprob
    // thresholds, the temperature fallback and the non-speech artifact filters below.
    params.max_tokens = std::max(0, static_cast<int>(max_tokens_limit));

    // Do not modify token logits to force a script: this biases lexical content.

    params.token_timestamps = (word_timestamps == JNI_TRUE);
    (void) max_segment_chars; // Line/character wrapping is performed Unicode-safely in CaptionSegmentationEngine
    params.max_len = 0;
    params.split_on_word = false;

    // Use the model's trained encoder context; shortened contexts need accuracy evidence.
    params.audio_ctx = 0;

    CallbackBridge bridge{};
    bridge.handle = handle;
    bridge.env = env;
    if (progress_callback != nullptr) {
        jclass cb_cls = env->GetObjectClass(progress_callback);
        if (cb_cls != nullptr) {
            jmethodID mid = env->GetMethodID(cb_cls, "onProgress", "(I)V");
            if (mid != nullptr) {
                bridge.callback_obj = progress_callback;
                bridge.on_progress_mid = mid;
                bridge.total_audio_us = (static_cast<int64_t>(n_samples) * int64_t(1000000)) / WHISPER_SAMPLE_RATE;
                params.progress_callback = &whisperProgressCallback;
                params.progress_callback_user_data = &bridge;
                // Real-time per-segment progress (the 30s-window callback alone leaves short
                // clips showing 0% for their entire transcription).
                params.new_segment_callback = &whisperNewSegmentCallback;
                params.new_segment_callback_user_data = &bridge;
            }
            env->DeleteLocalRef(cb_cls);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    }
    params.abort_callback = &whisperAbortCallback;
    params.abort_callback_user_data = &bridge;

    const int status = whisper_full(ctx, params, pcm.data(), static_cast<int>(pcm.size()));
    if (status != 0 || handle->abort_requested.load(std::memory_order_relaxed)) {
        if (status != 0 && !handle->abort_requested.load(std::memory_order_relaxed)) {
            LOGW("whisper_full returned non-zero status %d", status);
        }
        jclass error_class = env->FindClass("java/lang/IllegalStateException");
        if (error_class != nullptr) {
            env->ThrowNew(error_class, "Whisper inference unavailable, failed, or cancelled; no transcript produced");
            env->DeleteLocalRef(error_class);
        }
        return nullptr;
    }

    const int final_lang_id = whisper_full_lang_id(ctx);
    const char * final_lang_chars = (final_lang_id >= 0) ? whisper_lang_str(final_lang_id) : lang_code.c_str();
    const std::string resolved_lang = params.translate
            ? std::string("en")
            : std::string(final_lang_chars != nullptr ? final_lang_chars : lang_code.c_str());

    const int64_t audio_duration_us = (static_cast<int64_t>(n_samples) * 1000000LL) / WHISPER_SAMPLE_RATE;
    const int n_segments = whisper_full_n_segments(ctx);
    const whisper_token token_eot = whisper_token_eot(ctx);

    std::vector<SegmentItem> segments;
    segments.reserve(static_cast<size_t>(std::max(0, n_segments)));

    for (int s = 0; s < n_segments; ++s) {
        const char * seg_text_raw = whisper_full_get_segment_text(ctx, s);
        if (seg_text_raw == nullptr) continue;
        std::string seg_text = trimAsciiWhitespace(std::string(seg_text_raw));
        if (isNonSpeechArtifact(seg_text)) continue;

        // Whisper timestamps are in 10 ms centiseconds -> multiply by 10,000 for microseconds.
        int64_t seg_t0_us = std::max<int64_t>(int64_t(0), static_cast<int64_t>(whisper_full_get_segment_t0(ctx, s)) * int64_t(10000));
        int64_t seg_t1_us = std::min<int64_t>(audio_duration_us, static_cast<int64_t>(whisper_full_get_segment_t1(ctx, s)) * int64_t(10000));
        if (seg_t1_us <= seg_t0_us) continue;

        SegmentItem item;
        item.text = seg_text;
        item.start_us = seg_t0_us;
        item.end_us = seg_t1_us;

        // Assemble subword BPE tokens into complete UTF-8 words with accurate word timestamps.
        const int n_tokens = whisper_full_n_tokens(ctx, s);
        std::string cur_bytes;
        int64_t cur_t0 = -1;
        int64_t cur_t1 = -1;
        float prob_sum = 0.0f;
        int prob_count = 0;
        bool valid_word_times = (word_timestamps == JNI_TRUE);
        float seg_prob_sum = 0.0f;
        int seg_prob_count = 0;

        auto flushCurrentWord = [&]() {
            std::string clean = trimAsciiWhitespace(cur_bytes);
            if (!clean.empty() && !isNonSpeechArtifact(clean)) {
                WordItem w;
                w.word = std::move(clean);
                w.start_us = std::clamp<int64_t>(cur_t0, seg_t0_us, seg_t1_us);
                w.end_us = std::clamp<int64_t>(cur_t1, w.start_us, seg_t1_us);
                w.confidence = (prob_count > 0) ? std::clamp(prob_sum / static_cast<float>(prob_count), 0.0f, 1.0f) : 0.85f;
                item.words.push_back(std::move(w));
            }
            cur_bytes.clear();
            cur_t0 = -1;
            cur_t1 = -1;
            prob_sum = 0.0f;
            prob_count = 0;
        };

        for (int t = 0; t < n_tokens; ++t) {
            const whisper_token_data td = whisper_full_get_token_data(ctx, s, t);
            if (td.id >= token_eot) continue; // Skip [_BEG_], [_TT_*], [_EOT_], [_SOT_*], etc.
            const char * tok_cstr = whisper_full_get_token_text(ctx, s, t);
            if (tok_cstr == nullptr || tok_cstr[0] == '\0') continue;

            std::string tok_bytes(tok_cstr);
            seg_prob_sum += td.p;
            ++seg_prob_count;

            const bool starts_with_space = (tok_bytes[0] == ' ' || tok_bytes[0] == '\t' || tok_bytes[0] == '\n');
            const bool prev_utf8_complete = hasCompleteUtf8Tail(cur_bytes);
            const bool cjk_boundary = prev_utf8_complete && !cur_bytes.empty() && isCjkCodepointStart(tok_bytes);

            if (!cur_bytes.empty() && prev_utf8_complete && (starts_with_space || cjk_boundary)) {
                flushCurrentWord();
            }

            if (td.t0 < 0 || td.t1 <= td.t0) valid_word_times = false;
            const int64_t tok_t0 = (td.t0 >= 0) ? (static_cast<int64_t>(td.t0) * int64_t(10000)) : seg_t0_us;
            const int64_t tok_t1 = (td.t1 >= td.t0 && td.t1 >= 0) ? (static_cast<int64_t>(td.t1) * int64_t(10000)) : tok_t0;

            if (cur_t0 < 0) cur_t0 = tok_t0;
            cur_t1 = std::max<int64_t>(cur_t1, tok_t1);
            cur_bytes += tok_bytes;
            prob_sum += td.p;
            ++prob_count;
        }
        if (!cur_bytes.empty()) {
            flushCurrentWord();
        }

        // Invalid, overlapping, or unavailable token alignments are not word evidence.
        for (size_t w = 0; w < item.words.size(); ++w) {
            if (item.words[w].end_us <= item.words[w].start_us ||
                (w > 0 && item.words[w].start_us < item.words[w - 1].end_us)) {
                valid_word_times = false;
            }
        }
        if (!valid_word_times) item.words.clear();

        // Repetition may be genuine speech. Never delete it based on text alone.

        item.confidence = (seg_prob_count > 0)
                ? std::clamp(seg_prob_sum / static_cast<float>(seg_prob_count), 0.0f, 1.0f)
                : 0.85f;
        segments.push_back(std::move(item));
    }

    const std::string json = serializeResultJson(resolved_lang, segments);
    return env->NewStringUTF(json.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeTranscribe(
        JNIEnv * env,
        jclass clazz,
        jlong handle_ptr,
        jfloatArray samples_java,
        jint num_threads,
        jstring language_java,
        jboolean translate,
        jboolean word_timestamps,
        jint max_segment_chars,
        jobject progress_callback) {
    // Production decode defaults: 5-way beam search, no token-count truncation. The entropy /
    // logprob / no-speech guards and the temperature fallback ladder stay fully active.
    return Java_com_ahstudio_captions_recognition_providers_WhisperNativeBridge_nativeTranscribeEx(
            env, clazz, handle_ptr, samples_java, num_threads, language_java, translate,
            word_timestamps, max_segment_chars, /*beam_size=*/5, /*max_tokens_limit=*/0,
            progress_callback);
}

} // extern "C"
