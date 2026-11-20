#!/usr/bin/env bash
# Compiles and RUNS the retouch skin-preset + panel suites on a plain JVM.
#
# What this proves (no device, no Gradle, no Android SDK):
#   app/src/test/.../skin/SkinLookPanelModelTest        -> the panel model the Presets row draws
#   app/src/test/.../core/RetouchSliderMappingTest      -> the ONE slider control law
#   app/src/test/.../core/RetouchToolStoresTest         -> the ONE tool store dispatch
#   app/src/test/.../core/RetouchBadgesTest             -> the ONE "is this card applied?" rule
#   app/src/test/.../core/RetouchThumbGridAndBrushDefaultsTest
#                                                       -> thumbnail grid ratio + brush constants
#   app/src/test/.../skin/SkinLookPresetsTest           -> preset -> SkinPlan -> SKIN_FS uniforms
#   app/src/test/.../RetouchRequestedPresetsTest        -> every requested preset really renders
#   app/src/test/.../RetouchMasterStrengthTest          -> master strength scaling
#
# The PRODUCTION files are the shipping ones - only the JUnit runner and a handful of
# kotlinx-serialization / WarpOp shapes are supplied by `kotlin_logic/` (see
# kotlin_logic/retouch_shims/RetouchHarnessStubs.kt). One known harness limitation is reported,
# never hidden: the project-JSON round trip needs the real kotlinx-serialization library, so that
# single case is listed as an expected failure and is covered by `./gradlew test` in CI.
#
# Requirements: a JDK 17+ and kotlinc 2.x on PATH (or $KOTLINC / $JAVA_HOME pointing at them).
# Usage: toolchain/verify/run_skin_panel_logic_tests.sh [--keep]
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
SHIMS="$HARNESS/retouch_shims"
OUT="${TMPDIR:-/tmp}/ahstudio-skin-panel-tests"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"

