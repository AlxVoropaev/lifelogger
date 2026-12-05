#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
app="$PWD/build/Lifelogger QR.app"
mkdir -p "$app/Contents/MacOS" "$PWD/build/swift-cache"
swiftc -parse-as-library -O -module-cache-path "$PWD/build/swift-cache" \
    tools/polza-qr-macos/PolzaQR.swift -o "$app/Contents/MacOS/PolzaQR"
cat > "$app/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
<key>CFBundleExecutable</key><string>PolzaQR</string>
<key>CFBundleIdentifier</key><string>com.lifelogger.polzaqr</string>
<key>CFBundleName</key><string>Lifelogger QR</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleVersion</key><string>1</string>
</dict></plist>
PLIST
codesign --force --sign - "$app"
