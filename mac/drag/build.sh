#!/bin/sh
# Builds mac/drag/drag.m to mac/build/drag/libopengarden-drag.dylib: dragging files that are on
# another device out of OpenGarden's window (file promises). The app loads it into itself
# (MacDragOut); mac/bundle.sh puts it in the app, where mac/sign.sh signs it with the rest.
set -e
cd "$(dirname "$0")"
out="../build/drag"
mkdir -p "$out"
if [ -f "$out/libopengarden-drag.dylib" ] && [ "$out/libopengarden-drag.dylib" -nt drag.m ]; then
    exit 0
fi
xcrun clang -O2 -arch arm64 -mmacosx-version-min=13.0 -Wall -Werror -fobjc-arc -dynamiclib \
    -install_name @rpath/libopengarden-drag.dylib \
    -framework AppKit -framework UniformTypeIdentifiers \
    drag.m -o "$out/libopengarden-drag.dylib"
