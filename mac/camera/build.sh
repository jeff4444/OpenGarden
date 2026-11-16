#!/bin/sh
# Builds OpenGarden's camera extension (mac/camera/Sources) into
# mac/build/camera/dev.opengarden.mac.camera.systemextension, for mac/bundle.sh to put in
# OpenGarden.app/Contents/Library/SystemExtensions. Needs only Apple's Command Line Tools.
#
# Its Mach service name and app group start with the signing team's id (macOS requires it): taken
# from the Developer ID certificate in the keychain, or OPENGARDEN_TEAM. Without either it still
# builds, as "TEAMID", for compiling; such a build can't be turned on.
set -e
cd "$(dirname "$0")"
team="${OPENGARDEN_TEAM:-$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.*"Developer ID Application: .* (\([A-Z0-9]*\))".*/\1/p' | head -1)}"
team="${team:-TEAMID}"
value() { sed -n "s/^$1=//p" ../../version.properties; }
version="$(value major).$(value minor).$(value patch)"
out="../build/camera/dev.opengarden.mac.camera.systemextension"
rm -rf "$out"
mkdir -p "$out/Contents/MacOS"
xcrun swiftc -O -swift-version 5 -target arm64-apple-macos13.0 \
    -framework CoreMediaIO -framework CoreMedia -framework CoreVideo -framework CoreGraphics -framework CoreText -framework IOKit -framework VideoToolbox \
    Sources/*.swift -o "$out/Contents/MacOS/dev.opengarden.mac.camera"
cat > "$out/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>dev.opengarden.mac.camera</string>
    <key>CFBundleExecutable</key><string>dev.opengarden.mac.camera</string>
    <key>CFBundleName</key><string>OpenGarden Camera</string>
    <key>CFBundleDisplayName</key><string>OpenGarden Camera</string>
    <key>CFBundlePackageType</key><string>SYSX</string>
    <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$version</string>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>CMIOExtension</key>
    <dict>
        <key>CMIOExtensionMachServiceName</key><string>$team.dev.opengarden.mac.camera</string>
    </dict>
    <key>NSSystemExtensionUsageDescription</key><string>OpenGarden Camera lets FaceTime, Zoom and other apps on this Mac use a phone's camera from your garden.</string>
</dict>
</plist>
PLIST
# What mac/sign.sh signs it with: a sandbox, and the app group its service name starts with.
cat > "../build/camera/camera.entitlements" <<ENT
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>com.apple.security.app-sandbox</key><true/>
    <key>com.apple.security.application-groups</key><array><string>$team.dev.opengarden.mac</string></array>
</dict>
</plist>
ENT
echo "Built $out (team $team)"
