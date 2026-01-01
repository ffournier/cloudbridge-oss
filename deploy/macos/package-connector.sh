#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# Package the CloudBridge macOS connector for self-hosters WITHOUT a paid Apple Developer ID.
#
#   deploy/macos/package-connector.sh [OUT_DIR]
#
# Builds a release binary, assembles "CloudBridge Connector.app", signs it AD-HOC (`codesign --sign -`: no
# certificate, no Keychain access, no notarization), and writes a zip plus its SHA-256 to OUT_DIR
# (default: <repo>/dist/connector). It never installs, launches or replaces anything: no LaunchAgent, no copy to
# /Applications, and it refuses to write into the directory of an installed connector.
# Installation and the Gatekeeper steps for an unnotarized app: docs/install/macos-connector.md.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="${1:-$ROOT/dist/connector}"
mkdir -p "$OUT"
OUT="$(cd "$OUT" && pwd)"
case "$OUT" in
  "$HOME/Library/Developer/CloudBridge"|"/Applications"|"/Applications/"*|"$HOME/Applications"*)
    echo "refusing to write into $OUT (an installed connector may live there)" >&2; exit 2 ;;
esac
SCRATCH="${CLOUDBRIDGE_SCRATCH:-$OUT/.build}"

# Keep in step with bridge/scripts/build-connector-app.sh (the reference deployment's local build).
VERSION="$(sed -n 's/.*CFBundleShortVersionString<\/key><string>\([^<]*\)<.*/\1/p' "$ROOT/bridge/scripts/build-connector-app.sh")"
BUILD="$(sed -n 's/.*CFBundleVersion<\/key><string>\([^<]*\)<.*/\1/p' "$ROOT/bridge/scripts/build-connector-app.sh")"
[ -n "$VERSION" ] && [ -n "$BUILD" ] || { echo "cannot read the connector version" >&2; exit 2; }
ARCH="$(uname -m)"

swift build -c release --package-path "$ROOT/bridge" --product cloudbridge-connector --scratch-path "$SCRATCH"

STAGE="$OUT/stage"
APP="$STAGE/CloudBridge Connector.app"
rm -rf "$STAGE"
mkdir -p "$APP/Contents/MacOS"
cp "$SCRATCH/release/cloudbridge-connector" "$APP/Contents/MacOS/cloudbridge-connector"
cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>app.cloudbridge.connector</string>
  <key>CFBundleName</key><string>CloudBridge Connector</string>
  <key>CFBundleExecutable</key><string>cloudbridge-connector</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleVersion</key><string>$BUILD</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>LSUIElement</key><true/>
  <key>NSPhotoLibraryUsageDescription</key><string>CloudBridge Connector indexes your Photos library so your paired Android device can browse it, and fetches originals you open.</string>
  <key>NSPhotoLibraryAddUsageDescription</key><string>CloudBridge Connector imports photos and videos backed up from your Android device.</string>
  <key>NSLocalNetworkUsageDescription</key><string>CloudBridge Connector connects to your CloudBridge hub on your private network.</string>
</dict></plist>
PLIST

# Ad-hoc signature: valid code signature (required on Apple silicon), bound to this exact binary. No identity.
codesign --force --sign - --identifier app.cloudbridge.connector --timestamp=none "$APP"
codesign --verify --strict --verbose=2 "$APP"

ZIP="$OUT/CloudBridge-Connector-$VERSION-macos-$ARCH-adhoc.zip"
rm -f "$ZIP" "$ZIP.sha256"
ditto -c -k --sequesterRsrc --keepParent "$APP" "$ZIP"
(cd "$OUT" && shasum -a 256 "$(basename "$ZIP")" > "$(basename "$ZIP").sha256")
rm -rf "$STAGE"
echo "packaged: $ZIP"
cat "$ZIP.sha256"
echo "Ad-hoc signed and not notarized: see docs/install/macos-connector.md for the Gatekeeper steps."
