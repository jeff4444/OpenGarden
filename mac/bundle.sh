#!/bin/sh
# Builds OpenGarden.app in mac/build, and with "install" also puts it in ~/Applications.
#
# This is the app for trying on your own Mac. It carries a whole Java runtime (copied from
# JAVA_HOME, by default Android Studio's), because the tool that makes a slim runtime (jpackage)
# isn't part of that runtime, and starts it inside its own program (mac/launcher), so macOS shows
# OpenGarden and not "java" in the Dock and Activity Monitor. See docs/PLAN.md.
set -e
cd "$(dirname "$0")/.."

JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export JAVA_HOME
[ -x "$JAVA_HOME/bin/java" ] || { echo "No Java runtime at $JAVA_HOME. Set JAVA_HOME to one." >&2; exit 1; }

./gradlew -q :mac:bundleJars :mac:snapshots 2>&1 | grep -v "^WARNING\|^drew " || true
sh mac/native/build.sh
sh mac/media/build.sh
value() { sed -n "s/^$1=//p" version.properties; }
version="$(value major).$(value minor).$(value patch)"

# Put together outside the project: signing refuses folders that carry Finder's extra attributes,
# which anything under Documents can.
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
app="$work/OpenGarden.app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources" "$app/Contents/app"
cp mac/build/bundle/app/*.jar "$app/Contents/app/"
cp -R "$JAVA_HOME" "$app/Contents/runtime"
cp mac/build/native/opengarden-native "$app/Contents/MacOS/opengarden-native"

# The icon in every size macOS asks for, from the one the app draws of itself.
set="$work/OpenGarden.iconset"
mkdir "$set"
for size in 16 32 128 256 512; do
    sips -z $size $size mac/build/snapshots/icon.png --out "$set/icon_${size}x${size}.png" >/dev/null
    sips -z $((size * 2)) $((size * 2)) mac/build/snapshots/icon.png --out "$set/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns "$set" -o "$app/Contents/Resources/OpenGarden.icns"

# OpenGarden Media (mac/media), the app inside the app that shows and sends live sessions: its own
# name, icon and bundle id, so a mirror window gets a Dock icon and full screen. The JVM starts it.
media="$app/Contents/Helpers/OpenGarden Media.app"
mkdir -p "$app/Contents/Helpers"
# Without the extended attributes a build under Documents picks up, which signing refuses.
ditto --norsrc --noextattr --noacl "mac/build/media/OpenGarden Media.app" "$media"
cp "$app/Contents/Resources/OpenGarden.icns" "$media/Contents/Resources/OpenGarden.icns"

cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleName</key><string>OpenGarden</string>
    <key>CFBundleDisplayName</key><string>OpenGarden</string>
    <key>CFBundleIdentifier</key><string>dev.opengarden.mac</string>
    <key>CFBundleExecutable</key><string>OpenGarden</string>
    <key>CFBundleIconFile</key><string>OpenGarden</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$version</string>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>LSApplicationCategoryType</key><string>public.app-category.utilities</string>
    <key>NSHighResolutionCapable</key><true/>
    <key>LSUIElement</key><true/>
    <key>NSBluetoothAlwaysUsageDescription</key><string>OpenGarden connects your AirPods to this Mac when you play something here, and listens to their broadcasts to see where they are.</string>
    <key>NSLocalNetworkUsageDescription</key><string>OpenGarden links this Mac to the other devices in your garden, over your own network.</string>
    <key>NSBonjourServices</key><array><string>_opengarden._tcp</string></array>
    <key>NSPhotoLibraryUsageDescription</key><string>OpenGarden shows your photos and videos on this Mac's page on your other devices.</string>
    <key>NSPhotoLibraryAddUsageDescription</key><string>OpenGarden adds the photos and videos your other devices send to this Mac.</string>
    <key>NSContactsUsageDescription</key><string>OpenGarden shows your contacts on this Mac's page on your other devices, and names the people in your messages.</string>
    <key>NSAppleEventsUsageDescription</key><string>OpenGarden sends the messages you write on your other devices through Messages on this Mac.</string>
    <key>NSDesktopFolderUsageDescription</key><string>OpenGarden lets your other devices see your Desktop and send files to it.</string>
    <key>NSDocumentsFolderUsageDescription</key><string>OpenGarden lets your other devices see your Documents folder and send files to it.</string>
    <key>NSDownloadsFolderUsageDescription</key><string>OpenGarden saves what your other devices send to this Mac in Downloads, and lets them see it.</string>
    <key>NSScreenCaptureUsageDescription</key><string>OpenGarden shows this Mac's screen on your phone when you ask it to.</string>
</dict>
</plist>
PLIST

# The app's own program starts the runtime inside itself (see mac/launcher/launcher.c).
xcrun clang -O2 -arch arm64 -mmacosx-version-min=13.0 -Wall -Werror mac/launcher/launcher.c -o "$app/Contents/MacOS/OpenGarden"

# Signed with a Developer ID certificate from this Mac's keychain when it has one, so macOS keeps
# what the app was allowed (Photos, Contacts, Full Disk Access) from one build to the next: it
# ties those to the signature, and an ad hoc signature is new with every build. Without one, ad
# hoc. OPENGARDEN_SIGN_IDENTITY names another certificate, or "-" for ad hoc.
identity="${OPENGARDEN_SIGN_IDENTITY:-$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.*"\(Developer ID Application: [^"]*\)".*/\1/p' | head -1)}"
# Inside out: OpenGarden Media first, as an app of its own, then OpenGarden around it.
if [ -n "$identity" ] && [ "$identity" != "-" ]; then
    codesign --force --timestamp=none --sign "$identity" "$media" || { echo "Couldn't sign OpenGarden Media with \"$identity\"." >&2; exit 1; }
    codesign --force --deep --timestamp=none --sign "$identity" "$app" || { echo "Couldn't sign with \"$identity\"." >&2; exit 1; }
    echo "Signed with $identity"
else
    codesign --force --sign - "$media" 2>/dev/null
    codesign --force --deep --sign - "$app" 2>/dev/null || echo "Not signed; it still runs on this Mac." >&2
fi

rm -rf mac/build/OpenGarden.app
ditto "$app" mac/build/OpenGarden.app
echo "Built mac/build/OpenGarden.app ($version)"

if [ "$1" = "install" ]; then
    mkdir -p "$HOME/Applications"
    rm -rf "$HOME/Applications/OpenGarden.app"
    ditto "$app" "$HOME/Applications/OpenGarden.app"
    echo "Installed in ~/Applications"
fi
