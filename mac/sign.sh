#!/bin/sh
# Signs OpenGarden.app ($1) for this Mac and others.
#
# With a Developer ID certificate in the keychain (or OPENGARDEN_SIGN_IDENTITY), everything is
# signed inside out with the hardened runtime and a secure timestamp, which notarizing needs, and
# which a camera extension needs before macOS will load it. macOS keeps what the app was allowed
# (Photos, Contacts, Full Disk Access) across builds, since that is tied to the certificate.
# Without one (or with OPENGARDEN_SIGN_IDENTITY=-), ad hoc, for this Mac only.
#
# The camera extension also needs two Developer ID provisioning profiles, from the Apple developer
# account, in ~/.opengarden/signing (or OPENGARDEN_PROFILES): app.provisionprofile for
# dev.opengarden.mac (with the System Extension capability) and camera.provisionprofile for
# dev.opengarden.mac.camera. Without them the app is signed as before and the camera can't be
# turned on.
#
# With OPENGARDEN_NOTARIZE=1 and notarytool credentials stored as "opengarden"
# (xcrun notarytool store-credentials opengarden), the app is then notarized and stapled.
set -e
app="$1"
[ -d "$app/Contents" ] || { echo "sign.sh: no app at $app" >&2; exit 1; }

# Which Developer ID: the one named in OPENGARDEN_SIGN_IDENTITY; else the one of the team in
# OPENGARDEN_SIGN_TEAM or ~/.opengarden/signing/mac-team (a team ID, kept out of the project); else
# the only one there is. With more than one and no team said, nothing is signed with a guess.
ids="$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.*"\(Developer ID Application: [^"]*\)".*/\1/p' | sort -u)"
team_wanted="${OPENGARDEN_SIGN_TEAM:-$(cat "$HOME/.opengarden/signing/mac-team" 2>/dev/null | tr -d '[:space:]')}"
if [ -n "$OPENGARDEN_SIGN_IDENTITY" ]; then
    identity="$OPENGARDEN_SIGN_IDENTITY"
elif [ -n "$team_wanted" ]; then
    identity="$(printf '%s\n' "$ids" | grep "($team_wanted)\$" | head -1)"
    [ -n "$identity" ] || { echo "sign.sh: no Developer ID of team $team_wanted in the keychain." >&2; exit 1; }
elif [ "$(printf '%s\n' "$ids" | grep -c .)" -gt 1 ]; then
    echo "sign.sh: more than one Developer ID in the keychain (teams: $(printf '%s\n' "$ids" | sed -n 's/.*(\([A-Z0-9]*\))$/\1/p' | tr '\n' ' ')). Put the one to sign with in ~/.opengarden/signing/mac-team." >&2
    exit 1
else
    identity="$ids"
fi
# The Share extension runs in a sandbox (macOS loads no app extension without one), able only to
# reach the app over this Mac's loopback and read what is shared with it.
share_entitlements() {
    printf '<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n<plist version="1.0">\n<dict>\n'
    printf '    <key>com.apple.security.app-sandbox</key><true/>\n    <key>com.apple.security.network.client</key><true/>\n'
    printf '</dict>\n</plist>\n'
}
if [ -z "$identity" ] || [ "$identity" = "-" ]; then
    codesign --force --deep --sign - "$app" 2>/dev/null || echo "Not signed; it still runs on this Mac." >&2
    # The extension again, with its sandbox, then the app around it.
    for extension in "$app"/Contents/PlugIns/*.appex; do
        [ -d "$extension" ] || continue
        plist="$(mktemp)"
        share_entitlements > "$plist"
        codesign --force --sign - --entitlements "$plist" "$extension" 2>/dev/null
        rm -f "$plist"
        codesign --force --sign - "$app" 2>/dev/null || true
    done
    exit 0
fi
team="$(printf '%s' "$identity" | sed -n 's/.*(\([A-Z0-9]*\))$/\1/p')"
profiles="${OPENGARDEN_PROFILES:-$HOME/.opengarden/signing}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
sign() { codesign --force --timestamp --options runtime --sign "$identity" "$@"; }

# Skia's library comes out of its jar into Contents/app/native (the launcher points skiko there):
# notarizing refuses unsigned code, and code inside a jar can't be signed where it is.
for jar in "$app"/Contents/app/skiko-awt-runtime-macos-*.jar; do
    [ -f "$jar" ] || continue
    if unzip -l "$jar" 'libskiko-macos-arm64.dylib' >/dev/null 2>&1; then
        mkdir -p "$app/Contents/app/native"
        unzip -o -q "$jar" 'libskiko-macos-arm64.dylib' -d "$app/Contents/app/native"
        zip -q -d "$jar" 'libskiko-macos-*.dylib' 'libskiko-macos-*.dylib.sha256' >/dev/null
    fi
done

# What each part may do under the hardened runtime. The app runs Java, whose compiler writes code
# as it goes; the native layer reads Photos and Contacts and sends iMessages through Messages. The
# app keeps library validation: every library it loads (the runtime's, Skia's, the drag library)
# is signed here, and a library signed by anyone else, which could then act as OpenGarden with
# everything the person allowed it, is refused.
entitlements() {
    printf '<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n<plist version="1.0">\n<dict>\n'
    for key in "$@"; do
        case "$key" in
            *=*) printf '    <key>%s</key><string>%s</string>\n' "${key%%=*}" "${key#*=}" ;;
            *) printf '    <key>%s</key><true/>\n' "$key" ;;
        esac
    done
    printf '</dict>\n</plist>\n'
}
private="com.apple.security.personal-information.photos-library com.apple.security.personal-information.addressbook com.apple.security.automation.apple-events"
# shellcheck disable=SC2086
entitlements com.apple.security.cs.allow-jit com.apple.security.cs.allow-unsigned-executable-memory $private > "$work/app.plist"
# shellcheck disable=SC2086
entitlements $private com.apple.security.device.camera > "$work/native.plist"
# OpenGarden Media writes a phone's camera into OpenGarden Camera, a camera device.
entitlements com.apple.security.device.camera > "$work/media.plist"
share_entitlements > "$work/share.plist"

camera="$app/Contents/Library/SystemExtensions/dev.opengarden.mac.camera.systemextension"
if [ -f "$profiles/app.provisionprofile" ] && [ -f "$profiles/camera.provisionprofile" ] && [ -d "$camera" ]; then
    cp "$profiles/app.provisionprofile" "$app/Contents/embedded.provisionprofile"
    cp "$profiles/camera.provisionprofile" "$camera/Contents/embedded.provisionprofile"
    # shellcheck disable=SC2086
    entitlements com.apple.security.cs.allow-jit com.apple.security.cs.allow-unsigned-executable-memory $private \
        com.apple.developer.system-extension.install "com.apple.application-identifier=$team.dev.opengarden.mac" "com.apple.developer.team-identifier=$team" > "$work/app.plist"
    entitlements com.apple.security.app-sandbox "com.apple.application-identifier=$team.dev.opengarden.mac.camera" "com.apple.developer.team-identifier=$team" > "$work/camera.plist"
    # The app group the camera's service name starts with.
    /usr/libexec/PlistBuddy -c "Add :com.apple.security.application-groups array" -c "Add :com.apple.security.application-groups:0 string $team.dev.opengarden.mac" "$work/camera.plist" >/dev/null
    withCamera=yes
else
    # Without the profiles the camera stays out: an extension that can't be turned on is no use.
    rm -rf "$app/Contents/Library/SystemExtensions"
    rmdir "$app/Contents/Library" 2>/dev/null || true
    withCamera=no
fi

# Inside out: every library and program of the Java runtime and Skia, then the camera, the
# native layer, the Share extension and the apps inside (OpenGarden Media, and OpenGarden Notices,
# which posts the notifications and needs nothing more than the hardened runtime), then the app
# itself.
find "$app/Contents/runtime" "$app/Contents/app" -type f \( -name '*.dylib' -o -name '*.jnilib' -o -perm -111 \) | while read -r file; do
    if file "$file" | grep -q 'Mach-O'; then sign "$file" >/dev/null; fi
done
[ "$withCamera" = yes ] && sign --entitlements "$work/camera.plist" "$camera"
for helper in "$app"/Contents/MacOS/*; do
    case "$(basename "$helper")" in
        OpenGarden) ;;
        opengarden-native) sign --entitlements "$work/native.plist" "$helper" ;;
        *) if file "$helper" | grep -q 'Mach-O'; then sign "$helper"; fi ;;
    esac
done
for extension in "$app"/Contents/PlugIns/*.appex; do
    [ -d "$extension" ] && sign --entitlements "$work/share.plist" "$extension"
done
find "$app/Contents" -mindepth 2 -name '*.app' -type d -prune | while read -r inner; do
    case "$(basename "$inner")" in
        "OpenGarden Media.app") sign --deep --entitlements "$work/media.plist" "$inner" ;;
        *) sign --deep "$inner" ;;
    esac
done
sign --entitlements "$work/app.plist" "$app"
codesign --verify --strict --deep "$app"
echo "Signed with $identity (hardened runtime; camera extension: $withCamera)"

if [ "$OPENGARDEN_NOTARIZE" = 1 ]; then
    if ! xcrun notarytool history --keychain-profile opengarden >/dev/null 2>&1; then
        echo "Not notarized: no notarytool credentials named \"opengarden\" (xcrun notarytool store-credentials opengarden)." >&2
        exit 0
    fi
    ditto -c -k --keepParent "$app" "$work/OpenGarden.zip"
    xcrun notarytool submit "$work/OpenGarden.zip" --keychain-profile opengarden --wait
    xcrun stapler staple "$app"
    echo "Notarized and stapled"
fi
