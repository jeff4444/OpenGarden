#!/bin/sh
# OpenGarden: one garden for your Android phones, Macs and earbuds.
# Copyright (C) 2026 OpenGarden contributors
#
# This program is free software: you can redistribute it and/or modify it under the terms of the
# GNU General Public License as published by the Free Software Foundation, either version 3 of the
# License, or any later version. It is distributed WITHOUT ANY WARRANTY; see the GNU General
# Public License (LICENSE, or <https://www.gnu.org/licenses/>) for more details.

# Builds OpenGarden Notices (mac/notices/Sources) to "mac/build/notices/OpenGarden Notices.app":
# the app inside OpenGarden.app that posts its notifications. Called OpenGarden, so they read as
# OpenGarden's, with a bundle id of its own (see Notices.swift for why). Needs only the Swift
# compiler from Apple's Command Line Tools. Its icon and its signature are mac/bundle.sh's.
set -e
cd "$(dirname "$0")"
app="../build/notices/OpenGarden Notices.app"
binary="$app/Contents/MacOS/OpenGarden Notices"
value() { sed -n "s/^$1=//p" ../../version.properties; }
version="$(value major).$(value minor).$(value patch)"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"

cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key><string>OpenGarden</string>
    <key>CFBundleDisplayName</key><string>OpenGarden</string>
    <key>CFBundleIdentifier</key><string>dev.opengarden.mac.notices</string>
    <key>CFBundleExecutable</key><string>OpenGarden Notices</string>
    <key>CFBundleIconFile</key><string>OpenGarden</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$version</string>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>NSHighResolutionCapable</key><true/>
    <key>LSUIElement</key><true/>
</dict>
</plist>
PLIST

# Only when something changed: compiling takes a few seconds.
if [ -x "$binary" ] && [ -z "$(find Sources -newer "$binary" -name '*.swift')" ]; then
    exit 0
fi
swiftc -O -swift-version 5 -module-name OpenGardenNotices -target arm64-apple-macos13.0 \
    -framework AppKit -framework UserNotifications \
    Sources/*.swift -o "$binary"
