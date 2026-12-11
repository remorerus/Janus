#!/usr/bin/env bash
set -Eeuo pipefail

mkdir -p ci-diagnostics

capture_diagnostics() {
  result=$?
  trap - EXIT
  set +e
  mkdir -p ci-diagnostics/logs ci-diagnostics/reports

  adb logcat -b all -d -v threadtime > ci-diagnostics/logs/emulator-logcat.txt 2>&1
  adb shell getprop > ci-diagnostics/logs/emulator-getprop.txt 2>&1
  adb shell dumpsys activity processes > ci-diagnostics/logs/activity-processes.txt 2>&1
  adb shell dumpsys activity providers > ci-diagnostics/logs/activity-providers.txt 2>&1
  adb shell dumpsys package com.ymid.wakeonlan > ci-diagnostics/logs/janus-package.txt 2>&1
  adb shell dumpsys dropbox --print data_app_crash > ci-diagnostics/logs/dropbox-app-crashes.txt 2>&1

  if [[ -d bridge-lab/build/outputs/androidTest-results ]]; then
    cp -R bridge-lab/build/outputs/androidTest-results/. ci-diagnostics/reports/
  fi
  if [[ -d bridge-lab/build/reports/androidTests ]]; then
    cp -R bridge-lab/build/reports/androidTests ci-diagnostics/reports/
  fi

  printf 'instrumentation_exit_code=%s\\n' "$result" > ci-diagnostics/exit-status.txt
  exit "$result"
}
trap capture_diagnostics EXIT

adb install -r app/build/outputs/apk/debug/app-debug.apk

# Bridge Lab's provider test starts Janus on demand through DeviceMirrorProvider.
# Do not launch Janus's UI here: JanusApplication also starts the unrelated
# VoiceBridgeRecoveryService, whose FGS startup can crash the main process on
# this emulator image and contaminate the provider lifecycle test.
# Prevent the boot receiver from independently starting that voice service.
adb shell pm disable-user --user 0 com.ymid.wakeonlan/.receivers.BootCompletedReceiver || true
adb shell am force-stop com.ymid.wakeonlan || true

chmod +x ./gradlew
./gradlew --no-daemon --stacktrace :bridge-lab:connectedDebugAndroidTest 2>&1 | tee ci-diagnostics/connected-android-test.log
