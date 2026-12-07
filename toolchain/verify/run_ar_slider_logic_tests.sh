#!/usr/bin/env bash
# Compiles and RUNS the AR Face Filters slider + codec + placement-geometry suites on a plain JVM.
#
# What this proves (no device, no Gradle, no Android SDK):
#   ArAdjustmentMathTest         -> the ONE slider control law (quantize / fraction / readout / reset)
#   ArSliderMetricsContractTest  -> 4-5dp track, 12-16dp thumb, >=40dp touch bands, non-overlapping
#                                   rows and usable track widths across 320..840dp Android screens
#   ArFilterResetPipelineTest    -> clip AR codec + registry reset chain, incl. backward-compatible
#                                   4-field strings and 6-field offsetX / rotationDeg round-trips
#   ArFaceGeometryTest           -> preview == export placement maths for scale, offset X/Y,
#                                   face roll + user rotation, flips and container rotation
#
# The PRODUCTION files are the shipping ones (pure Kotlin only; android.graphics types referenced
# by the shared keyframe/motion chain are shape-only stubs from kotlin_logic/, never asserted on).
# Single kotlinc invocation so `internal` arFaceGeometry stays in the same module as its test.
#
# Requirements: a JDK 17+ and kotlinc 2.x on PATH (or $KOTLINC / $JAVA_HOME pointing at them).
# Usage: toolchain/verify/run_ar_slider_logic_tests.sh [--keep]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
OUT="${TMPDIR:-/tmp}/ahstudio-ar-slider-tests"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"

command -v "$JAVA_BIN" >/dev/null || { echo "java not found (set JAVA_HOME or JAVA)"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found (set KOTLINC)"; exit 2; }

KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1
trap '[ "$KEEP" = 1 ] || rm -rf "$OUT"' EXIT
rm -rf "$OUT"; mkdir -p "$OUT"

SOURCES=(
  # AR slider control law + clip overlay params/codec/registry
  "$MAIN/com/ahstudio/face/overlay/ArAdjustmentSpec.kt"
  "$MAIN/com/ahstudio/face/overlay/ArOverlayRegistry.kt"
  # Face models + placement chain (pure Kotlin)
  "$MAIN/com/ahstudio/face/core/FaceModels.kt"
  "$MAIN/com/ahstudio/face/deformation/WarpOps.kt"
  "$MAIN/com/ahstudio/face/deformation/FaceWarpRegistry.kt"
  "$MAIN/com/example/engine/composition/gpu/FaceStageSupport.kt"
  "$MAIN/com/example/domain/model/CropSettings.kt"
  "$MAIN/com/example/domain/model/ProjectSettings.kt"
  "$MAIN/com/example/domain/model/PreviewFit.kt"
  "$MAIN/com/example/domain/model/ClipMotion.kt"
  "$MAIN/com/example/domain/model/AudioEffectsToolState.kt"
  "$MAIN/com/example/domain/model/TimelineModels.kt"
  "$MAIN/com/ahstudio/animation/math/AnimMath.kt"
  "$MAIN/com/ahstudio/animation/curves/Bezier.kt"
  "$MAIN/com/ahstudio/animation/speed/SpeedRamp.kt"
  "$MAIN/com/ahstudio/animation/speed/SpeedPresets.kt"
  "$MAIN/com/ahstudio/animation/easing/Easing.kt"
  "$MAIN/com/ahstudio/animation/keyframes/Keyframe.kt"
  "$MAIN/com/ahstudio/animation/keyframes/KeyframeTrackData.kt"
  "$MAIN/com/ahstudio/animation/keyframes/KeyframeEvaluator.kt"
  "$MAIN/com/ahstudio/animation/expression/ExpressionLanguage.kt"
  "$MAIN/com/ahstudio/animation/procedural/Procedural.kt"
  "$MAIN/com/ahstudio/animation/rig/Rig.kt"
  "$MAIN/com/example/engine/KeyframeInterpolator.kt"
  "$MAIN/com/example/engine/motion/ClipMotionEngine.kt"
  "$MAIN/com/example/engine/ai/MotionTrackingModels.kt"
  "$MAIN/com/example/engine/ai/MotionTrackingEvaluator.kt"
  "$MAIN/com/example/engine/ai/MotionTrackCodec.kt"
  "$MAIN/com/example/engine/ai/OverlayTrackBinding.kt"
  # tests
  "$TEST/com/ahstudio/face/overlay/ArAdjustmentMathTest.kt"
  "$TEST/com/ahstudio/face/overlay/ArSliderMetricsContractTest.kt"
  "$TEST/com/ahstudio/face/overlay/ArFilterResetPipelineTest.kt"
  "$TEST/com/example/engine/composition/gpu/ArFaceGeometryTest.kt"
  # harness (shape-only android stubs + JUnit runner)
  "$HARNESS/MasterAudioSettingsStub.kt"
  "$HARNESS/AndroidGraphicsStubs.kt"
  "$HARNESS/AndroidNetStubs.kt"
  "$HARNESS/KotlinxSerializationStubs.kt"
  "$HARNESS/KotlinxSerializationDescriptorsStubs.kt"
  "$HARNESS/KotlinxSerializationEncodingStubs.kt"
  "$HARNESS/JUnitShim.kt"
  "$HARNESS/TestRunner.kt"
)

KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_HOME="$(cd "$(dirname "$KOTLINC_REAL")/.." && pwd)"
STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found next to kotlinc ($STDLIB)"; exit 2; }
COROUTINES_JAR="$KOTLIN_HOME/lib/kotlinx-coroutines-core-jvm.jar"
EXTRA_CP=()
RUN_CP="$OUT/classes.jar:$STDLIB"
if [ -f "$COROUTINES_JAR" ]; then
  EXTRA_CP=(-cp "$COROUTINES_JAR")
  RUN_CP="$RUN_CP:$COROUTINES_JAR"
fi

echo "== compiling ${#SOURCES[@]} files with $KOTLINC_BIN"
"$KOTLINC_BIN" -nowarn -jvm-target 17 "${EXTRA_CP[@]}" -d "$OUT/classes.jar" "${SOURCES[@]}"

echo "== running AR slider logic tests"
"$JAVA_BIN" -Xmx384m -Dfile.encoding=UTF-8 -Dah.tests.forbidSkips=true -cp "$RUN_CP" \
  com.example.toolchain.TestRunner \
  com.ahstudio.face.overlay.ArAdjustmentMathTest \
  com.ahstudio.face.overlay.ArSliderMetricsContractTest \
  com.ahstudio.face.overlay.ArFilterResetPipelineTest \
  com.example.engine.composition.gpu.ArFaceGeometryTest
