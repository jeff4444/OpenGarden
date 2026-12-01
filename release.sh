#!/bin/sh
# Builds what a release is made of, the phone app and the Mac app, into build/release/, named by
# the version in version.properties.
#
#   ./release.sh            build both
#   ./release.sh publish    build both, then make a GitHub release of them from the commit that is
#                           checked out (a pre-release unless the stage is "stable"). Needs the gh
#                           tool signed in, nothing uncommitted, and the commit already pushed.
#   ./release.sh upload     make that release from what build/release/ already holds, without
#                           building again: for when those very files have just been tried out.
#   ... --replace           (after publish or upload) replace a version published before.
#   ./release.sh sent-to-play
#                           note that this version's Play bundle went to Google Play (in
#                           docs/releases/play.txt, to commit), so it is never replaced.
#
# The phone app comes in two builds from the same source and key (android/app/build.gradle.kts):
# the full build, published on GitHub as the APK, and the Play build, an app bundle in
# build/play/ for uploading to Google Play by hand. The bundle is never published on GitHub.
#
# Google Play refuses a version code it has seen before, so a version whose bundle went to Play
# is never replaced: raise the version instead.
#
# A version that was published before is never changed unless asked, with `--replace` after
# publish or upload: then that release's phone and Mac files and its notes are replaced, and its
# tag moves to the commit that is checked out (anyone who downloaded the first files has files
# the tag no longer describes). Files this script doesn't build stay: the Windows installer, with
# its line in SHA256SUMS.txt.
#
# The phone app is the release build, signed with the release key: in local.properties
# (RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, RELEASE_KEY_ALIAS and RELEASE_KEY_PASSWORD; never
# committed), or ~/.opengarden/signing/release.jks with its password in this Mac's Keychain (see
# android/app/build.gradle.kts). Without one the script stops: the debug build is debuggable and
# carries test screens, and is never published.
#
# The Mac app comes as a disk image, signed with a Developer ID (the script stops without one), and
# notarized when this Mac has notarytool's credentials ("opengarden"); a stable release requires
# that. Without it, on another Mac, macOS has to be told once that it may open. See the release
# notes.
#
# The Windows app is built on a Windows PC, by windows/package.ps1, which adds it to the release
# this script published. See docs/WINDOWS.md.
set -e
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export JAVA_HOME

value() { sed -n "s/^$1=//p" version.properties; }
stage="$(value stage)"
version="$(value major).$(value minor).$(value patch)"
[ "$stage" = "stable" ] || version="$version-$stage.$(value build)"

out="build/release"
play="build/play"
played="docs/releases/play.txt"
code="$(./gradlew -q printAppVersion 2>/dev/null | sed -n 's/^VERSION_CODE=//p' | head -1)"

if [ "$1" = "sent-to-play" ]; then
    [ -s "$play/OpenGarden-$version-play.aab" ] || { echo "No Play bundle for $version in $play: build it first." >&2; exit 1; }
    grep -q "^$version " "$played" 2>/dev/null && { echo "$version is noted as sent to Play already."; exit 0; }
    echo "$version ${code:-?} $(date +%Y-%m-%d)" >> "$played"
    echo "Noted: $version (version code ${code:-?}) went to Google Play. Commit $played."
    exit 0
fi

if [ "$1" != "upload" ]; then
rm -rf "$out" "$play"
mkdir -p "$out" "$play"

echo "==> Tests"
./gradlew -q :core:test :ui:testDebugUnitTest

