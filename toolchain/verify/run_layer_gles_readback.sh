#!/usr/bin/env bash
# Linux, C++17, Kotlin CLI and a real EGL/GLES3 implementation with the OES external-image extension.
# GLES_INCLUDE_DIR / GLES_LIB_DIR may point to non-system Khronos headers / GL libraries.
# For headless ANGLE set LAYER_TEST_SWIFTSHADER=1 and VK_ICD_FILENAMES to its SwiftShader ICD JSON.
set -eu -o pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
CPP="$ROOT/app/src/main/cpp"
mkdir -p "$OUT/include/android"
# Replace ONLY logcat, which is unavailable on a host. Native renderer, GLES functions and
# both shaders are production code. No rasterization, blend, sort or readback is mocked.
cat > "$OUT/include/android/log.h" <<'HEADER'
#pragma once
#include <cstdarg>
#include <cstdio>
#define ANDROID_LOG_ERROR 6
inline int __android_log_print(int, const char *tag, const char *format, ...) {
    std::fprintf(stderr, "%s: ", tag);
    va_list args;
    va_start(args, format);
    int n = std::vfprintf(stderr, format, args);
    va_end(args);
    std::fputc('\n', stderr);
    return n;
}
HEADER
cat > "$OUT/ShaderDump.kt" <<'KOTLIN'
import com.example.engine.composition.gpu.GpuShaders
import java.io.File
fun main(args: Array<String>) {
  File(args[0], "vertex").writeText(GpuShaders.VERTEX_SHADER)
  File(args[0], "fragment").writeText(GpuShaders.buildFragmentShader(false))
}
KOTLIN
"${KOTLINC:-kotlinc}" "$ROOT/app/src/main/java/com/example/engine/composition/gpu/GpuShaders.kt" \
  "$OUT/ShaderDump.kt" -include-runtime -d "$OUT/shader-dump.jar"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar "$OUT/shader-dump.jar" "$OUT"
flags=()
[[ -z "${GLES_INCLUDE_DIR:-}" ]] || flags+=(-I"$GLES_INCLUDE_DIR")
[[ -z "${GLES_LIB_DIR:-}" ]] || flags+=(-L"$GLES_LIB_DIR")
"${CXX:-c++}" -std=c++17 -O2 -I"$OUT/include" -I"$CPP" "${flags[@]}" \
  "$ROOT/toolchain/verify/native/layer_pixels.cpp" "$CPP/render/NextGenGpuCompositionEngine.cpp" \
  -lEGL -lGLESv2 -o "$OUT/probe"
LD_LIBRARY_PATH="${GLES_LIB_DIR:+$GLES_LIB_DIR:}${LD_LIBRARY_PATH:-}" "$OUT/probe" "$OUT/vertex" "$OUT/fragment"
