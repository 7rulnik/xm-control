#!/bin/sh
# Builds "XM Control.app" in macos/build. Usage: ./build.sh [--install]
#   SIGN_IDENTITY="Developer ID Application: …" ./build.sh   to sign with a real identity (default: ad-hoc)
set -eu
here="$(cd "$(dirname "$0")" && pwd -P)"
cd "$here"

swift build -c release --product XMControl
bin="$(swift build -c release --product XMControl --show-bin-path)"

app="$here/build/XM Control.app"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin/XMControl" "$app/Contents/MacOS/XMControl"
cp Info.plist "$app/Contents/Info.plist"
# App icon: Icon Composer document (open AppIcon.icon in Icon Composer to edit). actool renders it
# to Assets.car for current macOS and AppIcon.icns for older systems.
xcrun actool "$here/AppIcon.icon" --compile "$app/Contents/Resources" --platform macosx \
  --minimum-deployment-target 15.0 --app-icon AppIcon \
  --output-partial-info-plist "$here/build/AppIcon-partial.plist" --errors >/dev/null
codesign --force --sign "${SIGN_IDENTITY:--}" "$app"
echo "Built $app"

if [ "${1:-}" = "--install" ]; then
  pkill -x XMControl 2>/dev/null || true
  rm -rf "/Applications/XM Control.app"
  cp -R "$app" /Applications/
  echo "Installed /Applications/XM Control.app"
fi
