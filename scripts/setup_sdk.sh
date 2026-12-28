#!/usr/bin/env bash
# Restores the Android SDK toolchain in this sandbox (recycled between sessions).
# Mirrors what CI (.github/workflows/main.yml) uses: NDK 28.2.13676358 + CMake 3.22.1,
# platform-tools; platforms/build-tools are auto-fetched by AGP once licenses are accepted.
set -euo pipefail
SDK=/home/z/android-sdk
mkdir -p "$SDK/cmdline-tools"
cd /tmp
ZIP=commandlinetools-linux-11076708_latest.zip
if [ ! -f "$ZIP" ]; then
  curl -fsSL -o "$ZIP" "https://dl.google.com/android/repository/$ZIP" \
    || curl -fsSL -o "$ZIP" "https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip"
fi
if [ ! -d "$SDK/cmdline-tools/latest/bin" ]; then
  unzip -q -o "$ZIP" -d "$SDK/cmdline-tools"
  [ -d "$SDK/cmdline-tools/cmdline-tools" ] && mv "$SDK/cmdline-tools/cmdline-tools" "$SDK/cmdline-tools/latest"
fi
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
"$SDKMANAGER" --install "platform-tools" "ndk;28.2.13676358" "cmake;3.22.1"
echo "=== SDK READY ==="
ls "$SDK"
