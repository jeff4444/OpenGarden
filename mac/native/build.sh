#!/bin/sh
# Builds the Mac app's native layer (mac/native/Sources) to mac/build/native/opengarden-native.
# Needs only the Swift compiler that comes with Apple's Command Line Tools.
set -e
cd "$(dirname "$0")"
out="../build/native"
mkdir -p "$out"
# Only when something changed: compiling takes a few seconds.
if [ -x "$out/opengarden-native" ] && [ -z "$(find Sources -newer "$out/opengarden-native" -name '*.swift')" ]; then
    exit 0
fi
swiftc -O -swift-version 5 \
    -framework AppKit -framework IOBluetooth -framework CoreBluetooth -framework CoreAudio \
    -framework IOKit -framework Network -framework Photos -framework Contacts -framework QuickLookThumbnailing -framework CoreMediaIO -framework CoreMedia -framework UserNotifications -lsqlite3 \
    Sources/*.swift -o "$out/opengarden-native"
