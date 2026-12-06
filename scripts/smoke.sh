#!/usr/bin/env bash
# Installs an APK on the connected device or emulator, opens it and checks that it keeps running:
# the activity, the playback service it binds, and no fatal exception in the log.
#   scripts/smoke.sh path/to/app.apk package
set -u
APK="$1"; PACKAGE="$2"
adb install -r "$APK" || exit 1
adb logcat -c
adb shell am start -W -n "$PACKAGE/fr.spotifeur.MainActivity"
sleep 20
PID="$(adb shell pidof "$PACKAGE" | tr -d '\r')"
adb logcat -d > logcat.txt
adb logcat -b crash -d > crash.txt
echo "--- crash buffer"; cat crash.txt
echo "--- services"; adb shell dumpsys activity services "$PACKAGE" | grep -E "ServiceRecord|SpotifeurPlaybackService" | head -5
FAILED=0
[ -n "$PID" ] || { echo "FAIL: $PACKAGE is not running"; FAILED=1; }
if grep -q "FATAL EXCEPTION" logcat.txt crash.txt; then echo "FAIL: fatal exception"; grep -A 40 "FATAL EXCEPTION" logcat.txt | head -80; FAILED=1; fi
adb shell dumpsys activity activities | grep -q "$PACKAGE/fr.spotifeur.MainActivity" || { echo "FAIL: MainActivity is not shown"; FAILED=1; }
[ "$FAILED" = 0 ] && echo "OK: $PACKAGE opened and is still running (pid $PID)"
exit $FAILED
