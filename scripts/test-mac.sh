#!/bin/bash
# Mac unit tests: protocol catalogue, pairing vectors, framing, trust storage.
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/mac-env.sh
swift test --package-path macos ${SWIFT_FLAGS[@]+"${SWIFT_FLAGS[@]}"} "$@"
