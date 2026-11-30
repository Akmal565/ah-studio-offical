#!/usr/bin/env bash
# Focused JVM harness: the export audio-mix files + their tests (the pieces this patch changed).
# Reuses the repo's own stub harness; compiles only what the audio tests need.
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
OUT="${TMPDIR:-/tmp}/ahstudio-audio-tests"
KOTLINC_BIN="${KOTLINC:-kotlinc}"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"

rm -rf "$OUT"; mkdir -p "$OUT"

# Stub for the one class TimelineModels references that is not pure-JVM (MasterAudioRenderer's
# settings data class) - the audio tests never construct it, it only has to resolve.
mkdir -p "$OUT/stubs/com/ahstudio/audio/master/integration"
cat > "$OUT/stubs/com/ahstudio/audio/master/integration/MasterAudioSettingsStub.kt" <<'EOF'
package com.ahstudio.audio.master.integration
class MasterAudioSettings
EOF

SOURCES=(
  "$HARNESS/JUnitShim.kt"
  "$HARNESS/AndroidGraphicsStubs.kt"
  "$HARNESS/KotlinxSerializationStubs.kt"
  "$HARNESS/KotlinxSerializationEncodingStubs.kt"
  "$HARNESS/KotlinxSerializationDescriptorsStubs.kt"
  "$HARNESS/TestRunner.kt"
  "$OUT/stubs/com/ahstudio/audio/master/integration/MasterAudioSettingsStub.kt"
  "$MAIN/com/example/domain/model/AudioEffectsToolState.kt"
  "$MAIN/com/example/domain/model/TimelineModels.kt"
  "$MAIN/com/example/domain/model/CropSettings.kt"
  "$MAIN/com/example/domain/model/ProjectSettings.kt"
  "$MAIN/com/example/domain/model/ClipMotion.kt"
  "$MAIN/com/ahstudio/animation/math/AnimMath.kt"
  "$MAIN/com/ahstudio/animation/curves/Bezier.kt"
  "$MAIN/com/ahstudio/animation/speed/SpeedRamp.kt"
  "$MAIN/com/ahstudio/animation/speed/SpeedPresets.kt"
  "$MAIN/com/example/engine/composition/ChromaKeyMath.kt"
  "$MAIN/com/example/engine/composition/ChromaKeyResolver.kt"
  "$MAIN/com/example/engine/composition/CompositionLookResolver.kt"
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
  "$TEST/com/example/engine/export/ExportProgressModelTest.kt"
  "$TEST/com/example/engine/export/ExportStallWatchdogTest.kt"
  "$TEST/com/example/engine/export/AudioMixPlanTest.kt"
  "$TEST/com/example/engine/export/TimelineAudioMixerTest.kt"
  "$TEST/com/example/engine/export/AudioMixMathTest.kt"
  "$TEST/com/example/engine/export/AudioExportWindowTest.kt"
  "$TEST/com/example/engine/controller/PreviewMixPolicyTest.kt"
)

"$KOTLINC_BIN" -d "$OUT/classes" -nowarn "${SOURCES[@]}"
KOTLINC_LIB="$(dirname "$(dirname "$(command -v "$KOTLINC_BIN" || echo /tmp/kotlinc/bin/kotlinc)")")/lib"
"$JAVA_BIN" -cp "$OUT/classes:$KOTLINC_LIB/kotlin-stdlib.jar" com.example.toolchain.TestRunner \
  com.example.engine.export.AudioMixMathTest \
  com.example.engine.export.ExportProgressModelTest \
  com.example.engine.export.ExportStallWatchdogTest \
  com.example.engine.export.AudioMixPlanTest \
  com.example.engine.export.AudioExportWindowTest \
  com.example.engine.controller.PreviewMixPolicyTest \
  com.example.engine.export.TimelineAudioMixerTest \
2>&1 | tail -30
