#!/usr/bin/env bash
# Real domain/order/history tests on a JVM. Does NOT simulate Android/GLES/Compose rendering.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
MAIN="$ROOT/app/src/main/java"
TEST="$ROOT/app/src/test/java"
HARNESS="$ROOT/toolchain/verify/kotlin_logic"
KOTLINC="${KOTLINC:-kotlinc}"
KOTLIN_HOME="$(cd "$(dirname "$(readlink -f "$(command -v "$KOTLINC")")")/.." && pwd)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
# TimelineModels only stores this Android audio configuration type; these tests never use it.
cat > "$OUT/MasterAudioSettingsStub.kt" <<'STUB'
package com.ahstudio.audio.master.integration
class MasterAudioSettings
STUB
CP="$KOTLIN_HOME/lib/kotlinx-coroutines-core-jvm.jar"
"$KOTLINC" -nowarn -jvm-target 17 -cp "$CP" -d "$OUT/tests.jar" \
  "$OUT/MasterAudioSettingsStub.kt" \
  "$MAIN/com/ahstudio/animation/math/AnimMath.kt" \
  "$MAIN/com/ahstudio/animation/curves/Bezier.kt" \
  "$MAIN/com/ahstudio/animation/speed/SpeedRamp.kt" \
  "$MAIN/com/ahstudio/animation/speed/SpeedPresets.kt" \
  "$MAIN/com/example/domain/model/AudioEffectsToolState.kt" \
  "$MAIN/com/example/domain/model/TimelineModels.kt" \
  "$MAIN/com/example/domain/model/CropSettings.kt" \
  "$MAIN/com/example/domain/model/ProjectSettings.kt" \
  "$MAIN/com/example/domain/model/ClipMotion.kt" \
  "$MAIN/com/example/engine/TimelineSnapshots.kt" \
  "$MAIN/com/example/engine/SelectedTrackElement.kt" \
  "$MAIN/com/example/engine/timeline/TimelineSelection.kt" \
  "$MAIN/com/example/engine/timeline/TimelineTrackLocks.kt" \
  "$MAIN/com/example/engine/crop/CropDraftRegistry.kt" \
  "$MAIN/com/example/engine/layers/LayerOrdering.kt" \
  "$MAIN/com/example/engine/history/TimelineActionManager.kt" \
  "$MAIN/com/example/engine/composition/ComposedFrame.kt" \
  "$MAIN/com/example/engine/composition/CompositionRenderGraph.kt" \
  "$MAIN/com/example/engine/timeline/TimelineFrameState.kt" \
  "$MAIN/com/example/engine/timeline/TimelineClipVisibility.kt" \
  "$MAIN/com/example/engine/preview/PreviewLayerPlanner.kt" \
  "$MAIN/com/example/engine/export/ExportContentRules.kt" \
  "$MAIN/com/example/engine/preview/PreviewFramePlan.kt" \
  "$MAIN/com/example/engine/export/ExportOrientationPolicy.kt" \
  "$TEST/com/example/engine/crop/CropResolutionTest.kt" \
  "$TEST/com/example/engine/layers/LayerOrderingTest.kt" \
  "$TEST/com/example/engine/layers/LayerArrangementTest.kt" \
  "$TEST/com/example/engine/layers/LayerFrameOrderingTest.kt" \
  "$TEST/com/example/engine/timeline/TimelineSelectionTest.kt" \
  "$TEST/com/example/engine/export/ExportContentRulesTest.kt" \
  "$TEST/com/example/engine/preview/PreviewLayerPlannerTest.kt" \
  "$TEST/com/example/engine/preview/PreviewFramePlanTest.kt" \
  "$TEST/com/example/engine/composition/CompositionRenderGraphTest.kt" \
  "$HARNESS/FrameGraphicsTypeStubs.kt" \
  "$HARNESS/FrameTransformTypeStub.kt" \
  "$HARNESS/FrameGpuBoundaryStubs.kt" \
  "$HARNESS/JUnitShim.kt" "$HARNESS/TestRunner.kt"
"$JAVA" -cp "$OUT/tests.jar:$CP:$KOTLIN_HOME/lib/kotlin-stdlib.jar" \
  com.example.toolchain.TestRunner com.example.engine.crop.CropResolutionTest \
  com.example.engine.layers.LayerOrderingTest com.example.engine.layers.LayerArrangementTest \
  com.example.engine.layers.LayerFrameOrderingTest com.example.engine.timeline.TimelineSelectionTest \
  com.example.engine.preview.PreviewFramePlanTest com.example.engine.preview.PreviewLayerPlannerTest \
  com.example.engine.export.ExportContentRulesTest com.example.engine.composition.CompositionRenderGraphTest
