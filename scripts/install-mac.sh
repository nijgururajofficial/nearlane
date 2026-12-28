#!/bin/bash
# Usage: scripts/install-mac.sh [--no-open]
# Builds Nearlane on this Mac, puts it in Applications and opens it. Run it again after `git pull` to update.
# Needs no administrator password, and leaves macOS's own protections as they are.
set -euo pipefail
cd "$(dirname "$0")/.."

stop() { echo "$1" >&2; exit 1; }
[[ "$(uname)" == Darwin ]] || stop "Nearlane for Mac needs a Mac."
version="$(sw_vers -productVersion)"
IFS=. read -r major minor _ <<< "$version.0"
(( major > 15 || (major == 15 && minor >= 6) )) || stop "Building Nearlane needs macOS 15.6 or later. This Mac has $version."
xcode-select -p >/dev/null 2>&1 || stop "Apple's command line tools are missing. Install them with: xcode-select --install
Then run this again."
sdk="$(xcrun --sdk macosx --show-sdk-version)"
(( ${sdk%%.*} >= 26 )) || stop "Apple's developer tools on this Mac are too old. Update them in System Settings, General, Software Update, then run this again."

folder="${NEARLANE_APPS:-/Applications}"
# Some accounts can't change the shared Applications folder. Their own one works just as well.
[[ -n "${NEARLANE_APPS:-}" || -w "$folder" ]] || folder="$HOME/Applications"
mkdir -p "$folder"
app="$folder/Nearlane.app"

echo "Building Nearlane. The first time takes a few minutes."
scripts/build-mac.sh release
built=macos/build/Nearlane.app
codesign --verify --deep --strict "$built"

# Copied next to the old one first, so a failed copy never leaves you without the app.
new="$folder/.Nearlane-new.app"
trap 'rm -rf "$new"' EXIT
rm -rf "$new"
ditto "$built" "$new"

running() { pgrep -f "^$app/Contents/MacOS/Nearlane\$" || true; }
pid="$(running)"
if [[ -n "$pid" ]]; then
  echo "Closing the running Nearlane."
  osascript -l JavaScript -e "ObjC.import('AppKit'); \$.NSRunningApplication.runningApplicationWithProcessIdentifier($pid).terminate" >/dev/null
  for _ in {1..20}; do [[ -z "$(running)" ]] && break; sleep 0.5; done
  [[ -z "$(running)" ]] || stop "Nearlane didn't close. Quit it from the menu bar, then run this again. Nothing was changed."
fi
rm -rf "$app"
mv "$new" "$app"
echo "Installed $app"

[[ "${1:-}" == --no-open ]] && exit
if pgrep -qf "/Nearlane.app/Contents/MacOS/Nearlane\$"; then
  echo "Another copy of Nearlane is running. Quit it, then open this one."
else
  open "$app"
  echo "Nearlane is open. Choose Pair a Phone to connect your Android phone."
fi
