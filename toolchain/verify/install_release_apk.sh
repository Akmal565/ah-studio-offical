#!/usr/bin/env bash
# Run against an isolated test emulator only. Does not launch or uninstall an existing app.
set -euo pipefail
apk="${1:?pass the APK file}"
package=com.aistudio.videostudio.hkmqzp
result="$(adb install -r "$apk" 2>&1)" || {
  echo "$result"
  message="$(printf '%s' "$result" | tr '\n\r' '  ' | sed 's/%/%25/g')"
  echo "::error::APK install failed: $message"
  exit 1
}
echo "$result"
if ! grep -q '^Success' <<< "$result"; then
  echo '::error::adb returned success without Android confirming installation'
  exit 1
fi
if ! adb shell pm path "$package" | grep -q '^package:'; then
  echo '::error::Android package manager did not find the installed application'
  exit 1
fi
echo 'Published release APK installed and registered on the emulator.'
