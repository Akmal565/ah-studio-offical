#!/usr/bin/env bash
# Host-JVM tests: real HTTP transfer; manager tests use shape-only Android/native stubs.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"; JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"
command -v "$JAVA_BIN" >/dev/null || { echo "java not found"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found"; exit 2; }
KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_LIB="$(cd "$(dirname "$KOTLINC_REAL")/../lib" && pwd)"
COROUTINES="$KOTLIN_LIB/kotlinx-coroutines-core-jvm.jar"
[[ -f "$COROUTINES" ]] || { echo "Kotlin coroutines jar not found: $COROUTINES"; exit 2; }
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
"$KOTLINC_BIN" \
  "$ROOT/app/src/main/java/com/example/captions/model/WhisperModelDownload.kt" \
  "$ROOT/app/src/main/java/com/example/captions/model/WhisperSmallModelManager.kt" \
  "$ROOT/app/src/test/java/com/example/captions/model/WhisperModelDownloadTest.kt" \
  "$ROOT/toolchain/verify/caption_model/"*.kt \
  "$ROOT/toolchain/verify/kotlin_logic/JUnitShim.kt" \
  "$ROOT/toolchain/verify/kotlin_logic/TestRunner.kt" \
  -cp "$COROUTINES" -include-runtime -d "$OUT/tests.jar"
"$JAVA_BIN" --add-modules jdk.httpserver -cp "$OUT/tests.jar:$COROUTINES" \
  com.example.toolchain.TestRunner \
  com.ahstudio.captions.model.WhisperModelDownloadTest \
  com.ahstudio.captions.model.WhisperSmallManagerHostTest

# Compile the actual model-header validator separately from the manager's fake provider.
"$KOTLINC_BIN" \
  "$ROOT/app/src/main/java/com/example/captions/recognition/providers/WhisperNativeBridge.kt" \
  "$ROOT/app/src/test/java/com/example/captions/model/WhisperSmallModelValidationTest.kt" \
  "$ROOT/toolchain/verify/kotlin_logic/JUnitShim.kt" \
  "$ROOT/toolchain/verify/kotlin_logic/TestRunner.kt" \
  -include-runtime -d "$OUT/validation-tests.jar"
"$JAVA_BIN" -cp "$OUT/validation-tests.jar" com.example.toolchain.TestRunner \
  com.ahstudio.captions.model.WhisperSmallModelValidationTest
