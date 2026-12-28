#!/bin/bash
# Runs the Android connection code against the real Mac host over TLS on this machine:
# pairing, echo both ways, reconnect after restarts, and unpairing from each side.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/mac-env.sh
source scripts/android-env.sh
swift build --package-path macos --product NearlaneTestHost
NEARLANE_TEST_HOST="$(swift build --package-path macos --show-bin-path)/NearlaneTestHost"
export NEARLANE_TEST_HOST
cd android && ./gradlew :core:test --tests '*InteropTest' --tests '*ReconnectTest' "$@"
