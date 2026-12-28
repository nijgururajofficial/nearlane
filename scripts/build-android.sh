#!/bin/bash
# Builds the debug APK and runs the plain unit tests.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/android-env.sh
cd android && ./gradlew :core:test :app:assembleDebug "$@"
