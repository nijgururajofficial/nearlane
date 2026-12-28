# Sourced by the other scripts. Lets the Mac app build with only the command line tools installed.
# With full Xcode selected, none of this applies.
SWIFT_FLAGS=()
_dev="$(xcode-select -p)"
if [[ "$_dev" == */CommandLineTools ]]; then
  # The macOS 27 SDK's SwiftUI macros ship only with Xcode, so fall back to the 26 SDK.
  [[ -z "${SDKROOT:-}" && -d "$_dev/SDKs/MacOSX26.sdk" ]] && export SDKROOT="$_dev/SDKs/MacOSX26.sdk"
  SWIFT_FLAGS+=(-Xswiftc -plugin-path -Xswiftc "$_dev/usr/lib/swift/host/plugins/testing")
fi
