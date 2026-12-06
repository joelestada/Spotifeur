#!/usr/bin/env bash
# Starts Android Auto's Desktop Head Unit against the phone connected with adb.
#
#   scripts/dhu.sh            start the head unit
#   scripts/dhu.sh --cold     force-stop Spotifeur first: the service starts before any screen
#   scripts/dhu.sh --clear    also clear its data: no session, the root asks to sign in on the phone
#
# On the phone first: Android Auto settings → tap the version ten times → ⋮ → Developer settings →
# Unknown sources on; then ⋮ → Start head unit server.
# PACKAGE defaults to fr.spotifeur.auto, the application ID of the CI builds.
set -euo pipefail

PACKAGE="${PACKAGE:-fr.spotifeur.auto}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
DHU="$SDK/extras/google/auto/desktop-head-unit"

command -v adb > /dev/null || { echo "adb is missing: install the Android SDK platform tools." >&2; exit 1; }
[ -x "$DHU" ] || { echo "The Desktop Head Unit is missing: SDK Manager → SDK Tools → Android Auto Desktop Head Unit Emulator." >&2; exit 1; }

case "${1:-}" in
    --cold) adb shell am force-stop "$PACKAGE" ;;
    --clear) adb shell am force-stop "$PACKAGE"; adb shell pm clear "$PACKAGE" ;;
    "") ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
esac

adb forward tcp:5277 tcp:5277
echo "Logs: adb logcat -s SpotifeurAuto SpotifeurTiming"
exec "$DHU"
