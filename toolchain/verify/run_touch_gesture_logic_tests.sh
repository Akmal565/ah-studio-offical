#!/usr/bin/env bash
# Compiles and RUNS the touch-gesture logic tests on a plain JVM.
#
# Scope: `TransformGestureMath` — the pure-Kotlin maths the ONE preview-element gesture detector
# (`InteractiveTransformOverlay.detectElementTouchGestures`) executes for every drag / pinch /
# rotate on overlays, stickers and text. The Compose detector itself is exercised by the device
# suite; what this harness proves is that the coordinate mapping, focal-point scaling, angle
# unwrapping and snapping the detector calls are EXECUTED and correct, not just read.
#
# Requirements: a JDK 17+ and kotlinc 2.x on PATH (or $KOTLINC / $JAVA_HOME pointing at them).
#
# Usage: toolchain/verify/run_touch_gesture_logic_tests.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MAIN="$REPO_ROOT/app/src/main/java"
TEST="$REPO_ROOT/app/src/test/java"
HARNESS="$REPO_ROOT/toolchain/verify/kotlin_logic"
OUT="${TMPDIR:-/tmp}/ahstudio-touch-gesture-logic-tests"
JAVA_BIN="${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}"
JAVA_BIN="${JAVA_BIN:-java}"
KOTLINC_BIN="${KOTLINC:-kotlinc}"

command -v "$JAVA_BIN" >/dev/null || { echo "java not found (set JAVA_HOME or JAVA)"; exit 2; }
command -v "$KOTLINC_BIN" >/dev/null || { echo "kotlinc not found (set KOTLINC)"; exit 2; }

rm -rf "$OUT"; mkdir -p "$OUT"

SOURCES=(
  "$MAIN/com/example/engine/gestures/TransformGestureMath.kt"
  "$HARNESS/JUnitShim.kt"
  "$HARNESS/TestRunner.kt"
  "$TEST/com/example/engine/gestures/TransformGestureMathTest.kt"
)

KOTLINC_REAL="$(readlink -f "$(command -v "$KOTLINC_BIN")")"
KOTLIN_HOME="$(cd "$(dirname "$KOTLINC_REAL")/.." && pwd)"
STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
[ -f "$STDLIB" ] || { echo "kotlin-stdlib.jar not found next to kotlinc ($STDLIB)"; exit 2; }

echo "== compiling ${#SOURCES[@]} files with $KOTLINC_BIN"
"$KOTLINC_BIN" -nowarn -jvm-target 17 -d "$OUT/classes.jar" "${SOURCES[@]}"

echo "== running tests"
"$JAVA_BIN" -Xmx512m -Dfile.encoding=UTF-8 -Djava.awt.headless=true \
  -Dah.tests.forbidSkips=true \
  -cp "$OUT/classes.jar:$STDLIB" \
  com.example.toolchain.TestRunner \
  com.example.engine.gestures.TransformGestureMathTest
