#!/usr/bin/env bash
# Runs the Android engine checks on a booted x86_64 emulator.
# Expects /tmp/checks/{old,old-test,new,new-test}.apk and the check server on :8000.
set -uo pipefail
PKG=io.github.giddyargusfish.hydrang
RUNNER=$PKG.test/androidx.test.runner.AndroidJUnitRunner
APKS=/tmp/checks
status=0

run() { # label, class or class#method
  echo "::group::$1"
  out=$(adb shell am instrument -w -r -e class "$PKG.$2" "$RUNNER" 2>&1)
  echo "$out"
  echo "::endgroup::"
  if echo "$out" | grep -qE '^OK \(' ; then
    echo "PASS $1" >> "$APKS/summary.txt"
  else
    echo "FAIL $1" >> "$APKS/summary.txt"
    # Readable without job logs: the first 1500 characters of the output, as an annotation.
    msg=$(echo "$out" | grep -vE '^INSTRUMENTATION_(STATUS|RESULT|CODE)' | head -c 1500 | sed ':a;N;$!ba;s/%/%25/g;s/\r//g;s/\n/%0A/g')
    echo "::error title=$1::$msg"
    status=1
  fi
}

install() { adb install -r -t -g "$1" || exit 1; }

: > "$APKS/summary.txt"
adb logcat -c
# 1. Upgrade: a half-finished download made by 0.5.0 resumes on the new build.
install "$APKS/old.apk"; install "$APKS/old-test.apk"
run "0.5.0: leave a half-finished download" "UpgradeChecksTest#writeHalf"
install "$APKS/new.apk"; install "$APKS/new-test.apk"
run "upgrade: half-finished 0.5.0 download resumes" "UpgradeChecksTest#resume"
# 2. Engine matrix, one method at a time so one crash does not hide the rest.
for t in sixteenConnections ceiling256 pauseAndResume expiredLinkTakesNewAddress \
  serverWithoutRanges cancelWhileQueued survivesEngineRestart; do
  run "$t" "EngineChecksTest#$t"
done
# 3. App-level: forced idle and network drop.
run "idle and network switch" "BackgroundChecksTest#idleAndNetworkSwitch"

adb logcat -d -s CHECK:I AndroidRuntime:E | tee "$APKS/checks.log"
cat "$APKS/summary.txt"
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  { echo "### Emulator checks"; sed 's/^/- /' "$APKS/summary.txt"; grep CHECK "$APKS/checks.log" | sed 's/^/    /'; } >> "$GITHUB_STEP_SUMMARY"
fi
exit $status
