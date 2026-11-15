#!/bin/sh
# Builds OpenGarden.app in mac/build, and with "install" also puts it in ~/Applications.
#
# This is the app for trying on your own Mac. It carries a whole Java runtime (copied from
# JAVA_HOME, by default Android Studio's) and starts it from a small script, because the tool that
# makes a slim runtime and a proper launcher (jpackage) isn't part of that runtime. See docs/PLAN.md.
set -e
cd "$(dirname "$0")/.."

JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export JAVA_HOME
[ -x "$JAVA_HOME/bin/java" ] || { echo "No Java runtime at $JAVA_HOME. Set JAVA_HOME to one." >&2; exit 1; }

./gradlew -q :mac:bundleJars :mac:snapshots 2>&1 | grep -v "^WARNING\|^drew " || true
sh mac/native/build.sh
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
</dict>
</plist>
PLIST

cat > "$app/Contents/MacOS/OpenGarden" <<'LAUNCH'
#!/bin/sh
here="$(cd "$(dirname "$0")/.." && pwd)"
exec "$here/runtime/bin/java" \
    -Xdock:name=OpenGarden "-Xdock:icon=$here/Resources/OpenGarden.icns" \
    -Dapple.awt.application.appearance=system \
    --enable-native-access=ALL-UNNAMED \
    "-Dopengarden.native=$here/MacOS/opengarden-native" \
    $OPENGARDEN_JVM_ARGS \
    -cp "$here/app/*" dev.opengarden.mac.MainKt "$@"
LAUNCH
chmod +x "$app/Contents/MacOS/OpenGarden"

# Signed with a Developer ID certificate from this Mac's keychain when it has one, so macOS keeps
# what the app was allowed (Photos, Contacts, Full Disk Access) from one build to the next: it
# ties those to the signature, and an ad hoc signature is new with every build. Without one, ad
# hoc. OPENGARDEN_SIGN_IDENTITY names another certificate, or "-" for ad hoc.
identity="${OPENGARDEN_SIGN_IDENTITY:-$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.*"\(Developer ID Application: [^"]*\)".*/\1/p' | head -1)}"
if [ -n "$identity" ] && [ "$identity" != "-" ]; then
    codesign --force --deep --timestamp=none --sign "$identity" "$app" || { echo "Couldn't sign with \"$identity\"." >&2; exit 1; }
    echo "Signed with $identity"
else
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
