#!/usr/bin/env bash
# Export-engine JVM harness: compiles and RUNS the real export audio/DSP/muxer production code
# against a plain JVM, with the Android classes it touches supplied by a real android.jar.
#
# Why: this sandbox has no Android SDK/emulator, so `./gradlew` cannot run. Without a way to execute
# the export code, "the fix works" would be a claim. This harness executes the actual files:
#
#   * com.ahstudio.audio.master.effects.*   (the real Audio Effects DSP chain the export bakes with)
#   * com.example.engine.export.*           (the mixer plan, the streaming chain renderer, the muxer
#                                            coordinator, the progress model, the stall watchdog)
#   * com.example.engine.audio.PitchSafeStretch
#
# android.jar (public API stubs) satisfies the imports; every Android class the tested logic
# actually CALLS at runtime is replaced here by a small fake (FakeMediaMuxer) or a shim, so no
# behaviour is invented for the code under test - it is the production code, unmodified.
#
# Requirements: JDK 11+ (JAVA_HOME or `java`) and kotlinc 2.x (KOTLINC or `kotlinc` on PATH),
# plus an android.jar. Set ANDROID_JAR, or generate one once with:
#   ANDROID_JAR=/tmp/android-34.jar toolchain/verify/fetch_android_jar.sh
#
# Usage: toolchain/verify/run_export_engine_tests.sh [--keep]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
FAKES="$REPO_ROOT/toolchain/verify/export_engine"
OUT="${TMPDIR:-/tmp}/ahstudio-export-engine-tests"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"
ANDROID_JAR="${ANDROID_JAR:-/tmp/android-34.jar}"

command -v "$JAVA_BIN" >/dev/null || { echo "java not found (set JAVA_HOME or JAVA)"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found (set KOTLINC)"; exit 2; }
[ -f "$ANDROID_JAR" ] || { echo "android.jar not found at $ANDROID_JAR (set ANDROID_JAR)"; exit 2; }

rm -rf "$OUT"; mkdir -p "$OUT"

SOURCES=(
  # harness
  "$HARNESS/JUnitShim.kt"
  "$HARNESS/AndroidLogStub.kt"
  "$HARNESS/TestRunner.kt"
  "$MAIN/com/example/engine/export/MuxerCoordinator.kt"
  "$MAIN/com/example/engine/export/ExportVideoBitstream.kt"
  "$MAIN/com/example/engine/export/ExportPhaseSupport.kt"

  # domain model bits the export audio path references (pure data classes)
  "$MAIN/com/example/domain/model/AudioEffectsToolState.kt"
  "$MAIN/com/example/domain/model/CropSettings.kt"
  "$MAIN/com/example/domain/model/ProjectSettings.kt"
  "$MAIN/com/example/domain/model/ClipMotion.kt"

  # the real Audio Effects DSP the export bakes with
  "$MAIN/com/ahstudio/audio/master/effects/AudioEffectPreset.kt"
  "$MAIN/com/ahstudio/audio/master/effects/DspPrimitives.kt"
  "$MAIN/com/ahstudio/audio/master/effects/AudioEffectChain.kt"
  "$MAIN/com/example/engine/audio/PitchSafeStretch.kt"

  # the export engine pieces under test
  "$MAIN/com/example/engine/export/EffectChainStream.kt"
  "$MAIN/com/example/engine/export/AudioMixPlan.kt"
  "$MAIN/com/example/engine/export/ExportProgressModel.kt"
  "$MAIN/com/example/engine/export/ExportStallWatchdog.kt"
  "$MAIN/com/example/engine/export/ExportPipelineClock.kt"

  # fake android.media.MediaMuxer (verification classpath only - shadows the android.jar stub)
  "$FAKES/FakeMediaMuxerAndroid.kt"
  "$FAKES/FakeMediaFormatAndroid.kt"
  "$FAKES/FakeMediaCodecAndroid.kt"
  "$FAKES/AudioTrackDescriptor.kt"

  # tests
  "$TEST/com/example/engine/export/EffectChainStreamParityTest.kt"
  "$TEST/com/example/engine/export/MuxerCoordinatorHandshakeTest.kt"
  "$TEST/com/example/engine/export/ExportPipelineClockTest.kt"
  "$TEST/com/example/engine/export/ExportStallWatchdogTest.kt"
)

# Only `EffectChainStream` needs `AudioTrackDescriptor`; pull in just the pure descriptor/value
# types it reads (not the whole domain closure - the harness stays fast and hermetic).
EXTRA_SOURCES=(
  # AudioTrackDescriptor (the mixer's own value type) lives in AudioMixMath.kt, which also carries
  # the pure decode-window helpers; the harness supplies a trimmed stand-in for it in
  # export_engine/AudioTrackDescriptor.kt so this suite does not drag in the whole domain closure.

)

COMPILE_SOURCES=()
for f in "${SOURCES[@]}" "${EXTRA_SOURCES[@]}"; do
  [ -f "$f" ] && COMPILE_SOURCES+=("$f")
done

"$KOTLINC_BIN" -cp "$ANDROID_JAR" -nowarn -d "$OUT/classes" "${COMPILE_SOURCES[@]}" 2>&1 \
  | grep -vE "^(WARNING|warning):" || true

if [ ! -d "$OUT/classes" ]; then
  echo "compilation produced no classes"
  exit 1
fi

# kotlinc lives in a distribution: <home>/bin/kotlinc with the stdlib in <home>/lib.
KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_HOME="$(cd "$(dirname "$KOTLINC_REAL")/.." && pwd)"
STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found next to kotlinc ($STDLIB)"; exit 2; }

"$JAVA_BIN" -cp "$OUT/classes:$ANDROID_JAR:$STDLIB" com.example.toolchain.TestRunner \
  com.example.engine.export.EffectChainStreamParityTest \
  com.example.engine.export.MuxerCoordinatorHandshakeTest \
  com.example.engine.export.ExportPipelineClockTest \
  com.example.engine.export.ExportStallWatchdogTest
