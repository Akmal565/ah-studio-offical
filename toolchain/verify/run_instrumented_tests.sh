#!/usr/bin/env bash
# Run the connected suite in ONE shell. reactivecircus/android-emulator-runner splits a
# multi-line `script:` value into separate `sh -c` invocations, so a trap or a status variable
# in the YAML block cannot survive from one line to the next. This file is invoked as one
# `bash ...` command by the workflow and keeps Gradle's status and diagnostics together.
set -euo pipefail

APP_ID="${APP_ID:-com.aistudio.videostudio.hkmqzp}"
status=0

on_exit() {
  rc=$?
  trap - EXIT
  # Diagnostics are best-effort and must never replace the real Gradle result.
  set +e
  echo "$rc" > gradle-exit.txt
  mkdir -p device-diag
  # Capture crash evidence while the emulator action still owns a live device. The later
  # workflow diagnostics step runs after the action has torn the AVD down.
  timeout 120 adb logcat -d -v threadtime > logcat.txt 2>/dev/null
  timeout 120 adb logcat -b crash -d -v threadtime > device-diag/crash-buffer.txt 2>&1
  timeout 120 adb shell ls -l /data/tombstones > device-diag/tombstones.txt 2>&1
  timeout 120 adb shell "cat /data/tombstones/* 2>/dev/null" >> device-diag/tombstones.txt 2>&1
  timeout 120 adb shell dumpsys dropbox --print data_app_crash > device-diag/dropbox-crash.txt 2>&1
  timeout 120 adb shell dumpsys dropbox --print SYSTEM_TOMBSTONE >> device-diag/dropbox-crash.txt 2>&1
  wc -l logcat.txt
  timeout 120 adb exec-out "run-as $APP_ID cat files/look-verification.txt" > look-internal.txt 2> look-pull-status.txt
  timeout 120 adb shell "run-as $APP_ID ls -l files/" >> look-pull-status.txt 2>&1
  timeout 120 adb shell "ls -l /sdcard/Android/data/$APP_ID/files/" >> look-pull-status.txt 2>&1
  timeout 120 adb pull "/sdcard/Android/data/$APP_ID/files/look-verification.txt" look-verification.txt >> look-pull-status.txt 2>&1
  timeout 120 adb pull "/sdcard/Android/data/$APP_ID/files/captions_bench_report.txt" captions_bench_report.txt >> look-pull-status.txt 2>&1
  (wc -l captions_bench_report.txt || true)
  (grep -h "BENCH-SUMMARY" captions_bench_report.txt || true)
  if [ ! -s look-verification.txt ]; then
    timeout 120 adb shell "cat /sdcard/Android/data/$APP_ID/files/look-verification.txt" > look-verification.txt 2>> look-pull-status.txt
  fi
  wc -c look-verification.txt look-internal.txt >> look-pull-status.txt 2>&1
  if [ ! -s look-verification.txt ] && [ ! -s look-internal.txt ]; then
    if [ "$rc" -eq 0 ]; then
      echo "::error::the instrumented tests passed but the device report file is empty: the measurements were lost"
      rc=1
      echo "$rc" > gradle-exit.txt
    else
      echo "::warning::the device report file is empty and the instrumented run exited $rc"
    fi
  fi
  tail -c 8000 gradle-connected.log
  exit "$rc"
}
trap on_exit EXIT

adb shell "getprop ro.build.version.sdk; getprop ro.hardware.egl" || true
adb shell "mkdir -p /sdcard/Android/data/$APP_ID/files/models" || true
adb push bench-models/ggml-small-q5_1.bin "/sdcard/Android/data/$APP_ID/files/models/" || true
adb shell "ls -l /sdcard/Android/data/$APP_ID/files/models" || true
# Keep the whole run readable; export tests print measurements as they go.
adb logcat -G 64M || true
adb logcat -c || true

./gradlew :app:connectedDebugAndroidTest --stacktrace --continue > gradle-connected.log 2>&1 || status=$?
exit "$status"
