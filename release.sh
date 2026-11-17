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
# The Mac app comes as a disk image, signed with a Developer ID (the script stops without one) but
# not notarized, so on another Mac, macOS has to be told once that it may open. See the release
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
if [ "$1" != "upload" ]; then
rm -rf "$out"
mkdir -p "$out"

echo "==> Tests"
./gradlew -q :core:test :ui:testDebugUnitTest

echo "==> Phone app"
rm -f android/app/build/outputs/apk/release/app-release.apk
./gradlew -q :android:app:assembleRelease
apk="android/app/build/outputs/apk/release/app-release.apk"
[ -f "$apk" ] || { echo "No release key, so no signed phone app: see the top of this script. The debug build is never published." >&2; exit 1; }
apksigner="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1)"
[ -n "$apksigner" ] || { echo "No apksigner (Android build tools) to check the phone app's signature with." >&2; exit 1; }
certificate="$("$apksigner" verify --print-certs "$apk")" || { echo "The phone app's signature doesn't verify." >&2; exit 1; }
echo "$certificate" | grep -q "CN=Android Debug" && { echo "The phone app is signed with a debug key: a release needs the release key." >&2; exit 1; }
cp "$apk" "$out/OpenGarden-$version-android.apk"

echo "==> Mac app"
sh mac/bundle.sh
# A disk image: open it and drag OpenGarden onto Applications. Put together outside the project,
# and without Finder's extra attributes, which a signature doesn't allow.
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
ditto --norsrc --noextattr --noqtn mac/build/OpenGarden.app "$stage/OpenGarden.app"
codesign --verify --deep --strict "$stage/OpenGarden.app"
# Never one signed for this Mac alone: without a Developer ID there is no hardened runtime, and any
# program on a Mac it's installed on could run its own code as OpenGarden.
codesign -dv "$stage/OpenGarden.app" 2>&1 | grep -q '^TeamIdentifier=[A-Z0-9]' || { echo "The Mac app isn't signed with a Developer ID: a release needs one (see mac/sign.sh)." >&2; exit 1; }
ln -s /Applications "$stage/Applications"
dmg="$out/OpenGarden-$version-mac-$(uname -m).dmg"
# (newer macOS says this form of hdiutil is deprecated; it still works everywhere)
hdiutil create -volname "OpenGarden" -srcfolder "$stage" -fs HFS+ -format UDZO -ov "$dmg" 2>&1 >/dev/null | grep -v "is deprecated" >&2 || true
[ -s "$dmg" ] || { echo "Could not make the disk image." >&2; exit 1; }

(cd "$out" && shasum -a 256 OpenGarden-* > SHA256SUMS.txt)
echo "==> Built $version:"
ls -lh "$out" | awk 'NR>1 {print "    " $5 "  " $9}'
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
