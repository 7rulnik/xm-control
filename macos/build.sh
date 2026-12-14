#!/bin/sh
# Builds "XM Control.app" in macos/build. Usage: ./build.sh [--install]
#   SIGN_IDENTITY="Developer ID Application: …" ./build.sh   to sign with a real identity (default: ad-hoc)
set -eu
cd "$(dirname "$0")"

swift build -c release --product XMControl
bin="$(swift build -c release --product XMControl --show-bin-path)"

app="build/XM Control.app"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin/XMControl" "$app/Contents/MacOS/XMControl"
cp Info.plist "$app/Contents/Info.plist"
codesign --force --sign "${SIGN_IDENTITY:--}" "$app"
echo "Built $app"

if [ "${1:-}" = "--install" ]; then
  pkill -x XMControl 2>/dev/null || true
  rm -rf "/Applications/XM Control.app"
  cp -R "$app" /Applications/
  echo "Installed /Applications/XM Control.app"
fi
