#!/usr/bin/env bash
# Compiles and RUNS the pure-Kotlin logic tests (chroma key, mask decoding, preview policy) on a plain JVM.
#
# Why this exists: the Android unit tests need Gradle + the Android SDK + a Maven mirror for androidx /
# ML Kit / Media3. In a sandbox that has none of those, this script still executes the real test files
# against the real production sources - the only difference is the JUnit runner and a `kotlinc` binary.
#
# Two `android.graphics` types are supplied as shape-only stubs by the harness itself
# (kotlin_logic/AndroidGraphicsStubs.kt), because a couple of otherwise pure production files merely
# mention them. See that file's warning: the stubs add no behaviour and no test may rely on them.
#
# Requirements: a JDK 17+ and kotlinc 2.x on PATH (or $KOTLINC / $JAVA_HOME pointing at them).
#   java   -> $JAVA_HOME/bin/java
#   kotlinc-> $KOTLINC (default: `kotlinc` from PATH)
#
# Usage: toolchain/verify/run_logic_tests.sh [--keep]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
OUT="${TMPDIR:-/tmp}/ahstudio-logic-tests"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"

command -v "$JAVA_BIN" >/dev/null || { echo "java not found (set JAVA_HOME or JAVA)"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found (set KOTLINC)"; exit 2; }

rm -rf "$OUT"; mkdir -p "$OUT"

SOURCES=(
  # production: pure Kotlin only (no android.* / androidx.* imports)
  "$MAIN/com/example/domain/model/CropSettings.kt"
  "$MAIN/com/example/domain/model/ProjectSettings.kt"
  # Preview canvas / clip FIT geometry: the rule that sizes the editor preview and the first clip
  # inside it (pure Kotlin - the bug it pins was a Compose layout overflow, see PreviewFitTest).
  "$MAIN/com/example/domain/model/PreviewFit.kt"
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
  # The import media-kind classifier — pure Kotlin; guards the Photo "Not Selected" root cause
  # (HEIC/AVIF/GIF/BMP photos must classify as images, never as videos).
  "$MAIN/com/example/engine/media/MediaKindClassifier.kt"
  # The export's stall/progress model and the chunked PCM mix - the two pieces of this patch whose
  # arithmetic decides what the panel shows and what the mix sounds like. They use no android.* at
  # all, which is the point: the numbers can be executed here.
  "$MAIN/com/example/engine/export/ExportProgressModel.kt"
  "$MAIN/com/example/engine/export/ExportStallWatchdog.kt"
  "$MAIN/com/example/engine/export/ExportFallbackBudget.kt"
  # The chunked PCM mix, and the whole closure it reaches: `AudioTrackDescriptor` (AudioMixMath.kt)
  # carries an `AutoDucking.DuckEnvelope`; AutoDucking reads `PreviewMixPolicy`; that calls
  # `KeyframeInterpolator`; which calls `OverlayTrackCodec` -> `MotionTrackingModels` / the keyframe
  # evaluator. The only non-pure hop is `android.graphics.RectF` / `Matrix`, which the harness stubs.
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
  # offline auto-captions core, DSP, planner, JNI parser & translator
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
  # DP-18 transition-preview parity: the timeline domain models (pure Kotlin: single
  # java.util.UUID import, every referenced type defined in-file) + the single-texture
  # fallback motion, so TransitionPreviewMotionParityTest pins preview-vs-GPU contract here.
  "$MAIN/com/example/domain/model/TimelineModels.kt"
  "$MAIN/com/example/engine/composition/TransitionPreviewMotion.kt"
  # tests
  "$TEST/com/example/captions/CaptionsCoreUnitTest.kt"
  # NOTE (2026-11-30 effects audit): OfflineAutoCaptionsLogicTest and
  # AutoCaptionsTenPointVerificationTest use RobolectricTestRunner and CANNOT compile in this
  # plain-JVM harness — their single kotlinc invocation failed wholesale, so ZERO logic tests
  # ran (silently) since they were added. They keep running in CI's testDebugUnitTest, where
  # Robolectric is on the classpath. Keep them out of this list.

  "$TEST/com/example/engine/export/ExportSurfaceSizeTest.kt"
  "$TEST/com/example/engine/export/ExportBlackFrameGuardTest.kt"
  "$TEST/com/example/engine/export/DecoderBudgetTest.kt"
  "$TEST/com/example/engine/export/CodecAllocationPolicyTest.kt"
  "$TEST/com/example/engine/export/TrackingHealthTest.kt"
  "$TEST/com/example/engine/export/TrackingPrewarmPlanTest.kt"
  "$TEST/com/example/engine/export/ExportOrientationPolicyTest.kt"
  "$TEST/com/example/engine/export/ExportProgressModelTest.kt"
  "$TEST/com/example/engine/export/ExportStallWatchdogTest.kt"
  "$TEST/com/example/engine/export/ExportFallbackBudgetTest.kt"
  "$TEST/com/example/engine/export/AudioMixPlanTest.kt"
  "$TEST/com/example/engine/export/TimelineAudioMixerTest.kt"
  "$TEST/com/example/engine/export/AudioExportWindowTest.kt"
  "$TEST/com/example/engine/composition/TransitionPreviewMotionParityTest.kt"

  "$TEST/com/example/engine/media/MediaKindClassifierTest.kt"
  "$TEST/com/example/engine/composition/gpu/GpuSamplerContractTest.kt"
  "$TEST/com/ahstudio/color/gpu/ColorVariantShaderContractTest.kt"
  "$TEST/com/example/engine/composition/ChromaKeyMathTest.kt"
  "$TEST/com/example/engine/composition/ChromaKeyResolverTest.kt"
  "$TEST/com/example/engine/composition/CompositionLookResolverTest.kt"
  "$TEST/com/example/domain/model/PreviewFitTest.kt"
  "$TEST/com/ahstudio/color/LutAtlasLayoutTest.kt"
  "$TEST/com/example/engine/effects/media3/PreviewGraphDecisionTest.kt"
  "$TEST/com/example/engine/ai/cutout/MaskDecodingTest.kt"
  "$TEST/com/example/engine/ai/cutout/MaskAnalysisCadenceTest.kt"
  # harness
  "$HARNESS/MasterAudioSettingsStub.kt"
  "$HARNESS/AndroidGraphicsStubs.kt"
  "$HARNESS/AndroidNetStubs.kt"
  "$HARNESS/KotlinxSerializationStubs.kt"
  "$HARNESS/KotlinxSerializationDescriptorsStubs.kt"
  "$HARNESS/KotlinxSerializationEncodingStubs.kt"
  "$HARNESS/JUnitShim.kt"
  "$HARNESS/TestRunner.kt"
)

# kotlinc lives in a distribution: <home>/bin/kotlinc with the stdlib in <home>/lib.
KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_HOME="$(cd "$(dirname "$KOTLINC_REAL")/.." && pwd)"
STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found next to kotlinc ($STDLIB)"; exit 2; }
COROUTINES_JAR="$KOTLIN_HOME/lib/kotlinx-coroutines-core-jvm.jar"
EXTRA_CP=""
if [ -f "$COROUTINES_JAR" ]; then
  EXTRA_CP="-cp $COROUTINES_JAR"
  RUN_CP="$OUT/classes.jar:$STDLIB:$COROUTINES_JAR"
else
  RUN_CP="$OUT/classes.jar:$STDLIB"
fi

echo "== compiling ${#SOURCES[@]} files with $KOTLINC_BIN"
"$KOTLINC_BIN" -nowarn -jvm-target 17 $EXTRA_CP -d "$OUT/classes.jar" "${SOURCES[@]}"

NATIVE_PROPS=()
NATIVE_BUILD_DIR="${TMPDIR:-/tmp}/ahstudio-whisper-native"
JAVA_HOME_RESOLVED="${JAVA_HOME:-$(cd "$(dirname "$(readlink -f "$(command -v "$JAVA_BIN")")")/.." && pwd)}"
SMALL_MODEL="${AH_WHISPER_MODEL:-/tmp/models/ggml-small-q5_1.bin}"

if [ "${AH_DISABLE_NATIVE_BUILD:-0}" != "1" ] && command -v gcc >/dev/null 2>&1 && command -v g++ >/dev/null 2>&1 && [ -f "$JAVA_HOME_RESOLVED/include/jni.h" ]; then
  mkdir -p "$NATIVE_BUILD_DIR"
  WHISPER_DIR="$REPO_ROOT/app/src/main/cpp/whisper"
  JNI_SRC="$REPO_ROOT/app/src/main/cpp/whisper_jni.cpp"
  SO_OUT="$NATIVE_BUILD_DIR/libah_whisper.so"
  ARCH="$(uname -m)"
  SIMD_FLAGS=""
  if [ "$ARCH" = "x86_64" ]; then
    SIMD_FLAGS="-mavx2 -mfma -mf16c"
  fi
  if [ ! -f "$SO_OUT" ] || [ "$JNI_SRC" -nt "$SO_OUT" ] || [ "$WHISPER_DIR/whisper.cpp" -nt "$SO_OUT" ]; then
    echo "== building host native JNI library ($SO_OUT)"
    for csrc in ggml.c ggml-alloc.c ggml-backend.c ggml-quants.c; do
      obj="$NATIVE_BUILD_DIR/${csrc%.c}.o"
      if [ ! -f "$obj" ] || [ "$WHISPER_DIR/$csrc" -nt "$obj" ]; then
        gcc -O3 $SIMD_FLAGS -fPIC -pthread -D_GNU_SOURCE -I"$WHISPER_DIR" -c "$WHISPER_DIR/$csrc" -o "$obj"
      fi
    done
    if [ ! -f "$NATIVE_BUILD_DIR/whisper.o" ] || [ "$WHISPER_DIR/whisper.cpp" -nt "$NATIVE_BUILD_DIR/whisper.o" ]; then
      g++ -O3 $SIMD_FLAGS -fPIC -std=c++17 -pthread -I"$WHISPER_DIR" -c "$WHISPER_DIR/whisper.cpp" -o "$NATIVE_BUILD_DIR/whisper.o"
    fi
    JNI_MD_INC=""
    [ -d "$JAVA_HOME_RESOLVED/include/linux" ] && JNI_MD_INC="-I$JAVA_HOME_RESOLVED/include/linux"
    [ -d "$JAVA_HOME_RESOLVED/include/darwin" ] && JNI_MD_INC="-I$JAVA_HOME_RESOLVED/include/darwin"
    g++ -O3 $SIMD_FLAGS -fPIC -shared -std=c++17 -pthread \
      -I"$REPO_ROOT/app/src/main/cpp" -I"$WHISPER_DIR" \
      -I"$JAVA_HOME_RESOLVED/include" $JNI_MD_INC \
      "$JNI_SRC" \
      "$NATIVE_BUILD_DIR/ggml.o" "$NATIVE_BUILD_DIR/ggml-alloc.o" \
      "$NATIVE_BUILD_DIR/ggml-backend.o" "$NATIVE_BUILD_DIR/ggml-quants.o" \
      "$NATIVE_BUILD_DIR/whisper.o" -lm -ldl -o "$SO_OUT"
  fi
  NATIVE_PROPS+=("-Dah.whisper.so=$SO_OUT")
fi

if [ -f "$SMALL_MODEL" ]; then
  NATIVE_PROPS+=("-Dah.whisper.model=$SMALL_MODEL")
fi

REQUIRE_NATIVE="${AH_REQUIRE_NATIVE_WHISPER:-true}"
FORBID_SKIPS="${AH_FORBID_SKIPS:-$REQUIRE_NATIVE}"
NATIVE_PROPS+=("-Dah.tests.requireNative=$REQUIRE_NATIVE" "-Dah.tests.forbidSkips=$FORBID_SKIPS")

echo "== running tests"
"$JAVA_BIN" --enable-native-access=ALL-UNNAMED -Xmx384m -Dfile.encoding=UTF-8 -Djava.awt.headless=true "${NATIVE_PROPS[@]}" -cp "$RUN_CP" \
  com.example.toolchain.TestRunner \
  com.example.captions.CaptionsCoreUnitTest \
  com.example.engine.media.MediaKindClassifierTest \
  com.example.engine.composition.ChromaKeyMathTest \
  com.example.engine.composition.ChromaKeyResolverTest \
  com.example.engine.composition.CompositionLookResolverTest \
  com.example.domain.model.PreviewFitTest \
  com.ahstudio.color.LutAtlasLayoutTest \
  com.example.engine.effects.media3.PreviewGraphDecisionTest \
  com.example.engine.ai.cutout.MaskDecodingTest \
  com.example.engine.ai.cutout.MaskAnalysisCadenceTest \
  com.example.engine.export.ExportSurfaceSizeTest \
  com.example.engine.export.ExportBlackFrameGuardTest \
  com.example.engine.export.DecoderBudgetTest \
  com.example.engine.export.CodecAllocationPolicyTest \
  com.example.engine.export.TrackingHealthTest \
  com.example.engine.export.TrackingPrewarmPlanTest \
  com.example.engine.export.ExportOrientationPolicyTest \
  com.example.engine.composition.gpu.GpuSamplerContractTest \
  com.ahstudio.color.gpu.ColorVariantShaderContractTest \
  com.example.engine.export.ExportProgressModelTest \
  com.example.engine.export.ExportStallWatchdogTest \
  com.example.engine.export.ExportFallbackBudgetTest \
  com.example.engine.export.AudioMixPlanTest \
  com.example.engine.export.TimelineAudioMixerTest \
  com.example.engine.export.AudioExportWindowTest \
  com.example.engine.composition.TransitionPreviewMotionParityTest \

