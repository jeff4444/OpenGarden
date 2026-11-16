#!/bin/sh
# Builds OpenGarden Media (mac/media/Sources) to "mac/build/media/OpenGarden Media.app": the app
# inside OpenGarden.app that shows and sends live sessions. Needs only the Swift compiler from
# Apple's Command Line Tools. Its icon and its signature are mac/bundle.sh's.
set -e
cd "$(dirname "$0")"
app="../build/media/OpenGarden Media.app"
binary="$app/Contents/MacOS/OpenGarden Media"
value() { sed -n "s/^$1=//p" ../../version.properties; }
version="$(value major).$(value minor).$(value patch)"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"

cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key><string>OpenGarden Media</string>
    <key>CFBundleDisplayName</key><string>OpenGarden Media</string>
    <key>CFBundleIdentifier</key><string>dev.opengarden.mac.media</string>
    <key>CFBundleExecutable</key><string>OpenGarden Media</string>
    <key>CFBundleIconFile</key><string>OpenGarden</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$version</string>
    <key>LSMinimumSystemVersion</key><string>14.0</string>
    <key>NSHighResolutionCapable</key><true/>
    <key>LSUIElement</key><true/>
    <key>NSScreenCaptureUsageDescription</key><string>OpenGarden shows this Mac's screen on your phone when you ask it to.</string>
    <key>NSCameraUsageDescription</key><string>OpenGarden puts a phone's camera into OpenGarden Camera, for FaceTime and your other video apps.</string>
    <key>NSLocalNetworkUsageDescription</key><string>OpenGarden shows and sends screens between the devices in your garden, over your own network.</string>
</dict>
</plist>
PLIST

# Only when something changed: compiling takes a while.
if [ -x "$binary" ] && [ -z "$(find Sources -newer "$binary" -name '*.swift')" ]; then
    exit 0
fi
swiftc -O -swift-version 5 -module-name OpenGardenMedia -target arm64-apple-macos14.0 \
    -framework AppKit -framework AVFoundation -framework AudioToolbox -framework CoreMedia -framework CoreVideo \
    -framework VideoToolbox -framework ScreenCaptureKit -framework CryptoKit -framework CoreImage -framework IOKit -framework CoreMediaIO \
    Sources/*.swift -o "$binary"
