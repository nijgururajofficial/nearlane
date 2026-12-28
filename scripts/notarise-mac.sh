#!/bin/bash
# Has Apple check the signed macos/build/Nearlane.app, which macOS wants before it runs the app or its webcam. See docs/signing.md.
# Your Apple login stays in the Keychain, under the name in NOTARY_PROFILE ("nearlane" unless set).
set -euo pipefail
cd "$(dirname "$0")/.."
app=macos/build/Nearlane.app
codesign --verify --deep --strict "$app"
# Apple refuses anything else, but only says so after the upload.
signature="$(codesign -dvv "$app" 2>&1)"
[[ "$signature" == *"Authority=Developer ID Application"* && "$signature" == *"Timestamp="* ]] || { echo "This app isn't signed with a Developer ID Application certificate. Build it again as in docs/signing.md." >&2; exit 1; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
ditto -c -k --keepParent "$app" "$work/Nearlane.zip"
xcrun notarytool submit "$work/Nearlane.zip" --keychain-profile "${NOTARY_PROFILE:-nearlane}" --wait | tee "$work/result.txt"
grep -q "status: Accepted" "$work/result.txt" || { echo "Apple didn't accept it. See why with: xcrun notarytool log <id> --keychain-profile ${NOTARY_PROFILE:-nearlane}" >&2; exit 1; }
xcrun stapler staple "$app"
spctl --assess --type execute --verbose "$app"
echo "Ready. Move $app to your Applications folder and open it from there."
