#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# Builds "CloudBridge Connector.app" (signed with the local identity, else ad-hoc; local use).
#
#   build-connector-app.sh [--instance NAME] [--install-login-item]
#
# --instance NAME        Build a SEPARATE app for a second connector instance (for example `beta` for the beta hub):
#                        "CloudBridge Connector (NAME).app", bundle id app.cloudbridge.connector.NAME, Info.plist key
#                        CBConnectorInstance=NAME (the binary then only ever runs that instance: own pairing, state
#                        directory ~/Library/Application Support/CloudBridge/instances/NAME/ and Keychain item), and
#                        LaunchAgent label app.cloudbridge.connector.NAME. The production app, its LaunchAgent and its
#                        state are never touched by an --instance build.
# --install-login-item   Install (or update) the per-user LaunchAgent for the app just built and make sure it is
#                        running. Runs only in the logged-in session; no listening port. If the new definition cannot
#                        be loaded, the previous one is restored and loaded again, so an installed connector is never
#                        left stopped.
set -euo pipefail
cd "$(dirname "$0")/.."

INSTANCE=""
INSTALL=0
while [ $# -gt 0 ]; do
  case "$1" in
    --instance) [ $# -ge 2 ] || { echo "error: --instance needs a name" >&2; exit 2; }; INSTANCE="$2"; shift 2 ;;
    --instance=*) INSTANCE="${1#--instance=}"; shift ;;
    --install-login-item) INSTALL=1; shift ;;
    *) echo "usage: $0 [--instance NAME] [--install-login-item]" >&2; exit 2 ;;
  esac
done
if [ -n "$INSTANCE" ]; then
  # Same rule as ConnectorInstance.isValid in BridgeCore.
  if ! [[ "$INSTANCE" =~ ^[a-z][a-z0-9-]{0,15}$ ]] || [ "$INSTANCE" = "default" ]; then
    echo "error: instance names are [a-z][a-z0-9-]{0,15} and not 'default'" >&2; exit 2
  fi
fi

VERSION="0.3.0"
BUILD_NUMBER="3"
OUT="${CLOUDBRIDGE_BUILD_DIR:-$HOME/Library/Developer/CloudBridge}"
if [ -n "$INSTANCE" ]; then
  APP_NAME="CloudBridge Connector ($INSTANCE)"
  BUNDLE_ID="app.cloudbridge.connector.$INSTANCE"
  LABEL="app.cloudbridge.connector.$INSTANCE"
  LOG_FILE="$HOME/Library/Logs/CloudBridge/connector-$INSTANCE.log"
  INSTANCE_PLIST="  <key>CBConnectorInstance</key><string>$INSTANCE</string>"
else
  APP_NAME="CloudBridge Connector"
  BUNDLE_ID="app.cloudbridge.connector"
  LABEL="app.cloudbridge.connector"
  LOG_FILE="$HOME/Library/Logs/CloudBridge/connector.log"
  INSTANCE_PLIST=""
fi
APP="$OUT/$APP_NAME.app"

swift build -c release --product cloudbridge-connector --scratch-path "$OUT/.build"
if [ -d "$APP" ]; then mv "$APP" "$OUT/.trash-$(date +%s)-$BUNDLE_ID.app"; fi
mkdir -p "$APP/Contents/MacOS"
cp "$OUT/.build/release/cloudbridge-connector" "$APP/Contents/MacOS/cloudbridge-connector"
cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>$BUNDLE_ID</string>
  <key>CFBundleName</key><string>$APP_NAME</string>
  <key>CFBundleExecutable</key><string>cloudbridge-connector</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleVersion</key><string>$BUILD_NUMBER</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>LSUIElement</key><true/>
$INSTANCE_PLIST
  <key>NSPhotoLibraryUsageDescription</key><string>CloudBridge Connector indexes your Photos library so your paired Android device can browse it, and fetches originals you open.</string>
  <key>NSPhotoLibraryAddUsageDescription</key><string>CloudBridge Connector imports photos and videos backed up from your Android device.</string>
  <key>NSCalendarsFullAccessUsageDescription</key><string>If you enable the Calendar module on this Mac, CloudBridge Connector reads your calendars so your paired Android device can show them. Nothing is changed.</string>
  <key>NSRemindersFullAccessUsageDescription</key><string>If you enable the Reminders module on this Mac, CloudBridge Connector reads your reminders so your paired Android device can show them. Nothing is changed.</string>
  <key>NSContactsUsageDescription</key><string>If you enable the Contacts module on this Mac, CloudBridge Connector reads your contacts so your paired Android device can show them. Nothing is changed.</string>
  <key>NSLocalNetworkUsageDescription</key><string>CloudBridge Connector connects to your CloudBridge hub on your private network.</string>
