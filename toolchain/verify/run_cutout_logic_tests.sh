#!/usr/bin/env bash
# Compiles and RUNS the background-removal / cutout logic tests on a plain JVM.
#
# Scope: the cutout engine's pure-Kotlin surface - the parameter codec, the stored-matte codec and
# placement maths, the project canvas layer, the colour-key detector - plus its JVM tests. The GL
# compositor itself is covered by the device suite; what this harness proves is that every part of
# the feature that is not a GL call is EXECUTED, not just read.
#
# Requirements: a JDK 17+ and kotlinc 2.x on PATH (or $KOTLINC / $JAVA_HOME pointing at them).
#
# Usage: toolchain/verify/run_cutout_logic_tests.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
OUT="${TMPDIR:-/tmp}/ahstudio-cutout-logic-tests"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"

command -v "$JAVA_BIN" >/dev/null || { echo "java not found (set JAVA_HOME or JAVA)"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found (set KOTLINC)"; exit 2; }

rm -rf "$OUT"; mkdir -p "$OUT"

SOURCES=(
  "$MAIN/com/example/domain/model/TimelineModels.kt"
  "$MAIN/com/example/domain/model/CropSettings.kt"
  "$MAIN/com/example/domain/model/ProjectSettings.kt"
  "$MAIN/com/example/domain/model/ClipMotion.kt"
  "$MAIN/com/example/domain/model/AudioEffectsToolState.kt"
  "$MAIN/com/ahstudio/animation/math/AnimMath.kt"
  "$MAIN/com/ahstudio/animation/curves/Bezier.kt"
  "$MAIN/com/ahstudio/animation/speed/SpeedRamp.kt"
  "$MAIN/com/ahstudio/animation/speed/SpeedPresets.kt"
  "$MAIN/com/ahstudio/color/lut/LutAtlasLayout.kt"
  "$MAIN/com/example/engine/composition/ChromaKeyMath.kt"
  "$MAIN/com/example/engine/composition/ChromaKeyResolver.kt"
  "$MAIN/com/example/engine/composition/CompositionLookResolver.kt"
  "$MAIN/com/example/engine/effects/media3/PreviewGraphDecision.kt"
  "$MAIN/com/example/engine/ai/cutout/MaskDecoding.kt"
  "$MAIN/com/example/engine/ai/cutout/MaskAnalysisCadence.kt"
  "$MAIN/com/example/engine/export/ExportSurfaceSize.kt"
  "$MAIN/com/example/engine/export/ExportBlackFrameGuard.kt"
  "$MAIN/com/example/engine/export/DecoderBudget.kt"
  "$MAIN/com/example/engine/export/CodecAllocationPolicy.kt"
  "$MAIN/com/example/engine/export/TrackingHealth.kt"
  "$MAIN/com/example/engine/export/TrackingPrewarmPlan.kt"
  "$MAIN/com/example/engine/export/ExportOrientationPolicy.kt"
  "$MAIN/com/example/engine/export/ExportProgressModel.kt"
  "$MAIN/com/example/engine/export/ExportStallWatchdog.kt"
  "$MAIN/com/example/engine/export/ExportFallbackBudget.kt"
  "$MAIN/com/example/engine/controller/PreviewMixPolicy.kt"
  "$MAIN/com/example/engine/KeyframeInterpolator.kt"
  "$MAIN/com/example/engine/motion/ClipMotionEngine.kt"
  "$MAIN/com/example/engine/audio/AutoDucking.kt"
  "$MAIN/com/example/engine/audio/PitchSafeStretch.kt"
  "$MAIN/com/example/engine/ai/MotionTrackingModels.kt"
  "$MAIN/com/example/engine/ai/MotionTrackingEvaluator.kt"
  "$MAIN/com/example/engine/ai/MotionTrackCodec.kt"
  "$MAIN/com/example/engine/ai/OverlayTrackBinding.kt"
  "$MAIN/com/ahstudio/animation/easing/Easing.kt"
  "$MAIN/com/ahstudio/animation/keyframes/Keyframe.kt"
  "$MAIN/com/ahstudio/animation/keyframes/KeyframeTrackData.kt"
  "$MAIN/com/ahstudio/animation/keyframes/KeyframeEvaluator.kt"
  "$MAIN/com/ahstudio/animation/expression/ExpressionLanguage.kt"
  "$MAIN/com/ahstudio/animation/procedural/Procedural.kt"
  "$MAIN/com/ahstudio/animation/rig/Rig.kt"
  "$MAIN/com/example/engine/export/AudioMixMath.kt"
  "$MAIN/com/example/engine/export/AudioMixPlan.kt"
  "$MAIN/com/example/engine/export/TimelineAudioMixer.kt"
  "$MAIN/com/example/engine/composition/gpu/GpuShaders.kt"
  "$MAIN/com/ahstudio/color/primary/PipelineConsts.kt"
  "$MAIN/com/ahstudio/color/gpu/ColorShaderSource.kt"
  "$MAIN/com/example/captions/audio/Audio.kt"
  "$MAIN/com/example/captions/audio/AudioExtractor.kt"
  "$MAIN/com/example/captions/cache/CaptionCaches.kt"
  "$MAIN/com/example/captions/core/Errors.kt"
  "$MAIN/com/example/captions/core/Language.kt"
  "$MAIN/com/example/captions/core/Models.kt"
  "$MAIN/com/example/captions/core/Time.kt"
  "$MAIN/com/example/captions/core/language/LanguageTag.kt"
  "$MAIN/com/example/captions/engine/AutoCaptionEngine.kt"
  "$MAIN/com/example/captions/recognition/CaptionLanguages.kt"
  "$MAIN/com/example/captions/recognition/SpeechRecognition.kt"
  "$MAIN/com/example/captions/recognition/providers/VadSpeechChunker.kt"
  "$MAIN/com/example/captions/recognition/providers/WhisperNativeBridge.kt"
  "$MAIN/com/example/captions/segmentation/Segmentation.kt"
  "$MAIN/com/example/captions/speaker/Speaker.kt"
  "$MAIN/com/example/captions/speaker/MfccDiarizationEngine.kt"
  "$MAIN/com/example/captions/subtitle/Subtitles.kt"
  "$MAIN/com/example/captions/timing/CaptionTimingEngine.kt"
  "$MAIN/com/example/captions/timing/WordTimestampEngine.kt"
  "$MAIN/com/example/captions/transcript/Transcript.kt"
  "$MAIN/com/example/captions/translation/OfflineCaptionTranslator.kt"
  "$MAIN/com/example/engine/captions/CaptionRenderSyncPolicy.kt"
  "$MAIN/com/example/engine/captions/TimelineCaptionPlanner.kt"
  # ---- background removal / cutout engine -------------------------------------------------
  "$MAIN/com/example/engine/ai/cutout/SubjectCutout.kt"
  "$MAIN/com/example/engine/ai/cutout/CutoutBrush.kt"
  "$MAIN/com/example/engine/ai/cutout/MaskTemporalFilter.kt"
  "$MAIN/com/example/engine/ai/cutout/MaskMotionEstimator.kt"
  "$MAIN/com/example/engine/ai/cutout/SubjectMaskFrameCache.kt"
  "$MAIN/com/example/engine/ai/cutout/ClipCutoutRecord.kt"
  "$MAIN/com/example/engine/ai/cutout/ClipCutoutCanvas.kt"
  "$MAIN/com/example/engine/ai/cutout/ClipCutoutMatte.kt"
  "$MAIN/com/example/engine/ai/cutout/ClipCutoutCodec.kt"
  "$MAIN/com/example/engine/ai/cutout/ClipCutoutStore.kt"
  "$MAIN/com/example/engine/ai/cutout/ColorKeyDetector.kt"
  "$MAIN/com/example/engine/composition/ProjectBackground.kt"

  # ---- tests ------------------------------------------------------------------------------
  "$TEST/com/example/engine/ai/cutout/BgRemoveContractTest.kt"
  "$TEST/com/example/engine/ai/cutout/ColorKeyDetectorTest.kt"
  "$TEST/com/example/engine/ai/cutout/MaskDecodingTest.kt"
  "$TEST/com/example/engine/ai/cutout/MaskAnalysisCadenceTest.kt"
  "$TEST/com/example/engine/ai/cutout/MaskMotionEstimatorTest.kt"
  "$TEST/com/example/engine/ai/cutout/SubjectMaskFrameCacheTest.kt"
  "$TEST/com/example/engine/ai/cutout/ClipCutoutStoreTest.kt"
  "$TEST/com/example/MaskTemporalFilterTest.kt"
  "$TEST/com/example/engine/composition/ProjectBackgroundTest.kt"

  # ---- harness ----------------------------------------------------------------------------
  "$HARNESS/AndroidContextStub.kt"
  "$HARNESS/AndroidLogStub.kt"
  "$HARNESS/SubjectMaskWorkerStub.kt"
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
EXTRA_CP=""
if [ -f "$COROUTINES_JAR" ]; then EXTRA_CP="-cp $COROUTINES_JAR"; fi

echo "== compiling ${#SOURCES[@]} files with $KOTLINC_BIN"
RUN_CP="$OUT/classes.jar:$STDLIB"
[ -f "$COROUTINES_JAR" ] && RUN_CP="$RUN_CP:$COROUTINES_JAR"
"$KOTLINC_BIN" -nowarn -jvm-target 17 -cp "$STDLIB${COROUTINES_JAR:+:$COROUTINES_JAR}" -d "$OUT/classes.jar" "${SOURCES[@]}"

echo "== running tests"
"$JAVA_BIN" -Xmx512m -Dfile.encoding=UTF-8 -Djava.awt.headless=true \
  -Dah.tests.forbidSkips=true \
  -cp "$RUN_CP" \
  com.example.toolchain.TestRunner \
  com.example.engine.ai.cutout.BgRemoveContractTest \
  com.example.engine.ai.cutout.ColorKeyDetectorTest \
  com.example.engine.ai.cutout.MaskDecodingTest \
  com.example.engine.ai.cutout.MaskAnalysisCadenceTest \
  com.example.engine.ai.cutout.MaskMotionEstimatorTest \
  com.example.engine.ai.cutout.SubjectMaskFrameCacheTest \
  com.example.engine.ai.cutout.ClipCutoutStoreTest \
  com.example.MaskTemporalFilterTest \
  com.example.engine.composition.ProjectBackgroundTest
