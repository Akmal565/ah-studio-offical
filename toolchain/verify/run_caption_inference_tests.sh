#!/usr/bin/env bash
# Host-only: production chunker and provider control flow with a fake native bridge.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
KOTLINC_BIN="${KOTLINC:-kotlinc}"
KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_LIB="$(cd "$(dirname "$KOTLINC_REAL")/../lib" && pwd)"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
BASE=app/src/main/java/com/example/captions
TEST=toolchain/verify/caption_inference
"$KOTLINC_BIN" "$TEST/TimelineUsStub.kt" "$BASE/audio/Audio.kt" "$BASE/recognition/providers/VadSpeechChunker.kt" "$TEST/ChunkingHostTest.kt" -include-runtime -d "$OUT/chunk.jar"
java -jar "$OUT/chunk.jar"
"$KOTLINC_BIN" "$TEST/SerializationStub.kt" "$TEST/JsonStub.kt" "$TEST/TimelineUsStub.kt" "$TEST/FakeNative.kt" "$TEST/ProviderHostTest.kt" \
  "$BASE/audio/Audio.kt" "$BASE/core/Errors.kt" "$BASE/core/language/LanguageTag.kt" \
  "$BASE/recognition/CaptionLanguages.kt" "$BASE/recognition/SpeechRecognition.kt" \
  "$BASE/recognition/providers/VadSpeechChunker.kt" "$BASE/recognition/providers/OfflineWhisperSpeechEngine.kt" \
  -classpath "$KOTLIN_LIB/kotlinx-coroutines-core-jvm.jar" -include-runtime -d "$OUT/provider.jar"
java -cp "$OUT/provider.jar:$KOTLIN_LIB/kotlinx-coroutines-core-jvm.jar" ProviderHostTestKt