</dict></plist>
PLIST
plutil -lint "$APP/Contents/Info.plist" >/dev/null
# Stable local identity (created once in the login Keychain) so the Photos permission survives rebuilds.
SIGN_ID="${CLOUDBRIDGE_SIGN_ID:-CloudBridge Local Signing}"
if security find-identity -p codesigning | grep -q "\"$SIGN_ID\""; then
  codesign --force --sign "$SIGN_ID" --identifier "$BUNDLE_ID" --timestamp=none "$APP"
else
  echo "warning: '$SIGN_ID' not found; ad-hoc signing (Photos permission resets on every rebuild)" >&2
  codesign --force --sign - --identifier "$BUNDLE_ID" --timestamp=none "$APP"
fi
echo "Built $APP ($BUNDLE_ID ${INSTANCE:+instance $INSTANCE })"

[ "$INSTALL" = 1 ] || exit 0

# ---- LaunchAgent -------------------------------------------------------------------------------------------------
DOMAIN="gui/$(id -u)"
SERVICE="$DOMAIN/$LABEL"
AGENT="$HOME/Library/LaunchAgents/$LABEL.plist"
mkdir -p "$HOME/Library/LaunchAgents" "$HOME/Library/Logs/CloudBridge"
NEW_AGENT="$(mktemp "${TMPDIR:-/tmp}/cloudbridge-agent.XXXXXX")"
cat > "$NEW_AGENT" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key><array><string>$APP/Contents/MacOS/cloudbridge-connector</string><string>run</string></array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ThrottleInterval</key><integer>30</integer>
  <key>ProcessType</key><string>Background</string>
  <key>LimitLoadToSessionType</key><string>Aqua</string>
  <key>StandardErrorPath</key><string>$LOG_FILE</string>
  <key>StandardOutPath</key><string>$LOG_FILE</string>
</dict></plist>
PLIST
plutil -lint "$NEW_AGENT" >/dev/null

loaded() { launchctl print "$SERVICE" >/dev/null 2>&1; }

# bootout is asynchronous: bootstrapping again before the old job is gone fails with "Bootstrap failed: 5:
# Input/output error". Wait until launchd no longer knows the label.
wait_unloaded() {
  for _ in $(seq 1 50); do loaded || return 0; sleep 0.2; done
  return 1
}

bootstrap_with_retry() {  # $1 = plist
  for attempt in 1 2 3 4 5; do
    if launchctl bootstrap "$DOMAIN" "$1" 2>/dev/null; then return 0; fi
    # Already loaded (a racing KeepAlive restart or a previous attempt that did register): that is success.
    if loaded; then return 0; fi
    sleep "$attempt"
  done
  return 1
}

if loaded && [ -f "$AGENT" ] && cmp -s "$NEW_AGENT" "$AGENT"; then
  # Same definition: just restart the job on the freshly built binary. No unload, so it is never left stopped.
  rm -f "$NEW_AGENT"
  launchctl kickstart -k "$SERVICE"
  echo "Login item already installed; restarted $LABEL"
  exit 0
fi

BACKUP=""
if [ -f "$AGENT" ]; then BACKUP="$(mktemp "${TMPDIR:-/tmp}/cloudbridge-agent-prev.XXXXXX")"; cp -p "$AGENT" "$BACKUP"; fi
if loaded; then
  launchctl bootout "$SERVICE" 2>/dev/null || true
  if ! wait_unloaded; then
    echo "error: $LABEL did not unload; leaving the running job and its definition untouched" >&2
    rm -f "$NEW_AGENT" "$BACKUP"; exit 1
  fi
fi
mv "$NEW_AGENT" "$AGENT"
chmod 0644 "$AGENT"
if bootstrap_with_retry "$AGENT"; then
  launchctl kickstart "$SERVICE" >/dev/null 2>&1 || true
  rm -f "$BACKUP"
  echo "Login item installed and running: $AGENT ($LABEL)"
  exit 0
fi

echo "error: could not load the new $LABEL definition" >&2
if [ -n "$BACKUP" ]; then
  mv "$BACKUP" "$AGENT"
  if bootstrap_with_retry "$AGENT"; then
    echo "restored and reloaded the previous $LABEL definition; the connector keeps running" >&2
  else
    echo "error: the previous $LABEL definition could not be reloaded either; run: launchctl bootstrap $DOMAIN '$AGENT'" >&2
  fi
fi
exit 1