command -v "$JAVA_BIN" >/dev/null || { echo "java not found (set JAVA_HOME or JAVA)"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found (set KOTLINC)"; exit 2; }

KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1
trap '[ "$KEEP" = 1 ] || rm -rf "$OUT"' EXIT
rm -rf "$OUT"; mkdir -p "$OUT"

# Production sources: pure Kotlin only (no android.* / androidx.*). The retouch render-plan and
# mesh files are included because the skin engine returns a SkinPlan built from them.
PROD=(
  "$MAIN/com/ahstudio/face/core/FaceModels.kt"
  "$MAIN/com/example/engine/effects/BodyReshape.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchCatalog.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchPresets.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchProcessor.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchMaskBaker.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchMasterStrength.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchSliderMapping.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchToolStores.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchPanelFormat.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchBadges.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchBrushDefaults.kt"
  "$MAIN/com/example/engine/retouch/core/RetouchThumbGrid.kt"
  "$MAIN/com/example/engine/retouch/state/RetouchState.kt"
  "$MAIN/com/example/engine/retouch/skin/SkinLookPresets.kt"
  "$MAIN/com/example/engine/retouch/skin/SkinLookPanel.kt"
  "$MAIN/com/example/engine/retouch/skin/SkinRetouchEngine.kt"
  "$TEST/com/example/engine/retouch/skin/SkinRetouchReference.kt"
  "$MAIN/com/example/engine/retouch/render/SkinUniforms.kt"
  "$MAIN/com/example/engine/retouch/render/RetouchShaders.kt"
  "$MAIN/com/example/engine/retouch/video/RetouchPlans.kt"
  "$MAIN/com/example/engine/retouch/mesh/RetouchMeshTypes.kt"
  "$MAIN/com/example/engine/retouch/mesh/RetouchMeshSanitizer.kt"
  "$MAIN/com/example/engine/retouch/mesh/RetouchFallbackMesh.kt"
  "$MAIN/com/example/engine/retouch/body/BodyRetouchEngine.kt"
  "$MAIN/com/example/engine/retouch/eyes/EyeLipRetouchEngine.kt"
  "$MAIN/com/example/engine/retouch/face/FaceSculptEngine.kt"
  "$MAIN/com/example/engine/retouch/hair/HairRetouchEngine.kt"
  "$MAIN/com/example/engine/retouch/lighting/PortraitLightingEngine.kt"
  "$MAIN/com/example/engine/retouch/lighting/RelightLights.kt"
  "$MAIN/com/example/engine/retouch/lighting/RelightLayoutCache.kt"
  "$MAIN/com/example/engine/retouch/makeup/MakeupEngine.kt"
  "$MAIN/com/example/engine/retouch/video/RetouchFrameProcessor.kt"
)

TESTS=(
  "$TEST/com/example/engine/retouch/skin/SkinLookPanelModelTest.kt"
  "$TEST/com/example/engine/retouch/core/RetouchSliderMappingTest.kt"
  "$TEST/com/example/engine/retouch/core/RetouchToolStoresTest.kt"
  "$TEST/com/example/engine/retouch/core/RetouchBadgesTest.kt"
  "$TEST/com/example/engine/retouch/core/RetouchThumbGridAndBrushDefaultsTest.kt"
  "$TEST/com/example/engine/retouch/SkinLookPresetsTest.kt"
  "$TEST/com/example/engine/retouch/RetouchRequestedPresetsTest.kt"
  "$TEST/com/example/engine/retouch/RetouchMasterStrengthTest.kt"
)

SUITES=(
  com.example.engine.retouch.skin.SkinLookPanelModelTest
  com.example.engine.retouch.core.RetouchSliderMappingTest
  com.example.engine.retouch.core.RetouchToolStoresTest
  com.example.engine.retouch.core.RetouchBadgesTest
  com.example.engine.retouch.core.RetouchThumbGridAndBrushDefaultsTest
  com.example.engine.retouch.SkinLookPresetsTest
  com.example.engine.retouch.RetouchRequestedPresetsTest
  com.example.engine.retouch.RetouchMasterStrengthTest
)

# Tests that CANNOT pass in this harness, with the reason CI reports instead of a silent skip.
EXPECTED_FAILURES=(
  "thePresetAndItsAdjustmentsSurviveAProjectRoundTrip:kotlinx-serialization is stubbed here; the real project JSON round trip runs in ./gradlew test"
)

KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_HOME="$(cd "$(dirname "$KOTLINC_REAL")/.." && pwd)"
STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found next to kotlinc ($STDLIB)"; exit 2; }

echo "== compiling ${#PROD[@]} production files + harness"
"$KOTLINC_BIN" -nowarn -jvm-target 17 -d "$OUT/prod.jar" \
  "${PROD[@]}" "$SHIMS"/*.kt "$HARNESS/JUnitShim.kt" "$HARNESS/TestRunner.kt"

echo "== compiling ${#TESTS[@]} test files"
"$KOTLINC_BIN" -nowarn -jvm-target 17 -cp "$OUT/prod.jar" -d "$OUT/tests.jar" "${TESTS[@]}"

echo "== running"
set +e
"$JAVA_BIN" -cp "$OUT/prod.jar:$OUT/tests.jar:$STDLIB" \
  com.example.toolchain.TestRunner "${SUITES[@]}" 2>&1 | tee "$OUT/run.log"
STATUS=${PIPESTATUS[0]}
set -e

# Split the expected (harness-limitation) failures from real ones.
EXPECTED_HITS=0
for entry in "${EXPECTED_FAILURES[@]}"; do
  test_name="${entry%%:*}"
  reason="${entry#*:}"
  if grep -q "FAIL $test_name" "$OUT/run.log"; then
    EXPECTED_HITS=$((EXPECTED_HITS + 1))
    echo "EXPECTED (harness limitation): $test_name - $reason"
  fi
done

echo
TOTAL=$(grep -c '^  PASS ' "$OUT/run.log" || true)
FAILED=$(grep -c '^  FAIL ' "$OUT/run.log" || true)
SKIPPED=$(grep -c '^  SKIP ' "$OUT/run.log" || true)
echo "=============================================================================="
echo "pass=$TOTAL fail=$FAILED skip=$SKIPPED expected_harness_failures=$EXPECTED_HITS/${#EXPECTED_FAILURES[@]}"
echo "=============================================================================="

if [ "$SKIPPED" -ne 0 ]; then
  echo "skipped tests are not proof - remove the skip or make it an expected failure"; exit 1
fi
if [ "$FAILED" -ne "$EXPECTED_HITS" ]; then
  echo "unexpected failures present"; exit 1
fi
exit 0
