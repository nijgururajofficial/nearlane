#!/bin/bash
# Usage: scripts/install-android.sh [path to an APK]
# Installs Nearlane on a phone connected by USB. Without a path, it builds the app first.
set -euo pipefail
here="$PWD"
cd "$(dirname "$0")/.."
source scripts/android-env.sh

stop() { echo "$1" >&2; exit 1; }
adb="$(command -v adb || true)"
[[ -n "$adb" ]] || adb="${ANDROID_HOME:-}/platform-tools/adb"
[[ -x "$adb" ]] || stop "adb is missing. Install it with: brew install --cask android-platform-tools
Or copy the APK to the phone and open it there. That needs no cable."

apk="${1:-}"
[[ -z "$apk" || "$apk" == /* ]] || apk="$here/$apk"
[[ -z "$apk" || -f "$apk" ]] || stop "There is no file at $apk"

case "$("$adb" -d get-state 2>&1 || true)" in
  device) ;;
  *unauthorized*) stop "Unlock the phone and allow USB debugging, then run this again." ;;
  *"more than one"*) stop "More than one phone is connected. Leave only one plugged in." ;;
  *) stop "No phone found. Turn on USB debugging in the phone's Developer options, and use a cable that carries data." ;;
esac

if [[ -z "$apk" ]]; then
  (cd android && ./gradlew :app:assembleDebug)
  apk=android/app/build/outputs/apk/debug/app-debug.apk
fi
if ! out="$("$adb" -d install -r "$apk" 2>&1)"; then
  echo "$out" >&2
  case "$out" in
    *UPDATE_INCOMPATIBLE*) stop "The Nearlane on the phone was signed with another key, so Android won't replace it. Unpair and uninstall it there first, then run this again." ;;
    *USER_RESTRICTED*) stop "The phone blocks installing over USB. On Xiaomi phones, turn on Install via USB in Developer options." ;;
    *) exit 1 ;;
  esac
fi
echo "Installed. Open Nearlane on the phone and scan the code from your Mac."
