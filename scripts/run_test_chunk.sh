#!/bin/bash
# Chunked JVM test runner for the sandbox: the snapshot-restore cycle kills background
# processes between messages, so the suite is executed in chunks that each finish inside
# one command timeout. Results XMLs are aggregated into $AGG after every chunk.
set -u
CHUNK="${1:?chunk index required}"
NCHUNKS="${2:-8}"
AGG=/home/z/ah-build/test-aggregate
LIST=/tmp/all_tests.txt
CHUNKDIR=/home/z/ah-build/chunks
mkdir -p "$AGG" "$CHUNKDIR"

TOTAL=$(wc -l < "$LIST")
PER=$(( (TOTAL + NCHUNKS - 1) / NCHUNKS ))
START=$(( (CHUNK - 1) * PER ))
END=$(( START + PER ))
[ "$END" -gt "$TOTAL" ] && END=$TOTAL

PATTERN_FILE="$CHUNKDIR/chunk_${CHUNK}.txt"
sed -n "$((START + 1)),${END}p" "$LIST" > "$PATTERN_FILE"
ARGS=()
while IFS= read -r cls; do
  ARGS+=(--tests "$cls")
done < "$PATTERN_FILE"
echo "chunk $CHUNK: classes $((START + 1))..$END of $TOTAL ($(wc -l < "$PATTERN_FILE") patterns)"

export JAVA_HOME=/home/z/my-project/toolchain/jdk21
export ANDROID_HOME=/home/z/my-project/toolchain/android-sdk
cd /home/z/my-project

./gradlew :app:testDebugUnitTest --no-daemon --no-configuration-cache --no-build-cache \
  --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1800m -XX:MaxMetaspaceSize=448m -Dfile.encoding=UTF-8 -Djava.awt.headless=true" \
  --init-script scripts/sandbox-mirror-init.gradle "${ARGS[@]}" > "/tmp/chunk_${CHUNK}.log" 2>&1
STATUS=$?

RESULTS=/home/z/ah-build/app/test-results/testDebugUnitTest
if [ -d "$RESULTS" ]; then
  STAMP=$(date +%s%N)
  mkdir -p "$AGG/chunk_${CHUNK}_$STAMP"
  cp -r "$RESULTS/." "$AGG/chunk_${CHUNK}_$STAMP/" 2>/dev/null
fi

echo "gradle exit: $STATUS"
tail -3 "/tmp/chunk_${CHUNK}.log"
XMLS=$(find "$RESULTS" -name "*.xml" 2>/dev/null | wc -l)
if [ "$XMLS" -gt 0 ]; then
  python3 - "$RESULTS" <<'EOF'
import glob, sys, xml.etree.ElementTree as ET
tests = fail = skip = 0
for f in glob.glob(sys.argv[1] + "/**/*.xml", recursive=True):
    try:
        r = ET.parse(f).getroot()
        tests += int(r.get("tests", 0)); fail += int(r.get("failures", 0)) + int(r.get("errors", 0)); skip += int(r.get("skipped", 0))
    except Exception:
        pass
print(f"CHUNK SUMMARY: {tests} tests, {fail} failed, {skip} skipped")
EOF
fi
exit 0
