#!/usr/bin/env bash
# Focused JVM harness for the Audio Effects tool.
#
# Compiles the tool's android-free DSP (preset catalogue + chain) together with its tests and runs
# them on a plain JVM: the presets are verified by processing real PCM, not by checking that a card
# renders. Also compiles the two pure-Kotlin integration points (the persisted model and its
# selection resolver) so the state plumbing is covered by the same run.
#
# Usage: toolchain/verify/run_audio_effects_tests.sh
#   KOTLINC=/path/to/kotlinc JAVA_HOME=... to override the toolchain.
set -euo pipefail
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
OUT="${TMPDIR:-/tmp}/ahstudio-audio-effects-tests"
KOTLINC_BIN="${KOTLINC:-kotlinc}"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"

rm -rf "$OUT"; mkdir -p "$OUT"

# Stub for the one class TimelineModels references that is not pure-JVM (MasterAudioRenderer's
# settings data class) - the Audio Effects tests never construct it, it only has to resolve.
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
  # --- the tool's DSP (android-free by construction) ---
  "$MAIN/com/ahstudio/audio/master/effects/AudioEffectPreset.kt"
  "$MAIN/com/ahstudio/audio/master/effects/DspPrimitives.kt"
  "$MAIN/com/ahstudio/audio/master/effects/AudioEffectChain.kt"
  "$MAIN/com/ahstudio/audio/master/effects/LiveAudioEffectChain.kt"
  "$MAIN/com/example/engine/audio/effects/AudioEffectAuditionWindow.kt"
  # --- the persisted state + mapping back into the DSP (plain data, Moshi-friendly) ---
  "$MAIN/com/example/domain/model/AudioEffectsToolState.kt"
  "$MAIN/com/example/domain/model/TimelineModels.kt"
  "$MAIN/com/example/domain/model/CropSettings.kt"
  "$MAIN/com/example/domain/model/ProjectSettings.kt"
  "$MAIN/com/example/domain/model/ClipMotion.kt"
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
  "$MAIN/com/example/engine/composition/ChromaKeyMath.kt"
  "$MAIN/com/example/engine/composition/ChromaKeyResolver.kt"
  "$MAIN/com/example/engine/composition/CompositionLookResolver.kt"
  "$MAIN/com/example/engine/audio/effects/AudioEffectsEngine.kt"
  "$MAIN/com/example/engine/SelectedTrackElement.kt"
  "$MAIN/com/example/engine/audio/effects/AudioEffectsTargetResolver.kt"
  "$OUT/stubs/com/ahstudio/audio/master/integration/MasterAudioSettingsStub.kt"
  # --- the tests ---
  "$TEST/com/ahstudio/audio/master/effects/AudioEffectCatalogTest.kt"
  "$TEST/com/ahstudio/audio/master/effects/AudioEffectChainTest.kt"
  "$TEST/com/ahstudio/audio/master/effects/LiveAudioEffectChainTest.kt"
  "$TEST/com/example/engine/audio/effects/AudioEffectsWorkflowLogicTest.kt"
  "$TEST/com/example/engine/audio/effects/AudioEffectsStateTest.kt"
  "$TEST/com/example/engine/audio/effects/AudioEffectsTargetResolverTest.kt"
)

# Compile only what the audio-effects tests need.
"$KOTLINC_BIN" -nowarn -jvm-target 17 -d "$OUT/classes" "${SOURCES[@]}"
KOTLIN_HOME="$(dirname "$(dirname "$(command -v "$KOTLINC_BIN" || echo /tmp/kotlinc/bin/kotlinc)")")"
"$JAVA_BIN" -Dah.tests.forbidSkips=true -cp "$OUT/classes:$KOTLIN_HOME/lib/kotlin-stdlib.jar" \
  com.example.toolchain.TestRunner \
  com.ahstudio.audio.master.effects.AudioEffectCatalogTest \
  com.ahstudio.audio.master.effects.AudioEffectChainTest \
  com.ahstudio.audio.master.effects.LiveAudioEffectChainTest \
  com.example.engine.audio.effects.AudioEffectsWorkflowLogicTest \
  com.example.engine.audio.effects.AudioEffectsStateTest \
  com.example.engine.audio.effects.AudioEffectsTargetResolverTest \
  2>&1 | tail -40
