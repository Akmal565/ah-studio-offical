#!/usr/bin/env bash
# Fetches a public-API android.jar so toolchain/verify/run_export_engine_tests.sh can compile the
# REAL export classes on a plain JVM (no Android SDK required).
#
# Only public API stubs are needed: the harness never executes an `android.*` method that touches the
# device - every runtime Android call in the code under test is either not reached (the tested logic
# is the pure arithmetic around it) or replaced by a fake from toolchain/verify/export_engine/.
#
# Usage: toolchain/verify/fetch_android_jar.sh [dest]   (default /tmp/android-34.jar)
set -euo pipefail
DEST="${1:-/tmp/android-34.jar}"
if [ -f "$DEST" ] && [ "$(stat -c%s "$DEST" 2>/dev/null || echo 0)" -gt 1000000 ]; then
  echo "android.jar already present at $DEST"
  exit 0
fi
echo "Downloading android.jar (API 34 public stubs) -> $DEST"
curl -sSL --retry 3 --max-time 600 \
  -H "Accept: application/vnd.github.raw" \
  -o "$DEST" \
  "https://api.github.com/repos/Sable/android-platforms/contents/android-34/android.jar"
python3 - "$DEST" <<'PY'
import sys, zipfile
p = sys.argv[1]
z = zipfile.ZipFile(p)
need = ["android/media/MediaMuxer.class", "android/media/MediaCodec.class", "android/opengl/GLES20.class"]
missing = [n for n in need if n not in z.namelist()]
if missing:
    sys.exit("android.jar is incomplete, missing: %s" % ", ".join(missing))
print("android.jar OK (%d entries)" % len(z.namelist()))
PY
