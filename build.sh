#!/bin/bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_NAME="BeamDrop"
APP_DIR="$ROOT_DIR/$APP_NAME.app"
CONTENTS_DIR="$APP_DIR/Contents"
MACOS_DIR="$CONTENTS_DIR/MacOS"
RES_DIR="$CONTENTS_DIR/Resources"
WEB_RES_DIR="$RES_DIR/web"

ASSET_DIR="$(mktemp -d -t beamdrop_assets)"
TEST_BIN=""
trap 'rm -rf "$ASSET_DIR"; if [[ -n "$TEST_BIN" ]]; then rm -f "$TEST_BIN"; fi' EXIT
mkdir -p "$ASSET_DIR/Resources/web" "$ASSET_DIR/Sources"
cp "$ROOT_DIR/Resources/web/"{index.html,manifest.json} "$ASSET_DIR/Resources/web/"
echo "1/4 Generating app icon and embedding web assets..."
swift "$ROOT_DIR/Scripts/generate_icon.swift" "$ASSET_DIR/Resources/web/icon.png"
python3 "$ROOT_DIR/Scripts/embed_web.py" "$ASSET_DIR"

echo "2/4 Building app bundle structure..."
rm -rf "$APP_DIR"
mkdir -p "$MACOS_DIR" "$WEB_RES_DIR"
sips -s format icns "$ASSET_DIR/Resources/web/icon.png" --out "$RES_DIR/AppIcon.icns" >/dev/null

cp "$ROOT_DIR/Resources/Info.plist" "$CONTENTS_DIR/Info.plist"
cp "$ROOT_DIR/Resources/web/index.html" "$WEB_RES_DIR/index.html"
cp "$ROOT_DIR/Resources/web/manifest.json" "$WEB_RES_DIR/manifest.json"
cp "$ASSET_DIR/Resources/web/icon.png" "$WEB_RES_DIR/icon.png"

echo "3/4 Compiling Swift sources..."
swiftc -swift-version 5 -O \
  -framework AppKit \
  -framework SwiftUI \
  -framework Network \
  -framework CryptoKit \
  -framework CoreImage \
  -framework Security \
  -framework UserNotifications \
  -framework UniformTypeIdentifiers \
  -framework QuickLookThumbnailing \
  "$ROOT_DIR/Sources/CryptoManager.swift" \
  "$ASSET_DIR/Sources/EmbeddedWebAssets.swift" \
  "$ROOT_DIR/Sources/NetworkHelper.swift" \
  "$ROOT_DIR/Sources/CertificateManager.swift" \
  "$ROOT_DIR/Sources/TransferModels.swift" \
  "$ROOT_DIR/Sources/Thumbnailer.swift" \
  "$ROOT_DIR/Sources/TunnelManager.swift" \
  "$ROOT_DIR/Sources/HTTPServer.swift" \
  "$ROOT_DIR/Sources/ClipboardMonitor.swift" \
  "$ROOT_DIR/Sources/TransferManager.swift" \
  "$ROOT_DIR/Sources/MenuBarView.swift" \
  "$ROOT_DIR/Sources/AppDelegate.swift" \
  "$ROOT_DIR/Sources/main.swift" \
  -o "$MACOS_DIR/$APP_NAME"

echo "4/4 Ad-hoc code signing..."
codesign --force --deep --sign - "$APP_DIR"

echo "Done! Built: $APP_DIR"

if [[ "${1:-}" == "--test" ]]; then
  echo "Running SmokeTest..."
  TEST_BIN="$(mktemp -t beamdrop_smoketest)"
  swiftc -swift-version 5 -parse-as-library \
    -framework AppKit \
    -framework Network \
    -framework CryptoKit \
    -framework Security \
    -framework UserNotifications \
    -framework UniformTypeIdentifiers \
    -framework QuickLookThumbnailing \
    "$ROOT_DIR/Sources/CryptoManager.swift" \
    "$ASSET_DIR/Sources/EmbeddedWebAssets.swift" \
    "$ROOT_DIR/Sources/NetworkHelper.swift" \
    "$ROOT_DIR/Sources/CertificateManager.swift" \
    "$ROOT_DIR/Sources/TransferModels.swift" \
    "$ROOT_DIR/Sources/TunnelManager.swift" \
    "$ROOT_DIR/Sources/HTTPServer.swift" \
    "$ROOT_DIR/Tests/SmokeTest.swift" \
    -o "$TEST_BIN"
  "$TEST_BIN"
fi