echo "==> Phone app (the full build, for GitHub)"
rm -f android/app/build/outputs/apk/full/release/app-full-release.apk
./gradlew -q :android:app:assembleFullRelease
apk="android/app/build/outputs/apk/full/release/app-full-release.apk"
[ -f "$apk" ] || { echo "No release key, so no signed phone app: see the top of this script. The debug build is never published." >&2; exit 1; }
apksigner="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)"
[ -n "$apksigner" ] || { echo "No apksigner (Android build tools) to check the phone app's signature with." >&2; exit 1; }
certificate="$("$apksigner" verify --print-certs "$apk")" || { echo "The phone app's signature doesn't verify." >&2; exit 1; }
echo "$certificate" | grep -q "CN=Android Debug" && { echo "The phone app is signed with a debug key: a release needs the release key." >&2; exit 1; }
cp "$apk" "$out/OpenGarden-$version-android.apk"

echo "==> Phone app (the Play build, for Google Play)"
rm -f android/app/build/outputs/bundle/playRelease/app-play-release.aab
./gradlew -q :android:app:bundlePlayRelease
aab="android/app/build/outputs/bundle/playRelease/app-play-release.aab"
[ -s "$aab" ] || { echo "No Play bundle was built." >&2; exit 1; }
jarsigner -verify "$aab" >/dev/null 2>&1 || { echo "The Play bundle's signature doesn't verify." >&2; exit 1; }
# Nothing of the helper may be in it: Google Play doesn't allow it.
unzip -p "$aab" 'base/dex/*.dex' | strings | grep -q 'Ldev/opengarden/helper/daemon/Main;\|Ldev/opengarden/helper/PairingService;' &&
    { echo "The Play bundle carries the helper: it must not." >&2; exit 1; }
cp "$aab" "$play/OpenGarden-$version-play.aab"

echo "==> Mac app"
# Notarized where this Mac has notarytool's credentials, stored as "opengarden" (xcrun notarytool
# store-credentials opengarden): Apple checks the app and the disk image, and macOS then opens
# them on any Mac without asking. mac/sign.sh notarizes and staples the app; the disk image
# follows below.
notarize=no
if xcrun notarytool history --keychain-profile opengarden >/dev/null 2>&1; then
    notarize=yes
    export OPENGARDEN_NOTARIZE=1
fi
sh mac/bundle.sh
# A disk image: open it and drag OpenGarden onto Applications. Put together outside the project,
# and without Finder's extra attributes, which a signature doesn't allow.
staging="$(mktemp -d)"
trap 'rm -rf "$staging"' EXIT
ditto --norsrc --noextattr --noqtn mac/build/OpenGarden.app "$staging/OpenGarden.app"
codesign --verify --deep --strict "$staging/OpenGarden.app"
# Never one signed for this Mac alone: without a Developer ID there is no hardened runtime, and any
# program on a Mac it's installed on could run its own code as OpenGarden.
codesign -dv "$staging/OpenGarden.app" 2>&1 | grep -q '^TeamIdentifier=[A-Z0-9]' || { echo "The Mac app isn't signed with a Developer ID: a release needs one (see mac/sign.sh)." >&2; exit 1; }
ln -s /Applications "$staging/Applications"
dmg="$out/OpenGarden-$version-mac-$(uname -m).dmg"
# (newer macOS says this form of hdiutil is deprecated; it still works everywhere)
hdiutil create -volname "OpenGarden" -srcfolder "$staging" -fs HFS+ -format UDZO -ov "$dmg" 2>&1 >/dev/null | grep -v "is deprecated" >&2 || true
[ -s "$dmg" ] || { echo "Could not make the disk image." >&2; exit 1; }
if [ "$notarize" = yes ]; then
    echo "==> Notarizing the disk image"
    xcrun notarytool submit "$dmg" --keychain-profile opengarden --wait
    xcrun stapler staple "$dmg"
    xcrun stapler validate "$dmg" >/dev/null || { echo "The disk image's notarization didn't take." >&2; exit 1; }
elif [ "$stage" = "stable" ]; then
    # A stable release is for everyone, who shouldn't have to tell macOS it may open it.
    echo "A stable release needs the Mac app notarized: store notarytool's credentials as \"opengarden\" first." >&2
    exit 1
else
    echo "    (not notarized: no notarytool credentials named \"opengarden\" on this Mac)"
fi

