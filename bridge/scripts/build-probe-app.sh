#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# Builds cloudbridge-probe and wraps it in CloudBridgeProbe.app with an Info.plist that carries the
# Photos usage description, so macOS shows a TCC prompt attributed to CloudBridge. Ad-hoc signed (local use only).
# Runs on the Mac.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="${CLOUDBRIDGE_BUILD_DIR:-$HOME/Library/Developer/CloudBridge}"
swift build -c release --product cloudbridge-probe --scratch-path "$OUT/.build"
APP="$OUT/CloudBridgeProbe.app"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS"
cp "$OUT/.build/release/cloudbridge-probe" "$APP/Contents/MacOS/cloudbridge-probe"
cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>app.cloudbridge.probe</string>
  <key>CFBundleName</key><string>CloudBridge Probe</string>
  <key>CFBundleExecutable</key><string>cloudbridge-probe</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>0.0.1</string>
  <key>CFBundleVersion</key><string>1</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>LSUIElement</key><true/>
  <key>NSPhotoLibraryUsageDescription</key><string>CloudBridge reads your Photos library to show it on your Android device and imports photos you back up from Android.</string>
  <key>NSPhotoLibraryAddUsageDescription</key><string>CloudBridge imports photos you back up from your Android device.</string>
</dict></plist>
PLIST
SIGN_ID="${CLOUDBRIDGE_SIGN_ID:-CloudBridge Local Signing}"
if security find-identity -p codesigning | grep -q "\"$SIGN_ID\""; then
  codesign --force --sign "$SIGN_ID" --identifier app.cloudbridge.probe --timestamp=none "$APP"
else
  codesign --force --sign - --identifier app.cloudbridge.probe --timestamp=none "$APP"
fi
echo "Built $APP"
