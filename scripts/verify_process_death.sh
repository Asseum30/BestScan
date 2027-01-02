#!/usr/bin/env bash
set -euo pipefail

# External OS process-termination verification driver for disposable Android emulators ONLY.
# NEVER run this script against a personal phone containing user documents (it executes `pm clear`).

PKG="com.bestscan.app"
TEST_PKG="com.bestscan.app.test"
RUNNER="androidx.test.runner.AndroidJUnitRunner"
CLASS="com.bestscan.app.data.StudioProcessDeathDriverAndroidTest"

echo "==> [Process-Death Driver] Verifying target device is an emulator..."
IS_EMU="$(adb shell getprop ro.kernel.qemu | tr -d '\r\n')"
if [ "$IS_EMU" != "1" ]; then
  echo "ERROR: Refusing to run process-death driver on a non-emulator device (ro.kernel.qemu='$IS_EMU')."
  exit 1
fi

echo "==> [Process-Death Driver] Installing debug and instrumentation APKs on disposable emulator..."
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

echo "==> [Process-Death Driver] Clearing disposable emulator app state..."
adb shell pm clear "$PKG"

echo "==> [Process-Death Driver] Phase 1: Stage and auto-persist Studio draft (no manual flush)..."
OUT1="$(adb shell am instrument -w -e external_process_death_driver true -e class "${CLASS}#phase1_stageDurableDraftWithoutManualFlush" "${TEST_PKG}/${RUNNER}")"
echo "$OUT1"
echo "$OUT1" | grep -q "OK (1 test)"

get_app_pid() {
  local pid=""
  pid="$(adb shell pidof "$PKG" 2>/dev/null | tr -d '\r\n' || true)"
  if [ -z "$pid" ]; then
    pid="$(adb shell ps -A 2>/dev/null | awk -v p="$PKG" '$NF == p {print $2; exit}' | tr -d '\r\n' || true)"
  fi
  if [ -z "$pid" ]; then
    pid="$(adb shell ps 2>/dev/null | awk -v p="$PKG" '$NF == p {print $2; exit}' | tr -d '\r\n' || true)"
  fi
  echo "$pid"
}

echo "==> [Process-Death Driver] Launching live MainActivity and terminating OS process externally..."
adb shell am start -W -n "${PKG}/.MainActivity"
sleep 3
PID_BEFORE="$(get_app_pid)"
echo "==> [Process-Death Driver] Live app PID before kill: ${PID_BEFORE:-unknown}"
if [ -z "$PID_BEFORE" ]; then
  echo "ERROR: App process did not stay alive before external kill."
  exit 1
fi

# Genuine external OS process termination (SIGKILL via ActivityManager force-stop)
adb shell am force-stop "$PKG"
sleep 2

PID_AFTER="$(get_app_pid)"
if [ -n "$PID_AFTER" ]; then
  echo "ERROR: App process was still alive after force-stop (PID=$PID_AFTER)."
  exit 1
fi
echo "==> [Process-Death Driver] Confirmed app OS process terminated cleanly."

echo "==> [Process-Death Driver] Phase 2: Cold-start in brand-new OS process and verify recovery + commit..."
OUT2="$(adb shell am instrument -w -e external_process_death_driver true -e class "${CLASS}#phase2_verifyRecoveredInFreshProcessAndCommit" "${TEST_PKG}/${RUNNER}")"
echo "$OUT2"
echo "$OUT2" | grep -q "OK (1 test)"

echo "==> [Process-Death Driver] Cleaning disposable emulator state..."
adb shell pm clear "$PKG"
adb uninstall "$TEST_PKG" >/dev/null 2>&1 || true
adb uninstall "$PKG" >/dev/null 2>&1 || true
echo "==> [Process-Death Driver] PASSED: Genuine external OS process kill + cold-start Studio draft recovery verified!"
