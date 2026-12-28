#!/bin/bash
# Usage: scripts/build-mac.sh [debug|release]
# Release makes macos/build/Nearlane.app. Debug makes "Nearlane Dev.app" with its own identity, settings and
# notification permission, so the two can run side by side.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/mac-env.sh
config="${1:-release}"
identity="${CODESIGN_IDENTITY:--}"
id=app.nearlane.mac
[[ "$config" == debug ]] && id=app.nearlane.mac.dev
# The phone as a webcam in other apps needs a system extension, which macOS only runs from a properly signed app.
# NEARLANE_PROFILE is that app's provisioning profile. See docs/signing.md. Without it, the app is built without the webcam.
if [[ -n "${NEARLANE_PROFILE:-}" ]]; then
  [[ "$identity" != - ]] || { echo "Set CODESIGN_IDENTITY as well as NEARLANE_PROFILE. See docs/signing.md." >&2; exit 1; }
  work="$(mktemp -d)"
  trap 'rm -rf "$work"' EXIT
  security cms -D -i "$NEARLANE_PROFILE" -o "$work/profile.plist"
  team="$(plutil -extract TeamIdentifier.0 raw "$work/profile.plist")"
  allowed="$(/usr/libexec/PlistBuddy -c "Print :Entitlements:com.apple.application-identifier" "$work/profile.plist")"
  [[ "$allowed" == "$team.$id" ]] || { echo "This profile is for $allowed, but this app is $team.$id." >&2; exit 1; }
  /usr/libexec/PlistBuddy -c "Print :Entitlements:com.apple.developer.system-extension.install" "$work/profile.plist" >/dev/null 2>&1 \
    || { echo "This profile doesn't include System Extension. Turn it on for the App ID, then make the profile again." >&2; exit 1; }
fi
swift build --package-path macos -c "$config" --product Nearlane
bin="$(swift build --package-path macos -c "$config" --show-bin-path)"
name=Nearlane
[[ "$config" == debug ]] && name="Nearlane Dev"
app="macos/build/$name.app"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS"
cp "$bin/Nearlane" "$app/Contents/MacOS/Nearlane"
cp macos/Resources/Info.plist "$app/Contents/Info.plist"
mkdir -p "$app/Contents/Resources"
cp -R site "$app/Contents/Resources/site"
# Goes up with every commit, so macOS can tell which of two builds is newer.
plutil -replace CFBundleVersion -string "$(git rev-list --count HEAD 2>/dev/null || echo 1)" "$app/Contents/Info.plist"
if [[ "$config" == debug ]]; then
  plutil -replace CFBundleIdentifier -string "$id" "$app/Contents/Info.plist"
  plutil -replace CFBundleName -string "$name" "$app/Contents/Info.plist"
fi
# Ad hoc by default. Set CODESIGN_IDENTITY to a real certificate to stop Keychain prompts after each rebuild.
options=()
# Apple's check wants a time from its server, which needs a real certificate and the internet.
[[ "$identity" == - ]] || options=(--timestamp)
if [[ -n "${NEARLANE_PROFILE:-}" ]]; then
  swift build --package-path macos -c "$config" --product NearlaneCameraExtension
  extension="$app/Contents/Library/SystemExtensions/$id.camera.systemextension"
  mkdir -p "$extension/Contents/MacOS"
  cp "$bin/NearlaneCameraExtension" "$extension/Contents/MacOS/$id.camera"
  cp macos/Resources/Camera-Info.plist "$extension/Contents/Info.plist"
  plutil -replace CFBundleIdentifier -string "$id.camera" "$extension/Contents/Info.plist"
  plutil -replace CFBundleExecutable -string "$id.camera" "$extension/Contents/Info.plist"
  plutil -replace CFBundleShortVersionString -string "$(plutil -extract CFBundleShortVersionString raw "$app/Contents/Info.plist")" "$extension/Contents/Info.plist"
  # New for every build, because macOS keeps the old camera while this stays the same.
  plutil -replace CFBundleVersion -string "$(date -u +%Y%m%d.%H%M%S)" "$extension/Contents/Info.plist"
  plutil -replace CMIOExtension -json "{\"CMIOExtensionMachServiceName\": \"$team.$id.camera\"}" "$extension/Contents/Info.plist"

  # The service name above has to start with one of the extension's groups.
  plutil -create xml1 "$work/camera.plist"
  plutil -insert 'com\.apple\.security\.app-sandbox' -bool true "$work/camera.plist"
  plutil -insert 'com\.apple\.security\.application-groups' -json "[\"$team.$id\"]" "$work/camera.plist"
  plutil -create xml1 "$work/app.plist"
  plutil -insert 'com\.apple\.application-identifier' -string "$team.$id" "$work/app.plist"
  plutil -insert 'com\.apple\.developer\.team-identifier' -string "$team" "$work/app.plist"
  plutil -insert 'com\.apple\.developer\.system-extension\.install' -bool true "$work/app.plist"
  plutil -insert 'com\.apple\.security\.device\.camera' -bool true "$work/app.plist"
  cp "$NEARLANE_PROFILE" "$app/Contents/embedded.provisionprofile"
  codesign --force --options runtime --timestamp --entitlements "$work/camera.plist" --sign "$identity" "$extension"
  options+=(--entitlements "$work/app.plist")
fi
codesign --force --options runtime ${options[@]+"${options[@]}"} --sign "$identity" "$app"
echo "Built $app"
