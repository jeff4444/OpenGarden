#!/bin/sh
# Builds OpenGarden's Share extension (mac/share/Sources) to "mac/build/share/OpenGarden Share.appex":
# OpenGarden in the Mac's Share menu. Needs only the Swift compiler from Apple's Command Line Tools.
# mac/bundle.sh puts it in the app's PlugIns, and mac/sign.sh signs it with its sandbox.
set -e
cd "$(dirname "$0")"
appex="../build/share/OpenGarden Share.appex"
binary="$appex/Contents/MacOS/OpenGarden Share"
value() { sed -n "s/^$1=//p" ../../version.properties; }
version="$(value major).$(value minor).$(value patch)"
mkdir -p "$appex/Contents/MacOS" "$appex/Contents/Resources"

# What macOS reads to offer it: in the Share menu of anything that shares files, photos or videos.
cat > "$appex/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key><string>OpenGarden Share</string>
    <key>CFBundleDisplayName</key><string>OpenGarden</string>
    <key>CFBundleIdentifier</key><string>dev.opengarden.mac.share</string>
    <key>CFBundleExecutable</key><string>OpenGarden Share</string>
    <key>CFBundleIconFile</key><string>OpenGarden</string>
    <key>CFBundlePackageType</key><string>XPC!</string>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$version</string>
    <key>CFBundleSupportedPlatforms</key><array><string>MacOSX</string></array>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>NSHumanReadableCopyright</key><string>GPL-3.0-or-later</string>
    <key>NSExtension</key>
    <dict>
        <key>NSExtensionPointIdentifier</key><string>com.apple.share-services</string>
        <key>NSExtensionPrincipalClass</key><string>ShareViewController</string>
        <key>NSExtensionAttributes</key>
        <dict>
            <key>NSExtensionActivationRule</key>
            <dict>
                <key>NSExtensionActivationSupportsFileWithMaxCount</key><integer>500</integer>
                <key>NSExtensionActivationSupportsImageWithMaxCount</key><integer>500</integer>
                <key>NSExtensionActivationSupportsMovieWithMaxCount</key><integer>500</integer>
                <key>NSExtensionActivationSupportsAttachmentsWithMaxCount</key><integer>500</integer>
            </dict>
        </dict>
    </dict>
</dict>
</plist>
PLIST

# Only when something changed.
if [ -x "$binary" ] && [ -z "$(find Sources -newer "$binary" -name '*.swift')" ]; then
    exit 0
fi
# An app extension starts in Foundation's NSExtensionMain, which runs the principal class above.
swiftc -O -swift-version 5 -parse-as-library -application-extension -module-name OpenGardenShare -target arm64-apple-macos13.0 \
    -framework AppKit -framework UniformTypeIdentifiers -framework Security \
    -Xlinker -e -Xlinker _NSExtensionMain \
    Sources/*.swift -o "$binary"
