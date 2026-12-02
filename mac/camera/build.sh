#!/bin/sh
# Builds OpenGarden's camera extension (mac/camera/Sources) into
# mac/build/camera/dev.opengarden.mac.camera.systemextension, for mac/bundle.sh to put in
# OpenGarden.app/Contents/Library/SystemExtensions. Needs only Apple's Command Line Tools.
#
# Its Mach service name and app group start with the signing team's id (macOS requires it): the
# team mac/sign.sh signs with (OPENGARDEN_TEAM, OPENGARDEN_SIGN_TEAM, ~/.opengarden/signing/mac-team),
# else that of the only Developer ID certificate in the keychain. Without one it still builds, as
# "TEAMID", for compiling; such a build can't be turned on.
set -e
cd "$(dirname "$0")"
team="${OPENGARDEN_TEAM:-${OPENGARDEN_SIGN_TEAM:-$(tr -d '[:space:]' < "$HOME/.opengarden/signing/mac-team" 2>/dev/null)}}"
if [ -z "$team" ]; then
    teams="$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.*"Developer ID Application: .* (\([A-Z0-9]*\))".*/\1/p' | sort -u)"
    [ "$(printf '%s\n' "$teams" | grep -c .)" -eq 1 ] && team="$teams"
fi
team="${team:-TEAMID}"
value() { sed -n "s/^$1=//p" ../../version.properties; }
version="$(value major).$(value minor).$(value patch)"
# macOS replaces a turned-on camera extension only when this changes, so it carries the build
# too: every beta of a version would otherwise keep the first one's camera.
build="$(value build)"
bundle_version="$version.${build:-0}"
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
    <key>CFBundleVersion</key><string>$bundle_version</string>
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
