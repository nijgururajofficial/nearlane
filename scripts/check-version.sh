#!/bin/bash
# Usage: scripts/check-version.sh [version]
# Checks that every place with the version agrees. With a version, as for a release, the changelog also needs its date.
set -euo pipefail
cd "$(dirname "$0")/.."
android="$(sed -n 's/^ *versionName = "\(.*\)"$/\1/p' android/app/build.gradle.kts)"
version="${1:-$android}"
# macOS takes only numbers here, so 0.2.0-beta.1 is 0.2.0 on the Mac.
mac="$(sed -n 's/.*<key>CFBundleShortVersionString<\/key><string>\(.*\)<\/string>.*/\1/p' macos/Resources/Info.plist)"
failed=0
wrong() { echo "$1" >&2; failed=1; }
[[ "$android" == "$version" ]] || wrong "android/app/build.gradle.kts says ${android:-nothing}, not $version"
[[ "$mac" == "${version%%-*}" ]] || wrong "macos/Resources/Info.plist says ${mac:-nothing}, not ${version%%-*}"
grep -qF "This page describes version $version." site/privacy.html || wrong "The last line of site/privacy.html doesn't say $version"
heading="$(grep -F "## $version (" CHANGELOG.md || true)"
[[ -n "$heading" ]] || wrong "CHANGELOG.md has no heading for $version"
if [[ -n "${1:-}" && ! "$heading" =~ \([0-9]{4}-[0-9]{2}-[0-9]{2}\)$ ]]; then wrong "CHANGELOG.md has no date for $version, such as ## $version (2027-01-31)"; fi
exit "$failed"