(cd "$out" && shasum -a 256 OpenGarden-* > SHA256SUMS.txt)
echo "==> Built $version:"
ls -lh "$out" "$play"/*.aab | awk 'NF>5 {print "    " $5 "  " $9}'
fi

[ "$1" = "publish" ] || [ "$1" = "upload" ] || exit 0
ls "$out"/OpenGarden-"$version"-android.apk "$out"/OpenGarden-"$version"-mac-*.dmg >/dev/null 2>&1 || { echo "Nothing built for $version in $out." >&2; exit 1; }
(cd "$out" && shasum -a 256 -c SHA256SUMS.txt >/dev/null) || { echo "The files in $out are not the ones that were built." >&2; exit 1; }

[ -z "$(git status --porcelain)" ] || { echo "There are uncommitted changes: a release is made from a commit." >&2; exit 1; }
[ "$(git rev-parse HEAD)" = "$(git rev-parse '@{u}' 2>/dev/null)" ] || { echo "This commit isn't pushed yet: push it first, so the release's tag has its source." >&2; exit 1; }
notes="docs/releases/$version.md"
[ -f "$notes" ] || { echo "Write $notes first: what is in this release and how to install it." >&2; exit 1; }

if gh release view "v$version" >/dev/null 2>&1; then
    [ "$2" = "--replace" ] || { echo "v$version is published already. To replace its files and move its tag, run again with --replace; or raise the version." >&2; exit 1; }
    ! grep -q "^$version " "$played" 2>/dev/null || { echo "v$version went to Google Play ($played), which never takes the same version twice: raise the version instead." >&2; exit 1; }
    # Published before under this version: the same release gets these files in place of its
    # own earlier ones, and these notes, and its tag moves to this commit, so that the source
    # behind the tag is the source of the files. Files this script doesn't build (the Windows
    # installer, added from a PC) stay as they are, and so do their lines in SHA256SUMS.txt.
    echo "==> Replacing the phone and Mac files of v$version"
    git tag -f "v$version" HEAD >/dev/null
    git push -q -f origin "refs/tags/v$version"
    sums="$(mktemp -d)"
    gh release download "v$version" --pattern SHA256SUMS.txt --dir "$sums" 2>/dev/null || true
    touch "$sums/SHA256SUMS.txt"
    for built in "$out"/OpenGarden-*; do
        name="$(basename "$built")"
        grep -v "  $name\$" "$sums/SHA256SUMS.txt" > "$sums/kept.txt" || true
        mv "$sums/kept.txt" "$sums/SHA256SUMS.txt"
    done
    # An earlier file of ours under another name (a zip before there was a disk image) goes too.
    for old in $(gh release view "v$version" --json assets -q '.assets[].name' | grep -E -- '-(android|mac-[a-z0-9_]+)\.[a-z]+$' || true); do
        [ -e "$out/$old" ] && continue
        gh release delete-asset "v$version" "$old" -y >/dev/null
        grep -v "  $old\$" "$sums/SHA256SUMS.txt" > "$sums/kept.txt" || true
        mv "$sums/kept.txt" "$sums/SHA256SUMS.txt"
    done
    cat "$out/SHA256SUMS.txt" >> "$sums/SHA256SUMS.txt"
    sort -k2 -o "$sums/SHA256SUMS.txt" "$sums/SHA256SUMS.txt"
    gh release upload "v$version" "$out"/OpenGarden-* "$sums/SHA256SUMS.txt" --clobber
    gh release edit "v$version" --notes-file "$notes" >/dev/null
    rm -rf "$sums"
else
    echo "==> Publishing v$version"
    if [ "$stage" = "stable" ]; then pre=""; else pre="--prerelease"; fi
    gh release create "v$version" $pre --target "$(git rev-parse HEAD)" --title "OpenGarden $version" --notes-file "$notes" \
        "$out"/OpenGarden-* "$out/SHA256SUMS.txt"
fi
